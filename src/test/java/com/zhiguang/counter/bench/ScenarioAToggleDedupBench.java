package com.zhiguang.counter.bench;

import com.zhiguang.counter.api.dto.CounterActionResponse;
import com.zhiguang.counter.model.CounterType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 场景 A：单用户连点/重试/多端并发 —— 判重与最终一致。
 *
 * <p>业务问题：同一个用户对同一篇帖子手抖连点、网络重试、多端同时点，
 * 旧方案"先查 like_record → 没有则插入 + 计数 +1"两步之间有空窗，并发下会重复计数。</p>
 */
class ScenarioAToggleDedupBench extends CounterScenarioSupport {

    private static final long POST = TEST_POST_BASE + 1;
    private static final long UID = TEST_UID_BASE + 1;

    @AfterEach
    void tearDown() {
        cleanupPost(POST);
        jdbc.execute("DROP TABLE IF EXISTS bench_post_counter");
    }

    /** A1：100 并发同一用户点赞同一帖 —— 新方案 Lua 原子判重，只放行 1 次 */
    @Test
    void a1_new_luaDedup_sameUserBurst() throws Exception {
        cleanupPost(POST);
        ensurePost(POST);

        int n = 100;
        List<Double> lat = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger changed = new AtomicInteger();

        BenchUtil.RunSummary rs = BenchUtil.runThreads(n, i -> {
            long t0 = System.nanoTime();
            try {
                CounterActionResponse r = counterService.toggle(CounterType.LIKE, POST, UID, true);
                if (r.changed()) changed.incrementAndGet();
            } finally {
                lat.add((System.nanoTime() - t0) / 1e6);
            }
        });

        awaitTrue("100 并发只落 1 行 like_record", 15000, () -> dbCount(POST, "like") == 1);
        long redisCount = counterService.getCount(POST, CounterType.LIKE);
        long dbRows = dbCount(POST, "like");

        BenchUtil.Stats st = BenchUtil.stats(lat, rs.wallMs());
        benchLog("A1 新方案(位图+Lua原子判重) 同用户100并发点赞: changed=" + changed.get()
                + " redisCount=" + redisCount + " dbRows=" + dbRows + " errors=" + rs.errors().size()
                + " | " + st.line());

        assertEquals(0, rs.errors().size(), "并发异常: " + rs.errors());
        assertEquals(1, changed.get(), "100 并发同用户点赞只能放行 1 次");
        assertEquals(1, redisCount, "Redis 计数应为 1");
        assertEquals(1, dbRows, "like_record 应只有 1 行");

        List<String> csv = new ArrayList<>();
        for (int i = 0; i < lat.size(); i++) csv.add("new-lua-dedup," + lat.get(i));
        BenchUtil.writeCsv("scenario-a-dedup-burst.csv", "case,latency_ms", csv);
    }

    /** A2：100 并发同一用户取消点赞 —— 同样只放行 1 次，计数回到 0 */
    @Test
    void a2_new_luaDedup_unlikeBurst() throws Exception {
        cleanupPost(POST);
        ensurePost(POST);
        counterService.toggle(CounterType.LIKE, POST, UID, true);
        awaitTrue("先建立已点赞状态", 15000, () -> dbCount(POST, "like") == 1);

        int n = 100;
        List<Double> lat = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger changed = new AtomicInteger();

        BenchUtil.RunSummary rs = BenchUtil.runThreads(n, i -> {
            long t0 = System.nanoTime();
            try {
                CounterActionResponse r = counterService.toggle(CounterType.LIKE, POST, UID, false);
                if (r.changed()) changed.incrementAndGet();
            } finally {
                lat.add((System.nanoTime() - t0) / 1e6);
            }
        });

        awaitTrue("100 并发取消只删 1 行", 15000, () -> dbCount(POST, "like") == 0);
        long redisCount = counterService.getCount(POST, CounterType.LIKE);

        BenchUtil.Stats st = BenchUtil.stats(lat, rs.wallMs());
        benchLog("A2 新方案 同用户100并发取消: changed=" + changed.get()
                + " redisCount=" + redisCount + " dbRows=" + dbCount(POST, "like")
                + " errors=" + rs.errors().size() + " | " + st.line());

        assertEquals(0, rs.errors().size(), "并发异常: " + rs.errors());
        assertEquals(1, changed.get(), "100 并发同用户取消只能放行 1 次");
        assertEquals(0, redisCount, "Redis 计数应回到 0");
        assertEquals(0, dbCount(POST, "like"), "like_record 应无记录");
    }

    /**
     * A3：旧方案基线模拟（查 like_record → 不存在则插入 + 主表计数 +1）
     * 用临时表 bench_post_counter 还原"主表 like_count 列"的旧写法（该列已按要求删除）。
     * 5 轮 × 100 并发，每轮换一个新用户。
     */
    @Test
    void a3_old_checkThenAct_baseline() throws Exception {
        cleanupPost(POST);
        ensurePost(POST);
        jdbc.execute("CREATE TABLE IF NOT EXISTS bench_post_counter (" +
                "post_id BIGINT PRIMARY KEY, like_count INT NOT NULL)");

        int rounds = 5;
        int n = 100;
        List<Double> drifts = new ArrayList<>();
        List<String> csv = new ArrayList<>();
        for (int round = 1; round <= rounds; round++) {
            long uid = UID + round * 100_000L;
            jdbc.update("DELETE FROM like_record WHERE post_id = ?", POST);
            jdbc.update("DELETE FROM bench_post_counter WHERE post_id = ?", POST);
            jdbc.update("INSERT INTO bench_post_counter (post_id, like_count) VALUES (?, 0)", POST);

            List<Double> lat = Collections.synchronizedList(new ArrayList<>());
            BenchUtil.RunSummary rs = BenchUtil.runThreads(n, i -> {
                long t0 = System.nanoTime();
                try {
                    Integer exists = jdbc.queryForObject(
                            "SELECT COUNT(*) FROM like_record WHERE user_id=? AND post_id=? AND type='like'",
                            Integer.class, uid, POST);
                    if (exists == null || exists == 0) {
                        jdbc.update("INSERT IGNORE INTO like_record (user_id, post_id, type) VALUES (?,?, 'like')",
                                uid, POST);
                        jdbc.update("UPDATE bench_post_counter SET like_count = like_count + 1 WHERE post_id = ?",
                                POST);
                    }
                } finally {
                    lat.add((System.nanoTime() - t0) / 1e6);
                }
            });

            long counter = jdbc.queryForObject(
                    "SELECT like_count FROM bench_post_counter WHERE post_id = ?", Long.class, POST);
            long drift = counter - 1;
            drifts.add((double) drift);
            BenchUtil.Stats st = BenchUtil.stats(lat, rs.wallMs());
            benchLog("A3 旧方案(查→插→加) 第" + round + "轮 同用户100并发: 计数=" + counter
                    + " 应=1 多计=" + drift + " | " + st.line());
            csv.add("old-check-then-act,round-" + round + "," + counter + "," + drift);
        }
        double medianDrift = BenchUtil.median(drifts);
        benchLog("A3 旧方案 5 轮中位多计数 = " + medianDrift);
        BenchUtil.writeCsv("scenario-a-old-baseline.csv", "scheme,round,counter,drift", csv);

        assertTrue(medianDrift > 0, "旧方案在 100 并发同用户连点下应出现重复计数（否则基线无效）");
    }

    /** A4：同一用户快速 like→unlike→like→unlike→like —— 最终状态 = 最后意图，明细不残留中间态 */
    @Test
    void a4_rapidToggle_finalStateWins() throws Exception {
        cleanupPost(POST);
        ensurePost(POST);
        long uid = UID + 999_000L;
        boolean[] seq = {true, false, true, false, true};
        for (boolean on : seq) {
            counterService.toggle(CounterType.LIKE, POST, uid, on);
        }
        awaitTrue("最终明细应存在 1 行", 15000, () -> dbCount(POST, "like") == 1);
        long redisCount = counterService.getCount(POST, CounterType.LIKE);
        benchLog("A4 快速切换 like→unlike→like→unlike→like: redisCount=" + redisCount
                + " dbRows=" + dbCount(POST, "like"));
        assertEquals(1, redisCount);
        assertEquals(1, dbCount(POST, "like"));
    }
}
