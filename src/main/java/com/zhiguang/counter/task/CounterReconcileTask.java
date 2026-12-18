package com.zhiguang.counter.task;

import com.zhiguang.counter.mapper.LikeRecordMapper;
import com.zhiguang.counter.model.CounterType;
import com.zhiguang.counter.schema.CounterKeys;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
@RequiredArgsConstructor
public class CounterReconcileTask {

    // 原子修正脚本：cur/truth 差值 ≤ tolerance 的"偏大"视为异步在途，不修
    private static final DefaultRedisScript<Long> CORRECT_COUNTER = new DefaultRedisScript<>("""
            local v = redis.call('GET', KEYS[1])
            if not v then
                return -1
            end
            local cur = tonumber(v)
            local truth = tonumber(ARGV[1])
            local tol = tonumber(ARGV[2])
            local diff = cur - truth
            if diff == 0 then
                return 0
            end
            if diff > 0 and diff <= tol then
                return -2
            end
            local delta = truth - cur
            redis.call('INCRBY', KEYS[1], delta)
            return delta
            """, Long.class);

    // 单轮抽样数量（现在是"最久没对过账的 N 个"，不是随机 N 个）
    private static final int SAMPLE_SIZE = 200;

    private static final String LOCK_KEY = "lock:counter-reconcile";

    @Value("${counter.reconcile.tolerance:1000}")
    private long tolerance;

    private final StringRedisTemplate redis;
    private final LikeRecordMapper likeRecordMapper;
    private final RedissonClient redisson;

    @Scheduled(
            fixedDelayString = "${counter.reconcile.interval-ms:300000}",
            initialDelayString = "${counter.reconcile.initial-delay-ms:30000}")
    public void reconcile() {
        RLock lock = redisson.getLock(LOCK_KEY);
        boolean locked = false;
        try {
            // 抢锁：周期性任务抢不到就跳过本轮，下一轮补 → 不排队
            locked = lock.tryLock(0, TimeUnit.SECONDS);
            if (locked) {
                doReconcile();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[计数对账] 抢锁被中断，跳过本轮");
        } finally {
            // ★ 只有真正拿到锁才释放；否则 unlock 会抛 IllegalMonitorStateException
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    public void doReconcile() {
        // 1.按 score 升序取最久没对过账的 200 个，形成确定性轮询（替代 randomMembers 的随机抽样）
        Set<String> samples = redis.opsForZSet().range(CounterKeys.INDEX, 0, SAMPLE_SIZE - 1);
        if (samples == null || samples.isEmpty()) return;

        long now = System.currentTimeMillis();
        Map<CounterType, List<Long>> byType = new EnumMap<>(CounterType.class);

        // 2.解析 + 清理失效 key + 按指标分组；单条脏数据只踢掉自己，不能拖垮整轮
        for (String sample : samples) {
            try {
                String[] parts = sample.split(":");
                if (parts.length != 2) throw new IllegalArgumentException("索引条目格式非法");
                long postId = Long.parseLong(parts[0]);
                CounterType type = CounterType.fromValue(parts[1]);

                String key = CounterKeys.knowpost(postId, type);
                if (!Boolean.TRUE.equals(redis.hasKey(key))) {
                    // 计数键已过期/被淘汰 → 从索引移除，避免死成员永久占位
                    redis.opsForZSet().remove(CounterKeys.INDEX, sample);
                    continue;
                }
                byType.computeIfAbsent(type, k -> new ArrayList<>()).add(postId);
                // 3.轮询游标推进：查过的挪到队尾（score 刷成当前时间）
                redis.opsForZSet().add(CounterKeys.INDEX, sample, now);
            } catch (Exception e) {
                log.warn("[计数对账] 索引条目非法，已移除: {}", sample, e);
                redis.opsForZSet().remove(CounterKeys.INDEX, sample);
            }
        }
        if (byType.isEmpty()) return;

        // 4.批量查真值：每种指标一条 GROUP BY（≤2 条 SQL 替 200 条单条 SELECT）
        for (Map.Entry<CounterType, List<Long>> entry : byType.entrySet()) {
            CounterType type = entry.getKey();
            List<Long> postIds = entry.getValue();
            Map<Long, Long> truths = new HashMap<>();
            likeRecordMapper.countByPostIdsAndType(postIds, type.value())
                    .forEach(row -> truths.put(row.getPostId(), row.getCnt()));

            for (Long postId : postIds) {
                long truth = truths.getOrDefault(postId, 0L);
                Long r = redis.execute(
                        CORRECT_COUNTER,
                        List.of(CounterKeys.knowpost(postId, type)),
                        String.valueOf(truth),
                        String.valueOf(tolerance));
                // 返回 0=一致 / -1=key消失 / -2=偏大但在容忍内；其余是实际修正的差值
                if (r != null && r != 0 && r != -1 && r != -2) {
                    log.info("[计数对账] 修正 postId={} type={} 差值={}", postId, type.value(), r);
                }
            }
        }
    }
}
