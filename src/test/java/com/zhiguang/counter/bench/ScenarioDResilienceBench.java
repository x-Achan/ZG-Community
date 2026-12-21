package com.zhiguang.counter.bench;

import com.zhiguang.counter.api.dto.CounterActionResponse;
import com.zhiguang.counter.model.CounterType;
import com.zhiguang.counter.schema.BitmapShard;
import com.zhiguang.counter.schema.CounterKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 场景 D：异常与自愈。
 *
 * <p>D1：Redis 位图丢失后的恢复（按需重建 / SQL 兜底 / 重复点赞不重复计数）。</p>
 * <p>D2：计数漂移后对账修复率与容忍窗口语义（+500 / +1000 不修，&gt;1000 或负向 1 轮修）。</p>
 * <p>D3：对账单轮 200 帖成本（耗时 / SQL 条数）。</p>
 */
class ScenarioDResilienceBench extends CounterScenarioSupport {

    private static final long POST_BM = TEST_POST_BASE + 6;
    private static final long RECON_BASE = TEST_POST_BASE + 300;
    private static final long COST_BASE = TEST_POST_BASE + 1000;
    private static final int RECON_CASES = 6;
    private static final int COST_POSTS = 200;

    @AfterEach
    void tearDown() {
        cleanupPost(POST_BM);
        for (int i = 0; i < RECON_CASES; i++) cleanupPost(RECON_BASE + i);
        for (int i = 0; i < COST_POSTS; i++) {
            long id = COST_BASE + i;
            redis.delete(CounterKeys.knowpost(id, CounterType.LIKE));
            redis.opsForZSet().remove(CounterKeys.INDEX, id + ":like");
        }
    }

    /** D1：位图丢失/重建/SQL 兜底 */
    @Test
    void d1_bitmapLossAndRecovery() throws Exception {
        cleanupPost(POST_BM);
        ensurePost(POST_BM);
        long uidBase = TEST_UID_BASE + 7_000_000L;
        int truth = 1000;
        insertLikeRows(POST_BM, "like", uidBase, truth);
        // 模拟"计数已缓存"状态
        redis.opsForValue().set(CounterKeys.knowpost(POST_BM, CounterType.LIKE), String.valueOf(truth));
        redis.opsForZSet().add(CounterKeys.INDEX, CounterKeys.indexEntry(POST_BM, CounterType.LIKE),
                System.currentTimeMillis());

        long uid0 = uidBase; // 已点赞用户
        String readyKey = CounterKeys.bitmapReady("knowpost", String.valueOf(POST_BM), "like");
        String bmKey = CounterKeys.bitmap("like", "knowpost", String.valueOf(POST_BM), BitmapShard.chunkOf(uid0));

        // Step1：位图未就绪，isLiked 触发从 like_record 全量重建
        long t0 = System.nanoTime();
        boolean liked = counterService.isLiked(CounterType.LIKE, POST_BM, uid0);
        long rebuildMs = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(liked, "重建后已点赞用户应返回 true");
        assertTrue(Boolean.TRUE.equals(redis.hasKey(readyKey)), "重建后应写入 ready 标记");
        Long bmTtl = redis.getExpire(bmKey, TimeUnit.MILLISECONDS);
        Long readyTtl = redis.getExpire(readyKey, TimeUnit.MILLISECONDS);
        benchLog("D1 Step1 位图重建(1000 行): 耗时=" + rebuildMs + "ms, readyTTL="
                + (readyTtl == null ? -1 : readyTtl / 1000) + "s < bitmapTTL="
                + (bmTtl == null ? -1 : bmTtl / 1000) + "s");
        assertTrue(bmTtl != null && readyTtl != null && readyTtl < bmTtl);

        // Step2：ready 存在时，批量判断是否已赞走位图，不查 DB
        long selBefore = mysqlStatus("COM_SELECT");
        Set<Long> action = counterService.getActionPostIds(List.of(POST_BM), CounterType.LIKE, uid0);
        long selReady = comSelectDelta(selBefore);
        assertTrue(action.contains(POST_BM));
        benchLog("D1 Step2 ready 路径 getActionPostIds: 命中=" + action.contains(POST_BM) + " SQL=" + selReady);
        assertEquals(0L, selReady, "ready 路径不应查 DB");

        // Step3：模拟 Redis 重启/淘汰，位图与 ready 全丢 → SQL 兜底
        deleteBitmap(POST_BM);
        long selBefore2 = mysqlStatus("COM_SELECT");
        Set<Long> fallback = counterService.getActionPostIds(List.of(POST_BM), CounterType.LIKE, uid0);
        long selFallback = comSelectDelta(selBefore2);
        assertTrue(fallback.contains(POST_BM), "位图丢失后应由 like_record 兜底返回正确结果");
        benchLog("D1 Step3 位图丢失后 SQL 兜底 getActionPostIds: 命中=" + fallback.contains(POST_BM)
                + " SQL=" + selFallback);
        assertEquals(1L, selFallback, "未就绪兜底应只查 1 条 SQL");

        // Step4：位图丢失后，已点赞用户再点一次赞 —— 重建后判重命中，不重复计数
        long countBefore = counterService.getCount(POST_BM, CounterType.LIKE);
        CounterActionResponse dup = counterService.toggle(CounterType.LIKE, POST_BM, uid0, true);
        Thread.sleep(300);
        benchLog("D1 Step4 位图丢失后重复点赞: changed=" + dup.changed() + " count=" + dup.count()
                + " redisCount=" + counterService.getCount(POST_BM, CounterType.LIKE)
                + " dbRows=" + dbCount(POST_BM, "like"));
        assertFalse(dup.changed(), "已点赞用户重复点赞应幂等命中");
        assertEquals(countBefore, dup.count(), "重复点赞不应改变计数");
        assertEquals(truth, dbCount(POST_BM, "like"), "重复点赞不应新增明细");

        // Step5：正常取消点赞 —— 计数 1000 → 999，明细 1000 → 999
        CounterActionResponse unlike = counterService.toggle(CounterType.LIKE, POST_BM, uid0, false);
        awaitTrue("取消点赞明细删除", 15000, () -> dbCount(POST_BM, "like") == truth - 1);
        benchLog("D1 Step5 正常取消点赞: changed=" + unlike.changed() + " count=" + unlike.count()
                + " dbRows=" + dbCount(POST_BM, "like"));
        assertTrue(unlike.changed());
        assertEquals(truth - 1, unlike.count());
        assertEquals(truth - 1, dbCount(POST_BM, "like"));

        List<String> csv = new ArrayList<>();
        csv.add("bitmap-rebuild-1000rows," + rebuildMs + ",-");
        csv.add("ready-path-selects,-," + selReady);
        csv.add("fallback-path-selects,-," + selFallback);
        BenchUtil.writeCsv("scenario-d-bitmap.csv", "case,rebuild_ms,db_select_count", csv);
    }

    /** D2：注入不同幅度漂移，跑一轮对账，量化修复率与容忍窗口 */
    @Test
    void d2_reconcileDriftRepair() {
        long[] drifts = {5000, -10, 500, 1000, 1001, 0};
        long truth = 10;
        List<String> csv = new ArrayList<>();
        // 隔离对账索引：只让本轮这 6 个样本被处理，避免受残留条目影响；结束还原
        Map<String, Double> indexSnapshot = snapshotAndClearIndex();
        try {
            for (int i = 0; i < RECON_CASES; i++) {
                long postId = RECON_BASE + i;
                cleanupPost(postId);
                ensurePost(postId);
                insertLikeRows(postId, "like", TEST_UID_BASE + 8_000_000L + i * 1000L, (int) truth);
                long before = truth + drifts[i];
                redis.opsForValue().set(CounterKeys.knowpost(postId, CounterType.LIKE), String.valueOf(before));
                redis.opsForZSet().add(CounterKeys.INDEX, CounterKeys.indexEntry(postId, CounterType.LIKE), 1.0);
            }

            long selBefore = mysqlStatus("COM_SELECT");
            long t0 = System.nanoTime();
            reconcileTask.doReconcile();
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            long sqlCount = comSelectDelta(selBefore);

            int repaired = 0;
            for (int i = 0; i < RECON_CASES; i++) {
                long postId = RECON_BASE + i;
                long before = truth + drifts[i];
                String afterStr = redis.opsForValue().get(CounterKeys.knowpost(postId, CounterType.LIKE));
                long after = afterStr == null ? -1 : Long.parseLong(afterStr);
                boolean fixed = after != before;
                if (fixed) repaired++;
                benchLog("D2 漂移=" + (drifts[i] >= 0 ? "+" : "") + drifts[i] + " (前=" + before + ") → 后=" + after
                        + (fixed ? " [已修正]" : " [保持]"));
                csv.add("drift-" + (drifts[i] >= 0 ? "+" : "") + drifts[i] + "," + truth + "," + before + "," + after + "," + fixed);
            }
            benchLog("D2 对账一轮: 6 个漂移帖修复 " + repaired + " 个, 耗时=" + elapsedMs + "ms, SELECT=" + sqlCount);
            BenchUtil.writeCsv("scenario-d-reconcile-drift.csv",
                    "case,truth,before,after,repaired", csv);

            // 语义断言：>1000 正向 / 负向 修；≤1000 正向 视为在途容忍不修；无漂移不动
            assertEquals(10L, readCounter(RECON_BASE), "+5000 应被修正回 10");
            assertEquals(10L, readCounter(RECON_BASE + 1), "-10 应被修正回 10");
            assertEquals(510L, readCounter(RECON_BASE + 2), "+500 在容忍窗口内不修");
            assertEquals(1010L, readCounter(RECON_BASE + 3), "+1000 在容忍窗口内不修");
            assertEquals(10L, readCounter(RECON_BASE + 4), "+1001 超出容忍应被修正回 10");
            assertEquals(10L, readCounter(RECON_BASE + 5), "无漂移保持不变");
            assertEquals(3, repaired, "应只有 3 个帖子被实际修正");
        } finally {
            restoreIndex(indexSnapshot);
        }
    }

    /** D3：对账单轮 200 帖的成本（耗时 / SQL 条数） */
    @Test
    void d3_reconcileRoundCost200Posts() {
        Map<String, Double> indexSnapshot = snapshotAndClearIndex();
        try {
            for (int i = 0; i < COST_POSTS; i++) {
                long id = COST_BASE + i;
                redis.opsForValue().set(CounterKeys.knowpost(id, CounterType.LIKE), "0");
                redis.opsForZSet().add(CounterKeys.INDEX, CounterKeys.indexEntry(id, CounterType.LIKE), 1.0);
            }
            long selBefore = mysqlStatus("COM_SELECT");
            long t0 = System.nanoTime();
            reconcileTask.doReconcile();
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000;
            long sqlCount = comSelectDelta(selBefore);
            benchLog("D3 对账单轮(200 帖, 全一致): 耗时=" + elapsedMs + "ms, SELECT=" + sqlCount);
            // 允许 1 条环境噪声（如连接初始化/其他客户端），核心是证明不是 200 条
            assertTrue(sqlCount <= 2, "200 帖同类指标应合并为 1 条 GROUP BY（+至多 1 条噪声），实际 " + sqlCount);
            BenchUtil.writeCsv("scenario-d-reconcile-cost.csv",
                    "posts,elapsed_ms,select_count", List.of("200," + elapsedMs + "," + sqlCount));
        } finally {
            restoreIndex(indexSnapshot);
        }
    }

    private long readCounter(long postId) {
        String v = redis.opsForValue().get(CounterKeys.knowpost(postId, CounterType.LIKE));
        return v == null ? -1 : Long.parseLong(v);
    }
}
