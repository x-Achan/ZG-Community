package com.zhiguang.counter.service;
import com.zhiguang.counter.api.dto.CounterActionResponse;
import com.zhiguang.counter.event.CounterEventProducer;
import com.zhiguang.counter.mapper.LikeRecordMapper;
import com.zhiguang.counter.model.CounterEvent;
import com.zhiguang.counter.model.CounterType;
import com.zhiguang.counter.schema.BitmapShard;
import com.zhiguang.counter.schema.CounterKeys;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
public class CounterService {

    // Lua脚本:写位图（ARGV[3]=TTL 毫秒）
    private static final DefaultRedisScript<Long> TOGGLE_BIT = new DefaultRedisScript<>("""
            local cur = redis.call('GETBIT', KEYS[1], ARGV[1])
            local want = tonumber(ARGV[2])
            if cur == want then
                return 0
            end
            redis.call('SETBIT', KEYS[1], ARGV[1], want)
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
            return 1
            """, Long.class);


    // 只在计数键已存在时执行 INCR
    private static final DefaultRedisScript<Long> INCR_IF_EXISTS = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1]) == 0 then
                return -1
            end
            local v = redis.call('INCRBY', KEYS[1], ARGV[1])
            if v < 0 then
                redis.call('SET', KEYS[1], '0')
                return 0
            end
            return v
            """, Long.class);

    // 缺失时的“慢路径重建”，负责用真值初始化，再叠加本次增量
    private static final DefaultRedisScript<Long> INIT_AND_INCR = new DefaultRedisScript<>("""
        if redis.call('EXISTS', KEYS[1]) == 0 then
            redis.call('SET', KEYS[1], ARGV[1])
            redis.call('PEXPIRE', KEYS[1], ARGV[3])
        end
        local v = redis.call('INCRBY', KEYS[1], ARGV[2])
        if v < 0 then
            redis.call('SET', KEYS[1], '0')
            return 0
        end
        return v
        """, Long.class);

    private final LikeRecordMapper likeRecordMapper;
    private final StringRedisTemplate redis;
    private final CounterEventProducer eventProducer;
    @Value("${counter.cache.base-ttl-seconds:7200}")
    private long baseTtlSeconds;
    @Value("${counter.cache.jitter-seconds:1200}")
    private long jitterSeconds;
    @Value("${counter.cache.bitmap-ttl-seconds:2592000}")
    private long bitmapTtlSeconds;



    // 固定 256 把分段锁：按 key 哈希取模，启动时创建、永不删除，避免锁对象生命周期竞态
    private static final int REBUILD_LOCK_STRIPES = 256;
    private static final Object[] REBUILD_LOCKS = new Object[REBUILD_LOCK_STRIPES];
    static {
        for (int i = 0; i < REBUILD_LOCKS.length; i++) {
            REBUILD_LOCKS[i] = new Object();
        }
    }
    private static Object rebuildLockOf(String key) {
        return REBUILD_LOCKS[Math.floorMod(key.hashCode(), REBUILD_LOCK_STRIPES)];
    }

    /** 点赞 */
    public CounterActionResponse toggle(CounterType type, long postId, long userId, boolean on) {
        String bmKey = CounterKeys.bitmap(type.value(), "knowpost", String.valueOf(postId), BitmapShard.chunkOf(userId));
        ensureBitmapReady(type, postId);   // 位图丢了先重建，否则判重会错
        // 1.Lua脚本写Redis位图
        long changed = redis.execute(TOGGLE_BIT, List.of(bmKey),
                String.valueOf(BitmapShard.bitOf(userId)), on ? "1" : "0", String.valueOf(nextBitmapTtlMillis()));

        if(changed != 1L) {
            return new CounterActionResponse(type.value(), on, getCount(postId, type), false);
        }
        // 2.发CounterEvent事件，如果发送失败，把位图改回去(补偿)
        try {
            eventProducer.publish(CounterEvent.of("knowpost",String.valueOf(postId),type,userId,on ? 1:-1));
        } catch (Exception e) {
            redis.execute(TOGGLE_BIT, List.of(bmKey),
                    String.valueOf(BitmapShard.bitOf(userId)), (!on) ? "1" : "0", String.valueOf(nextBitmapTtlMillis()));
            throw new IllegalStateException("点赞失败，请重试", e);
        }
        // 3.写计数键
        long after = applyDeltaAtomic(type, postId, on ? 1 : -1);
        return new CounterActionResponse(type.value(), on, after, true);
    }

    // key 存在则原子增减；缺失时查真值，用 INIT_AND_INCR 初始化并叠加本次 delta
    private long applyDeltaAtomic(CounterType type, long postId, long delta) {
        String key = CounterKeys.knowpost(postId, type);
        Long after = redis.execute(INCR_IF_EXISTS, List.of(key), String.valueOf(delta));
        if (after != null && after >= 0) {
            return after;
        }
        // key 缺失：必须"带增量重建"，不能只 SET 真值，否则本次 delta 丢失
        long truth = likeRecordMapper.countByPostAndType(postId, type.value());
        return initAndIncr(postId, type, truth, delta);
    }

    // 计数键重建公共实现：初始化 + 叠加增量 + TTL + 登记对账索引
    private long initAndIncr(long postId, CounterType type, long truth, long delta) {
        String key = CounterKeys.knowpost(postId, type);
        Long result = redis.execute(INIT_AND_INCR, List.of(key),
                String.valueOf(truth),
                String.valueOf(delta),
                String.valueOf(nextTtlMillis()));
        redis.opsForZSet().add(CounterKeys.INDEX, CounterKeys.indexEntry(postId, type), System.currentTimeMillis());
        return result == null ? Math.max(0, truth + delta) : result;
    }
    // TTL = 基础值 + 抖动，毫秒
    private long nextTtlMillis() {
        return (baseTtlSeconds + ThreadLocalRandom.current().nextLong(jitterSeconds + 1)) * 1000L;
    }


    /** 计数键的读路径，获取计数 */
    public long getCount(long postId, CounterType type) {
        String key = CounterKeys.knowpost(postId, type);
        String count = redis.opsForValue().get(key);
        if (count != null) return Long.parseLong(count);
        // 缓存击穿：固定分段锁做 single-flight，同一段内只允许一个线程重建
        Object lock = rebuildLockOf(key);
        synchronized (lock) {
            // 双重检查：可能已被前一个持锁线程重建完成
            String value = redis.opsForValue().get(key);
            if (value != null) return Long.parseLong(value);
            // 3. 重建
            long truth = likeRecordMapper.countByPostAndType(postId, type.value());
            return initAndIncr(postId, type, truth, 0);
        }
    }

    /** Feed流：批量查计数，MGET，缺失保存 Missing，单独重建 */
    public Map<Long, Long> getCounts(List<Long> postIds, CounterType type) {
        Map<Long, Long> result = new LinkedHashMap<>();
        List<Long> missing = new ArrayList<>();
        if (postIds == null || postIds.isEmpty()) return result;
        List<Long> ids = postIds.stream().distinct().toList(); //distinct 去重
        List<String> keys = ids.stream().map(id -> CounterKeys.knowpost(id, type)).toList();

        // 1.核心：MGET批量查计数键，结果保存List
        List<String> values = redis.opsForValue().multiGet(keys);
        // 2.缺失帖子ID的放入missing,命中的帖子ID和点赞数放入 result
        for (int i = 0; i < ids.size(); i++) {
            String value = values == null ? null : values.get(i);
            if (value == null) {
                missing.add(ids.get(i));
            } else {
                result.put(ids.get(i), Long.parseLong(value));
            }
        }
        // 3.对 Redis缺失的帖子 missing 进行重建
        if (!missing.isEmpty()) {
            Map<Long, Long> truths = new HashMap<>();
            // 3.1批量查 mysql，真值存入 truths
            likeRecordMapper.countByPostIdsAndType(missing, type.value()).forEach(row -> truths.put(row.getPostId(), row.getCnt()));
            for (Long postId : missing) {
                long truth = truths.getOrDefault(postId, 0L);
                // 复用统一重建：只初始化不叠加增量；key 若已被并发写入则返回现值，不覆盖
                result.put(postId, initAndIncr(postId, type, truth, 0));
            }
        }
        Map<Long, Long> ordered = new LinkedHashMap<>();
        for (Long id : postIds) {
            ordered.put(id, result.getOrDefault(id, 0L));
        }
        return ordered;
    }

    // 读位图
    public boolean isLiked(CounterType type, long postId, long userId) {
        ensureBitmapReady(type, postId);   // ← 新增：位图丢了先重建，否则判重会错
        String bmKey = CounterKeys.bitmap(
                type.value(), "knowpost", String.valueOf(postId), BitmapShard.chunkOf(userId));
        Boolean bit = redis.opsForValue().getBit(bmKey, BitmapShard.bitOf(userId));
        return Boolean.TRUE.equals(bit);
    }

    // 批量查'当前用户对一批帖子是否点赞/收藏',批量查 bitmap
    public Set<Long> getActionPostIds(List<Long> postIds, CounterType type, long userId) {
        if (postIds == null || postIds.isEmpty()) return Set.of();
        List<Long> ids = postIds.stream().distinct().toList();
        int bit = Math.toIntExact(BitmapShard.bitOf(userId));
        long chunk = BitmapShard.chunkOf(userId);
        // 1.一次 pipeline：每个帖子查两条命令 → ready 标记 + 位图位
        List<Object> values = redis.executePipelined(
                new org.springframework.data.redis.core.SessionCallback<>() {
                    @Override
                    @SuppressWarnings({"rawtypes", "unchecked"})
                    public Object execute(org.springframework.data.redis.core.RedisOperations ops) {
                        for (Long postId : ids) {
                            String eid = String.valueOf(postId);
                            ops.hasKey(CounterKeys.bitmapReady("knowpost", eid, type.value())); // 查Ready标记
                            ops.opsForValue().getBit(
                                    CounterKeys.bitmap(type.value(), "knowpost", eid, chunk), bit);  // 查位图位
                        }
                        return null;
                    }
                }
        );
        if (values == null) values = List.of();
        // 2.拆结果：ready 的直接信 bit；未就绪的进 notReady
        Set<Long> result = new HashSet<>();
        List<Long> notReady = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            boolean ready = i * 2 + 1 < values.size() && Boolean.TRUE.equals(values.get(i * 2));
            if (!ready) {
                notReady.add(ids.get(i));
                continue;
            }
            if (Boolean.TRUE.equals(values.get(i * 2 + 1))) {
                result.add(ids.get(i));
            }
        }
        // 3.位图未就绪（Redis 重启/淘汰/过期）：一条 SQL 查当前用户在这批帖子里的点赞兜底
        //    不在这里重建位图：批量重建是 N 次全量扫描，交给详情页 isLiked / 点赞 toggle 按需重建
        if (!notReady.isEmpty()) {
            result.addAll(likeRecordMapper.findPostIdsByUserAndType(userId, notReady, type.value()));
        }
        return result;
    }


    // 位图分片 TTL（毫秒），同样带抖动
    private long nextBitmapTtlMillis() {
        return (bitmapTtlSeconds + ThreadLocalRandom.current().nextLong(jitterSeconds + 1)) * 1000L;
    }
    /**
     * 确保某个(帖子, 指标)的位图已经加载过：
     * ready 标记存在 → 直接返回；不存在 → 从 like_record 重建全部 chunk，再写标记。
     * 借用 Step2 的分段锁，避免同一帖子并发重建。
     */
    private void ensureBitmapReady(CounterType type, long postId) {
        String readyKey = CounterKeys.bitmapReady("knowpost", String.valueOf(postId), type.value());
        // 1.ready存在，直接返回
        if (Boolean.TRUE.equals(redis.hasKey(readyKey))) return;
        // 2.ready不存在，单飞锁重建位图
        synchronized (rebuildLockOf(readyKey)) {
            // 2.1 双重检查：可能已被前一个持锁线程重建完成
            if (Boolean.TRUE.equals(redis.hasKey(readyKey))) return;
            // 2.2 找到该帖子的所有点赞用户
            List<Long> userIds = likeRecordMapper.findUserIdsByPostAndType(postId, type.value());
            long ttl = nextBitmapTtlMillis();
            String eid = String.valueOf(postId);
            redis.executePipelined(new org.springframework.data.redis.core.SessionCallback<>() {
                @Override
                @SuppressWarnings({"rawtypes", "unchecked"})
                public Object execute(org.springframework.data.redis.core.RedisOperations ops) {
                    Set<String> touchedChunks = new HashSet<>();
                    for (Long uid : userIds) {
                        String key = CounterKeys.bitmap(type.value(), "knowpost", eid, BitmapShard.chunkOf(uid));
                        ops.opsForValue().setBit(key, BitmapShard.bitOf(uid), true);
                        touchedChunks.add(key);
                    }
                    for (String key : touchedChunks) {
                        ops.expire(key, ttl, TimeUnit.MILLISECONDS);
                    }
                    return null;
                }
            });
            // 3.设置ready标记，TTL 比 最短的chunk 短 1 分钟：保证 marker 存在时 chunk 一定还没过期
            long readyTtl = Math.max(bitmapTtlSeconds * 1000L - 60_000L, 1_000L);
            redis.opsForValue().set(readyKey, "1", Duration.ofMillis(readyTtl));
        }
    }

}
