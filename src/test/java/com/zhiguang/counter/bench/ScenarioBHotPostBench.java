package com.zhiguang.counter.bench;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiguang.counter.api.dto.CounterActionResponse;
import com.zhiguang.counter.model.CounterEvent;
import com.zhiguang.counter.model.CounterType;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.utils.Utils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 场景 B：爆款帖热点 + 突发点赞流量。
 *
 * <p>B1：热点行对比 —— 旧方案"主表 like_count 同一行 UPDATE +1" vs 新方案"Redis 计数键 INCR"。
 * 旧方案用临时表 bench_post_counter 等价还原（know_posts.like_count 已删除）。</p>
 *
 * <p>B2：突发流量对比 —— 旧方案"每次点赞同步写一条 like_record" vs 新方案"Kafka 异步批量落库"。</p>
 */
class ScenarioBHotPostBench extends CounterScenarioSupport {

    private static final long POST_HOT = TEST_POST_BASE + 2;
    private static final long POST_BURST = TEST_POST_BASE + 3;
    private static final long POST_PARTITION = TEST_POST_BASE + 50;

    @Autowired
    private ObjectMapper objectMapper;

    @AfterEach
    void tearDown() {
        cleanupPost(POST_HOT);
        cleanupPost(POST_BURST);
        cleanupPost(POST_PARTITION);
        jdbc.execute("DROP TABLE IF EXISTS bench_post_counter");
    }

    /** B1：200 并发不同用户赞同一篇爆款帖，3 轮取中位 */
    @Test
    void b1_hotRow_oldUpdate_vs_redisCounter() throws Exception {
        int n = 200;
        int rounds = 3;

        jdbc.execute("CREATE TABLE IF NOT EXISTS bench_post_counter (" +
                "post_id BIGINT PRIMARY KEY, like_count INT NOT NULL)");

        List<String> csv = new ArrayList<>();
        List<Double> oldP99 = new ArrayList<>();
        List<Double> newP99 = new ArrayList<>();
        List<Long> oldLockWaits = new ArrayList<>();
        List<Long> newLockWaits = new ArrayList<>();
        List<Double> oldThroughput = new ArrayList<>();
        List<Double> newThroughput = new ArrayList<>();

        for (int round = 1; round <= rounds; round++) {
            // ===== 旧方案基线：同一行 UPDATE like_count = like_count + 1 =====
            jdbc.update("DELETE FROM bench_post_counter WHERE post_id = ?", POST_HOT);
            jdbc.update("INSERT INTO bench_post_counter (post_id, like_count) VALUES (?, 0)", POST_HOT);
            long lockBefore = mysqlStatus("INNODB_ROW_LOCK_WAITS");
            List<Double> oldLat = Collections.synchronizedList(new ArrayList<>());
            BenchUtil.RunSummary oldRun = BenchUtil.runThreads(n, i -> {
                long t0 = System.nanoTime();
                try {
                    jdbc.update("UPDATE bench_post_counter SET like_count = like_count + 1 WHERE post_id = ?", POST_HOT);
                } finally {
                    oldLat.add((System.nanoTime() - t0) / 1e6);
                }
            });
            long oldLockDelta = mysqlStatus("INNODB_ROW_LOCK_WAITS") - lockBefore;
            BenchUtil.Stats oldStats = BenchUtil.stats(oldLat, oldRun.wallMs());
            long oldCounter = jdbc.queryForObject(
                    "SELECT like_count FROM bench_post_counter WHERE post_id = ?", Long.class, POST_HOT);
            benchLog("B1 旧方案(热点行UPDATE) 第" + round + "轮: counter=" + oldCounter
                    + " lockWaits+=" + oldLockDelta + " | " + oldStats.line());
            oldP99.add(oldStats.p99Ms());
            oldLockWaits.add(oldLockDelta);
            oldThroughput.add(oldStats.throughput());
            csv.add("old-update-hot-row,round-" + round + "," + n + "," + oldStats.p50Ms() + "," + oldStats.p99Ms()
                    + "," + oldStats.wallMs() + "," + String.format("%.0f", oldStats.throughput())
                    + "," + oldLockDelta + "," + oldCounter);

            // ===== 新方案：200 个不同用户 toggle（Redis 位图判重 + INCR + Kafka） =====
            cleanupPost(POST_HOT);
            ensurePost(POST_HOT);
            long uidBase = TEST_UID_BASE + 1_000_000L + round * 10_000L;
            long lockBefore2 = mysqlStatus("INNODB_ROW_LOCK_WAITS");
            List<Double> newLat = Collections.synchronizedList(new ArrayList<>());
            BenchUtil.RunSummary newRun = BenchUtil.runThreads(n, i -> {
                long t0 = System.nanoTime();
                try {
                    CounterActionResponse r = counterService.toggle(CounterType.LIKE, POST_HOT, uidBase + i, true);
                    assertTrue(r.changed());
                } finally {
                    newLat.add((System.nanoTime() - t0) / 1e6);
                }
            });
            awaitTrue("200 条明细落库", 30000, () -> dbCount(POST_HOT, "like") == n);
            // 必须在消费端批量落库完成后再读锁等待，否则会漏掉异步写明细阶段的锁竞争
            long newLockDelta = mysqlStatus("INNODB_ROW_LOCK_WAITS") - lockBefore2;
            long redisCount = counterService.getCount(POST_HOT, CounterType.LIKE);
            BenchUtil.Stats newStats = BenchUtil.stats(newLat, newRun.wallMs());
            benchLog("B1 新方案(Redis计数+Kafka) 第" + round + "轮: redisCount=" + redisCount
                    + " dbRows=" + dbCount(POST_HOT, "like") + " lockWaits+=" + newLockDelta
                    + " errors=" + newRun.errors().size() + " | " + newStats.line());
            newP99.add(newStats.p99Ms());
            newLockWaits.add(newLockDelta);
            newThroughput.add(newStats.throughput());
            csv.add("new-redis-counter,round-" + round + "," + n + "," + newStats.p50Ms() + "," + newStats.p99Ms()
                    + "," + newStats.wallMs() + "," + String.format("%.0f", newStats.throughput())
                    + "," + newLockDelta + "," + redisCount);

            assertEquals(0, newRun.errors().size(), "并发异常: " + newRun.errors());
            assertEquals(n, redisCount, "Redis 计数应等于 200");
            assertEquals(n, dbCount(POST_HOT, "like"), "like_record 应等于 200");
        }

        benchLog("B1 汇总(中位): 旧方案 p99=" + BenchUtil.median(oldP99) + "ms throughput="
                + BenchUtil.median(oldThroughput) + "/s lockWaits=" + BenchUtil.median(oldLockWaits.stream().map(Long::doubleValue).toList())
                + " | 新方案 p99=" + BenchUtil.median(newP99) + "ms throughput="
                + BenchUtil.median(newThroughput) + "/s lockWaits="
                + BenchUtil.median(newLockWaits.stream().map(Long::doubleValue).toList()));
        BenchUtil.writeCsv("scenario-b-hot-post.csv",
                "scheme,round,n,p50_ms,p99_ms,wall_ms,throughput_per_s,innodb_lock_waits_delta,count", csv);
    }

    /** B2：突发 500 次点赞（200 线程）—— 同步单条 INSERT 明细 vs Kafka 异步批量落库 */
    @Test
    void b2_burst_syncInsert_vs_kafkaBatch() throws Exception {
        int ops = 500;
        int threads = 200;

        // ===== 旧方案基线：一次点赞同步做三件事（查帖子存在 → 写 like_record 明细 → 主表 like_count +1） =====
        cleanupPost(POST_BURST);
        ensurePost(POST_BURST);
        jdbc.execute("CREATE TABLE IF NOT EXISTS bench_post_counter (post_id BIGINT PRIMARY KEY, like_count INT NOT NULL)");
        jdbc.update("DELETE FROM bench_post_counter WHERE post_id = ?", POST_BURST);
        jdbc.update("INSERT INTO bench_post_counter (post_id, like_count) VALUES (?, 0)", POST_BURST);
        long comBefore = mysqlStatus("Com_insert") + mysqlStatus("Com_insert_select");
        long lockBefore = mysqlStatus("INNODB_ROW_LOCK_WAITS");
        List<Double> oldLat = Collections.synchronizedList(new ArrayList<>());
        BenchUtil.RunSummary oldRun = BenchUtil.runThreads(threads, t -> {
            for (int k = t; k < ops; k += threads) {
                long uid = TEST_UID_BASE + 2_000_000L + k;
                long t0 = System.nanoTime();
                try {
                    Integer exists = jdbc.queryForObject(
                            "SELECT COUNT(*) FROM know_posts WHERE id = ? AND status != 'deleted'",
                            Integer.class, POST_BURST);
                    if (exists != null && exists > 0) {
                        jdbc.update("INSERT IGNORE INTO like_record (user_id, post_id, type) VALUES (?,?, 'like')",
                                uid, POST_BURST);
                        jdbc.update("UPDATE bench_post_counter SET like_count = like_count + 1 WHERE post_id = ?",
                                POST_BURST);
                    }
                } finally {
                    oldLat.add((System.nanoTime() - t0) / 1e6);
                }
            }
        });
        long oldComInsert = mysqlStatus("Com_insert") + mysqlStatus("Com_insert_select") - comBefore;
        long oldLockDelta = mysqlStatus("INNODB_ROW_LOCK_WAITS") - lockBefore;
        BenchUtil.Stats oldStats = BenchUtil.stats(oldLat, oldRun.wallMs());
        long oldRows = dbCount(POST_BURST, "like");
        long oldCounter = jdbc.queryForObject("SELECT like_count FROM bench_post_counter WHERE post_id = ?", Long.class, POST_BURST);
        benchLog("B2 旧方案(查帖子+同步INSERT明细+主表计数) 500次: rows=" + oldRows + " counter=" + oldCounter + " insertSQL=" + oldComInsert
                + " lockWaits+=" + oldLockDelta + " errors=" + oldRun.errors().size() + " | " + oldStats.line());

        // ===== 新方案：toggle（Redis + Kafka），消费端批量落库 =====
        cleanupPost(POST_BURST);
        ensurePost(POST_BURST);
        long comBefore2 = mysqlStatus("Com_insert") + mysqlStatus("Com_insert_select");
        long lockBefore2 = mysqlStatus("INNODB_ROW_LOCK_WAITS");
        List<Double> newLat = Collections.synchronizedList(new ArrayList<>());
        long e2eStart = System.nanoTime();
        BenchUtil.RunSummary newRun = BenchUtil.runThreads(threads, t -> {
            for (int k = t; k < ops; k += threads) {
                long uid = TEST_UID_BASE + 3_000_000L + k;
                long t0 = System.nanoTime();
                try {
                    CounterActionResponse r = counterService.toggle(CounterType.LIKE, POST_BURST, uid, true);
                    assertTrue(r.changed());
                } finally {
                    newLat.add((System.nanoTime() - t0) / 1e6);
                }
            }
        });
        long toggleWallMs = newRun.wallMs();
        awaitTrue("500 条明细落库", 60000, () -> dbCount(POST_BURST, "like") == ops);
        long e2eMs = (System.nanoTime() - e2eStart) / 1_000_000;
        long newComInsert = mysqlStatus("Com_insert") + mysqlStatus("Com_insert_select") - comBefore2;
        long newLockDelta = mysqlStatus("INNODB_ROW_LOCK_WAITS") - lockBefore2;
        BenchUtil.Stats newStats = BenchUtil.stats(newLat, toggleWallMs);
        long redisCount = counterService.getCount(POST_BURST, CounterType.LIKE);
        long newRows = dbCount(POST_BURST, "like");
        benchLog("B2 新方案(Redis+Kafka批量) 500次: redisCount=" + redisCount + " rows=" + newRows
                + " insertSQL=" + newComInsert + " lockWaits+=" + newLockDelta
                + " e2eMs=" + e2eMs + " errors=" + newRun.errors().size() + " | " + newStats.line());

        assertEquals(0, oldRun.errors().size(), "旧方案异常: " + oldRun.errors());
        assertEquals(0, newRun.errors().size(), "新方案异常: " + newRun.errors());
        assertEquals(ops, oldRows);
        assertEquals(ops, redisCount);
        assertEquals(ops, newRows);

        List<String> csv = new ArrayList<>();
        csv.add("old-sync-insert,500," + oldStats.p50Ms() + "," + oldStats.p99Ms() + "," + oldStats.wallMs() + ","
                + String.format("%.0f", oldStats.throughput()) + "," + oldComInsert + "," + oldLockDelta + ","
                + oldRows + ",-");
        csv.add("new-kafka-batch,500," + newStats.p50Ms() + "," + newStats.p99Ms() + "," + newStats.wallMs() + ","
                + String.format("%.0f", newStats.throughput()) + "," + newComInsert + "," + newLockDelta + ","
                + newRows + "," + e2eMs);
        BenchUtil.writeCsv("scenario-b-burst.csv",
                "scheme,ops,p50_ms,p99_ms,toggle_wall_ms,throughput_per_s,insert_sql_count,innodb_lock_waits_delta,rows,e2e_ms",
                csv);
    }

    /** B3：Kafka 重复投递同一事件 —— 消费端幂等，明细不翻倍 */
    @Test
    void b3_duplicateDelivery_idempotent() throws Exception {
        cleanupPost(POST_BURST);
        ensurePost(POST_BURST);
        long uid = TEST_UID_BASE + 4_000_000L;
        CounterEvent ev = CounterEvent.of("knowpost", String.valueOf(POST_BURST), CounterType.LIKE, uid, 1);
        eventProducer.publish(ev);
        eventProducer.publish(ev);
        awaitTrue("重复投递只落 1 行", 15000, () -> dbUserRow(POST_BURST, uid, "like") == 1);
        Thread.sleep(500);
        long rows = dbUserRow(POST_BURST, uid, "like");
        benchLog("B3 同一事件重复投递 2 次: dbRows=" + rows);
        assertEquals(1, rows, "重复投递不能产生重复明细行");
    }

    /**
     * B4：分区键 eid:uid —— 同一帖子同一用户的事件必须落同一分区。
     * <p>这是 A4「最终状态=最后意图」和消费端「批内末态合并」成立的前提：同 key 同分区保证局部有序。</p>
     */
    @Test
    void b4_partitionKey_samePostAndUserStickToSamePartition() throws Exception {
        cleanupPost(POST_PARTITION);
        ensurePost(POST_PARTITION);
        String topic = "counter-events";
        int partitions = kafkaTemplate.partitionsFor(topic).size();
        assertTrue(partitions > 1, "counter-events 应为多分区，实际 " + partitions);

        long uid = TEST_UID_BASE + 4_500_000L;
        // 与 CounterEventProducer 的分区键格式保持一致：eid + ":" + uid
        String key = POST_PARTITION + ":" + uid;
        CounterEvent ev = CounterEvent.of("knowpost", String.valueOf(POST_PARTITION), CounterType.LIKE, uid, 1);
        String payload = objectMapper.writeValueAsString(ev);

        RecordMetadata first = kafkaTemplate.send(topic, key, payload).get().getRecordMetadata();
        RecordMetadata second = kafkaTemplate.send(topic, key, payload).get().getRecordMetadata();
        int expected = Utils.toPositive(Utils.murmur2(key.getBytes(StandardCharsets.UTF_8))) % partitions;

        benchLog("B4 分区键=" + key + " partitions=" + partitions
                + " send1.partition=" + first.partition() + " send2.partition=" + second.partition()
                + " 默认分区器期望=" + expected);
        assertEquals(first.partition(), second.partition(), "同一 eid:uid 的多次发送必须落同一分区");
        assertEquals(expected, first.partition(), "分区应由 eid:uid 键经默认分区器（murmur2）决定");

        awaitTrue("B4 事件落库", 15000, () -> dbUserRow(POST_PARTITION, uid, "like") == 1);
    }
}
