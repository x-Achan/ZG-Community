package com.zhiguang.counter.bench;

import com.zhiguang.counter.event.CounterEventProducer;
import com.zhiguang.counter.model.CounterType;
import com.zhiguang.counter.schema.CounterKeys;
import com.zhiguang.counter.service.CounterService;
import com.zhiguang.counter.task.CounterReconcileTask;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.Trigger;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * 计数压测公共支撑：测试数据隔离（专用帖子 ID + 合成用户 ID）、MySQL/Redis 辅助查询。
 * 对账定时任务延迟调到 24h，避免测试期间自动跑；需要时测试里手动调 doReconcile()。
 */
@SpringBootTest(properties = {
        "counter.reconcile.initial-delay-ms=86400000",
        "relation.reconcile.initial-delay-ms=86400000"
})
@Import(CounterScenarioSupport.NoSchedulingConfig.class)
public abstract class CounterScenarioSupport {

    /** 压测期间屏蔽所有 @Scheduled 任务（热门榜重建是硬编码 10s 延迟，会往 Com_select 里灌查询噪声） */
    @TestConfiguration
    public static class NoSchedulingConfig {
        @Bean
        public TaskScheduler taskScheduler() {
            return new TaskScheduler() {
                @Override
                public ScheduledFuture<?> schedule(Runnable task, Trigger trigger) {
                    return NoopFuture.INSTANCE;
                }

                @Override
                public ScheduledFuture<?> schedule(Runnable task, Date startTime) {
                    return NoopFuture.INSTANCE;
                }

                @Override
                public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Date startTime, long period) {
                    return NoopFuture.INSTANCE;
                }

                @Override
                public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, long period) {
                    return NoopFuture.INSTANCE;
                }

                @Override
                public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Date startTime, long delay) {
                    return NoopFuture.INSTANCE;
                }

                @Override
                public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, long delay) {
                    return NoopFuture.INSTANCE;
                }

                @Override
                public ScheduledFuture<?> schedule(Runnable task, Instant startTime) {
                    return NoopFuture.INSTANCE;
                }

                @Override
                public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Instant startTime, Duration period) {
                    return NoopFuture.INSTANCE;
                }

                @Override
                public ScheduledFuture<?> scheduleAtFixedRate(Runnable task, Duration period) {
                    return NoopFuture.INSTANCE;
                }

                @Override
                public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Instant startTime, Duration delay) {
                    return NoopFuture.INSTANCE;
                }

                @Override
                public ScheduledFuture<?> scheduleWithFixedDelay(Runnable task, Duration delay) {
                    return NoopFuture.INSTANCE;
                }
            };
        }
    }

    static final class NoopFuture implements ScheduledFuture<Object> {
        static final NoopFuture INSTANCE = new NoopFuture();

        @Override
        public long getDelay(TimeUnit unit) {
            return 0;
        }

        @Override
        public int compareTo(Delayed o) {
            return 0;
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            return false;
        }

        @Override
        public boolean isCancelled() {
            return true;
        }

        @Override
        public boolean isDone() {
            return true;
        }

        @Override
        public Object get() {
            return null;
        }

        @Override
        public Object get(long timeout, TimeUnit unit) {
            return null;
        }
    }

    protected static final long TEST_POST_BASE = 990_000_000_000_000_000L;
    /** 合成用户 ID 起点：与真实用户 ID 完全不重叠 */
    protected static final long TEST_UID_BASE = 990_000_000_000_010_000L;
    /** 测试帖作者：开发库 users 表里已有的用户 */
    protected static final long CREATOR_ID = 8L;

    @Autowired
    protected CounterService counterService;
    @Autowired
    protected CounterReconcileTask reconcileTask;
    @Autowired
    protected StringRedisTemplate redis;
    @Autowired
    protected JdbcTemplate jdbc;
    @Autowired
    protected CounterEventProducer eventProducer;

    @Autowired
    private KafkaListenerEndpointRegistry kafkaListenerRegistry;
    @Autowired
    private javax.sql.DataSource dataSource;
    @Autowired
    protected KafkaTemplate<String, String> kafkaTemplate;

    @BeforeEach
    void disableScheduledNoise() throws Exception {
        // 只保留计数事件消费者；停掉关系/Feed 投影消费者，避免它们处理 canal-outbox 时产生 DB/Redis 噪声
        for (MessageListenerContainer c : kafkaListenerRegistry.getListenerContainers()) {
            String[] topics = c.getContainerProperties().getTopics();
            boolean isCounter = topics != null && Arrays.asList(topics).contains("counter-events");
            if (!isCounter && c.isRunning()) {
                c.stop();
            }
        }
        // 预热 Hikari 连接池并等它真正填满：MySQL 驱动每建一条物理连接会执行若干 SELECT @@session... 初始化查询，
        // 会污染 Com_select 统计；等池子建满 50 条连接后，测量窗口内就不会再有连接初始化噪声。
        BenchUtil.runThreads(50, i -> jdbc.queryForObject("SELECT SLEEP(0.15)", Integer.class));
        HikariDataSource hds = dataSource.unwrap(HikariDataSource.class);
        long deadline = System.currentTimeMillis() + 20_000;
        while (System.currentTimeMillis() < deadline
                && hds.getHikariPoolMXBean().getTotalConnections() < 50) {
            Thread.sleep(50);
        }
        // 预热 Redis 连接 + Kafka producer 元数据/连接，避免冷启动开销混进压测数据
        redis.hasKey("bench:warm");
        kafkaTemplate.partitionsFor("counter-events");
    }

    protected static void benchLog(String msg) {
        System.out.println("[BENCH] " + msg);
    }

    protected void ensurePost(long postId) {
        jdbc.update("INSERT IGNORE INTO know_posts " +
                        "(id, creator_id, title, status, visible, type, create_time, update_time, publish_time) " +
                        "VALUES (?, ?, 'bench-test', 'published', 'public', 'image_text', NOW(), NOW(), NOW())",
                postId, CREATOR_ID);
    }

    /** 删除测试帖的 DB 数据与 Redis 痕迹（计数键、位图、ready、对账索引） */
    protected void cleanupPost(long postId) {
        jdbc.update("DELETE FROM like_record WHERE post_id = ?", postId);
        jdbc.update("DELETE FROM know_posts WHERE id = ?", postId);
        resetRedisState(postId);
    }

    /** 只清 Redis 侧状态，保留 DB 数据 */
    protected void resetRedisState(long postId) {
        redis.delete(List.of(
                CounterKeys.knowpost(postId, CounterType.LIKE),
                CounterKeys.knowpost(postId, CounterType.FAV),
                CounterKeys.bitmapReady("knowpost", String.valueOf(postId), "like"),
                CounterKeys.bitmapReady("knowpost", String.valueOf(postId), "fav")));
        deleteByPattern("bitmap:knowpost:" + postId + ":*");
        redis.opsForZSet().remove(CounterKeys.INDEX,
                postId + ":like", postId + ":fav");
    }

    /** 只删位图与 ready 标记，模拟 Redis 重启/淘汰后位图丢失 */
    protected void deleteBitmap(long postId) {
        redis.delete(CounterKeys.bitmapReady("knowpost", String.valueOf(postId), "like"));
        deleteByPattern("bitmap:knowpost:" + postId + ":like:*");
    }

    /**
     * 快照并清空对账索引，让 D2/D3 只处理自己造的样本（跑完用 restoreIndex 还原）。
     * 避免依赖"自己的条目恰好是 score 最小的一批"这种环境假设。
     */
    protected Map<String, Double> snapshotAndClearIndex() {
        Map<String, Double> snapshot = new LinkedHashMap<>();
        Set<ZSetOperations.TypedTuple<String>> tuples =
                redis.opsForZSet().rangeWithScores(CounterKeys.INDEX, 0, -1);
        if (tuples != null) {
            for (ZSetOperations.TypedTuple<String> t : tuples) {
                snapshot.put(t.getValue(), t.getScore() == null ? 0d : t.getScore());
            }
        }
        redis.delete(CounterKeys.INDEX);
        return snapshot;
    }

    protected void restoreIndex(Map<String, Double> snapshot) {
        redis.delete(CounterKeys.INDEX);
        if (snapshot != null) {
            snapshot.forEach((member, score) -> redis.opsForZSet().add(CounterKeys.INDEX, member, score));
        }
    }

    protected void deleteByPattern(String pattern) {
        Set<String> keys = redis.keys(pattern);
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    protected long dbCount(long postId, String type) {
        Long v = jdbc.queryForObject(
                "SELECT COUNT(*) FROM like_record WHERE post_id = ? AND type = ?", Long.class, postId, type);
        return v == null ? 0 : v;
    }

    protected long dbUserRow(long postId, long userId, String type) {
        Long v = jdbc.queryForObject(
                "SELECT COUNT(*) FROM like_record WHERE post_id = ? AND user_id = ? AND type = ?",
                Long.class, postId, userId, type);
        return v == null ? 0 : v;
    }

    /** 直接批量插入明细，用于快速造"历史点赞数据"（不走 Kafka） */
    protected void insertLikeRows(long postId, String type, long startUid, int count) {
        int batch = 500;
        for (int off = 0; off < count; off += batch) {
            int n = Math.min(batch, count - off);
            StringBuilder sb = new StringBuilder("INSERT IGNORE INTO like_record (user_id, post_id, type) VALUES ");
            List<Object> args = new ArrayList<>(n * 3);
            for (int j = 0; j < n; j++) {
                if (j > 0) sb.append(',');
                sb.append("(?,?,?)");
                args.add(startUid + off + j);
                args.add(postId);
                args.add(type);
            }
            jdbc.update(sb.toString(), args.toArray());
        }
    }

    /** MySQL 全局状态计数（Com_select / Com_insert / Innodb_row_lock_waits ...），用 SHOW GLOBAL STATUS 避免自身算进 Com_select */
    protected long mysqlStatus(String variableName) {
        List<Map<String, Object>> rows = jdbc.queryForList("SHOW GLOBAL STATUS");
        for (Map<String, Object> row : rows) {
            if (variableName.equalsIgnoreCase(String.valueOf(row.get("Variable_name")))) {
                return Long.parseLong(String.valueOf(row.get("Value")));
            }
        }
        throw new IllegalStateException("未找到 MySQL 状态变量: " + variableName);
    }

    protected long comSelectDelta(long before) {
        return mysqlStatus("Com_select") - before;
    }

    protected void awaitTrue(String desc, long timeoutMs, BooleanSupplier condition) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        fail("等待超时(" + timeoutMs + "ms): " + desc);
    }
}
