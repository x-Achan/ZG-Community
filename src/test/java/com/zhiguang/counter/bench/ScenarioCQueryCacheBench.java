package com.zhiguang.counter.bench;

import com.zhiguang.counter.api.dto.CounterActionResponse;
import com.zhiguang.counter.model.CounterType;
import com.zhiguang.counter.schema.BitmapShard;
import com.zhiguang.counter.schema.CounterKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 场景 C：高频读 + 缓存失效瞬间回源 + TTL 防雪崩。
 *
 * <p>C1：缓存失效瞬间 200 并发 getCount —— 无锁 200 次 COUNT(*) vs 分段锁 single-flight 只回源 1 次。</p>
 * <p>C2：Feed 20 条帖子取计数 —— 循环 20 次 getCount vs 一次 getCounts(MGET + 批量 GROUP BY)。</p>
 * <p>C3：TTL 抖动分布 —— 固定 TTL 同时过期 vs 基础 TTL + 随机抖动。</p>
 */
class ScenarioCQueryCacheBench extends CounterScenarioSupport {

    private static final long POST_QUERY = TEST_POST_BASE + 4;
    private static final long POST_TTL = TEST_POST_BASE + 5;
    private static final long MGET_BASE = TEST_POST_BASE + 100;
    private static final int MGET_POSTS = 20;

    @AfterEach
    void tearDown() {
        cleanupPost(POST_QUERY);
        cleanupPost(POST_TTL);
        for (int i = 0; i < MGET_POSTS; i++) {
            cleanupPost(MGET_BASE + i);
        }
        // 清掉 TTL 实验用的合成 key（900..1049）
        for (long id = TEST_POST_BASE + 900; id <= TEST_POST_BASE + 1049; id++) {
            redis.delete(List.of(CounterKeys.knowpost(id, CounterType.LIKE), CounterKeys.knowpost(id, CounterType.FAV)));
            redis.opsForZSet().remove(CounterKeys.INDEX, id + ":like", id + ":fav");
        }
    }

    /** C1：缓存击穿瞬间 200 并发读同一帖计数 */
    @Test
    void c1_cacheBreakdown_singleFlight() throws Exception {
        int n = 200;
        cleanupPost(POST_QUERY);
        ensurePost(POST_QUERY);
        insertLikeRows(POST_QUERY, "like", TEST_UID_BASE + 5_000_000L, 50);

        // ===== 旧方案基线：缓存失效后 200 个请求各自回源 COUNT(*) =====
        long selBefore = mysqlStatus("COM_SELECT");
        List<Double> oldLat = Collections.synchronizedList(new ArrayList<>());
        BenchUtil.RunSummary oldRun = BenchUtil.runThreads(n, i -> {
            long t0 = System.nanoTime();
            try {
                Long c = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM like_record WHERE post_id = ? AND type = 'like'",
                        Long.class, POST_QUERY);
                assertTrue(c != null && c == 50L);
            } finally {
                oldLat.add((System.nanoTime() - t0) / 1e6);
            }
        });
        long oldSelects = comSelectDelta(selBefore);
        BenchUtil.Stats oldStats = BenchUtil.stats(oldLat, oldRun.wallMs());
        benchLog("C1 旧方案(无锁并发回源) 200并发: 回源SELECT=" + oldSelects
                + " errors=" + oldRun.errors().size() + " | " + oldStats.line());

        // ===== 新方案：删掉计数 key，200 并发 getCount（分段锁 single-flight） =====
        resetRedisState(POST_QUERY);
        long selBefore2 = mysqlStatus("COM_SELECT");
        List<Double> newLat = Collections.synchronizedList(new ArrayList<>());
        List<Long> values = Collections.synchronizedList(new ArrayList<>());
        BenchUtil.RunSummary newRun = BenchUtil.runThreads(n, i -> {
            long t0 = System.nanoTime();
            try {
                values.add(counterService.getCount(POST_QUERY, CounterType.LIKE));
            } finally {
                newLat.add((System.nanoTime() - t0) / 1e6);
            }
        });
        long newSelects = comSelectDelta(selBefore2);
        BenchUtil.Stats newStats = BenchUtil.stats(newLat, newRun.wallMs());
        benchLog("C1 新方案(single-flight) 200并发: 回源SELECT=" + newSelects
                + " errors=" + newRun.errors().size() + " | " + newStats.line());

        assertEquals(0, oldRun.errors().size(), "旧方案异常: " + oldRun.errors());
        assertEquals(0, newRun.errors().size(), "新方案异常: " + newRun.errors());
        assertTrue(oldSelects >= n - 5, "无锁基线应产生约 200 次 SELECT，实际 " + oldSelects);
        assertTrue(newSelects <= 2, "single-flight 回源 SELECT 应只有 1 次（+状态查询自身），实际 " + newSelects);
        for (Long v : values) assertEquals(50L, v, "并发读到的计数应全部为 50");

        List<String> csv = new ArrayList<>();
        csv.add("old-no-lock,200," + oldStats.p50Ms() + "," + oldStats.p99Ms() + "," + oldStats.wallMs() + ","
                + String.format("%.0f", oldStats.throughput()) + "," + oldSelects);
        csv.add("new-single-flight,200," + newStats.p50Ms() + "," + newStats.p99Ms() + "," + newStats.wallMs() + ","
                + String.format("%.0f", newStats.throughput()) + "," + newSelects);
        BenchUtil.writeCsv("scenario-c-singleflight.csv",
                "scheme,n,p50_ms,p99_ms,wall_ms,throughput_per_s,db_select_count", csv);
    }

    /** C2：Feed 20 条帖子取计数 —— 循环单查 vs MGET 批量查（冷/热两种路径） */
    @Test
    void c2_mget_vs_loop() throws Exception {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < MGET_POSTS; i++) {
            long postId = MGET_BASE + i;
            cleanupPost(postId);
            ensurePost(postId);
            insertLikeRows(postId, "like", TEST_UID_BASE + 5_100_000L + i * 100L, 5);
            ids.add(postId);
        }
        // 预热：初始化计数键
        counterService.getCounts(ids, CounterType.LIKE);

        // ===== 热路径：计数已缓存，比较 20 次单查 vs 1 次 MGET 的耗时 =====
        // 两边先各预热 100 轮抹平 JIT 编译差异，再交替先后顺序跑 5 轮取中位数
        for (int it = 0; it < 100; it++) {
            for (Long id : ids) counterService.getCount(id, CounterType.LIKE);
            counterService.getCounts(ids, CounterType.LIKE);
        }
        int iters = 200;
        List<Double> loopWarmSamples = new ArrayList<>();
        List<Double> mgetWarmSamples = new ArrayList<>();
        for (int round = 0; round < 5; round++) {
            if (round % 2 == 0) {
                loopWarmSamples.add(measureLoopWarm(ids, iters));
                mgetWarmSamples.add(measureMgetWarm(ids, iters));
            } else {
                mgetWarmSamples.add(measureMgetWarm(ids, iters));
                loopWarmSamples.add(measureLoopWarm(ids, iters));
            }
        }
        double loopWarmAvgMs = BenchUtil.median(loopWarmSamples);
        double mgetWarmAvgMs = BenchUtil.median(mgetWarmSamples);

        // ===== 冷路径：计数键全失效，比较回源 SQL 次数 =====
        for (Long id : ids) resetRedisState(id);
        long selBefore = mysqlStatus("COM_SELECT");
        long t2 = System.nanoTime();
        for (Long id : ids) counterService.getCount(id, CounterType.LIKE);
        double loopColdMs = (System.nanoTime() - t2) / 1e6;
        long loopColdSelects = comSelectDelta(selBefore);

        for (Long id : ids) resetRedisState(id);
        long selBefore2 = mysqlStatus("COM_SELECT");
        long t3 = System.nanoTime();
        counterService.getCounts(ids, CounterType.LIKE);
        double mgetColdMs = (System.nanoTime() - t3) / 1e6;
        long mgetColdSelects = comSelectDelta(selBefore2);

        benchLog("C2 热路径 20帖取计数(预热+5轮交替中位): 循环单查 avg=" + String.format("%.2f", loopWarmAvgMs)
                + "ms vs MGET avg=" + String.format("%.2f", mgetWarmAvgMs) + "ms");
        benchLog("C2 冷路径 20帖回源: 循环单查 selects=" + loopColdSelects + " time=" + String.format("%.1f", loopColdMs)
                + "ms vs 批量 selects=" + mgetColdSelects + " time=" + String.format("%.1f", mgetColdMs) + "ms");

        assertTrue(loopColdSelects >= MGET_POSTS - 2, "循环冷路径应约 20 次 SELECT，实际 " + loopColdSelects);
        assertTrue(mgetColdSelects <= 2, "批量冷路径应只 1 次 GROUP BY（+状态查询自身），实际 " + mgetColdSelects);

        List<String> csv = new ArrayList<>();
        csv.add("loop-single,hot,20," + String.format("%.3f", loopWarmAvgMs) + ",-");
        csv.add("mget-batch,hot,20," + String.format("%.3f", mgetWarmAvgMs) + ",-");
        csv.add("loop-single,cold,20," + String.format("%.3f", loopColdMs) + "," + loopColdSelects);
        csv.add("mget-batch,cold,20," + String.format("%.3f", mgetColdMs) + "," + mgetColdSelects);
        BenchUtil.writeCsv("scenario-c-mget.csv", "scheme,path,posts,time_ms,db_select_count", csv);
    }

    /** C3：TTL 抖动分布 + 位图 ready 标记 TTL 关系 */
    @Test
    void c3_ttlJitter() {
        int n = 100;
        long jitterBase = TEST_POST_BASE + 900;
        // 先清掉可能残留的合成 key，避免读到上一轮剩余 TTL
        for (long id = TEST_POST_BASE + 900; id <= TEST_POST_BASE + 1049; id++) {
            redis.delete(List.of(CounterKeys.knowpost(id, CounterType.LIKE), CounterKeys.knowpost(id, CounterType.FAV)));
            redis.opsForZSet().remove(CounterKeys.INDEX, id + ":like", id + ":fav");
        }
        List<Long> jitterTtlMs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            long postId = jitterBase + i;
            counterService.getCount(postId, CounterType.LIKE);
            Long pttl = redis.getExpire(CounterKeys.knowpost(postId, CounterType.LIKE), TimeUnit.MILLISECONDS);
            jitterTtlMs.add(pttl == null ? -1 : pttl);
        }
        // 固定 TTL 对照：100 个 key 都设 7200s
        long fixedBase = TEST_POST_BASE + 950;
        List<Long> fixedTtlMs = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String key = CounterKeys.knowpost(fixedBase + i, CounterType.LIKE);
            redis.opsForValue().set(key, "0", Duration.ofSeconds(7200));
        }
        for (int i = 0; i < n; i++) {
            Long pttl = redis.getExpire(CounterKeys.knowpost(fixedBase + i, CounterType.LIKE), TimeUnit.MILLISECONDS);
            fixedTtlMs.add(pttl == null ? -1 : pttl);
        }

        Set<Long> jitterDistinctSec = new TreeSet<>();
        for (long ms : jitterTtlMs) jitterDistinctSec.add(ms / 1000);
        long jitterMin = Collections.min(jitterTtlMs), jitterMax = Collections.max(jitterTtlMs);
        long fixedMin = Collections.min(fixedTtlMs), fixedMax = Collections.max(fixedTtlMs);

        benchLog("C3 TTL 抖动(100 key): 取值个数=" + jitterDistinctSec.size()
                + " 范围=" + (jitterMin / 1000) + "s~" + (jitterMax / 1000) + "s 极差=" + ((jitterMax - jitterMin) / 1000) + "s");
        benchLog("C3 TTL 固定对照(100 key, EX 7200): 极差=" + (fixedMax - fixedMin) + "ms（同一秒集体过期）");

        // 位图 TTL vs ready 标记 TTL：ready 必须更短，保证 ready 存在时 chunk 一定没过期
        cleanupPost(POST_TTL);
        ensurePost(POST_TTL);
        long uid = TEST_UID_BASE + 6_000_000L;
        CounterActionResponse r = counterService.toggle(CounterType.LIKE, POST_TTL, uid, true);
        assertTrue(r.changed());
        String bmKey = CounterKeys.bitmap("like", "knowpost", String.valueOf(POST_TTL), BitmapShard.chunkOf(uid));
        String readyKey = CounterKeys.bitmapReady("knowpost", String.valueOf(POST_TTL), "like");
        Long bmTtlMs = redis.getExpire(bmKey, TimeUnit.MILLISECONDS);
        Long readyTtlMs = redis.getExpire(readyKey, TimeUnit.MILLISECONDS);
        benchLog("C3 位图 chunk PTTL=" + (bmTtlMs == null ? -1 : bmTtlMs / 1000) + "s, ready PTTL="
                + (readyTtlMs == null ? -1 : readyTtlMs / 1000) + "s, 差值="
                + ((bmTtlMs != null && readyTtlMs != null) ? (bmTtlMs - readyTtlMs) / 1000 : -1) + "s");
        assertTrue(bmTtlMs != null && readyTtlMs != null);
        assertTrue(readyTtlMs < bmTtlMs, "ready 标记 TTL 必须短于位图 chunk");
        assertTrue(bmTtlMs - readyTtlMs >= 55_000L, "ready 应至少比位图短约 60s");

        List<String> csv = new ArrayList<>();
        csv.add("jitter-ttl," + n + "," + (jitterMin / 1000) + "," + (jitterMax / 1000) + ","
                + ((jitterMax - jitterMin) / 1000) + "," + jitterDistinctSec.size());
        csv.add("fixed-ttl," + n + ",7200,7200,0,1");
        BenchUtil.writeCsv("scenario-c-ttl.csv",
                "scheme,n,min_ttl_s,max_ttl_s,range_s,distinct_ttl_values", csv);
    }

    private double measureLoopWarm(List<Long> ids, int iters) {
        long t0 = System.nanoTime();
        for (int it = 0; it < iters; it++) {
            for (Long id : ids) counterService.getCount(id, CounterType.LIKE);
        }
        return (System.nanoTime() - t0) / 1e6 / iters;
    }

    private double measureMgetWarm(List<Long> ids, int iters) {
        long t0 = System.nanoTime();
        for (int it = 0; it < iters; it++) {
            counterService.getCounts(ids, CounterType.LIKE);
        }
        return (System.nanoTime() - t0) / 1e6 / iters;
    }
}
