package com.zhiguang.counter.bench;

import com.zhiguang.counter.api.dto.CounterActionResponse;
import com.zhiguang.counter.event.CounterEventProducer;
import com.zhiguang.counter.model.CounterType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;

/**
 * 已知缺陷复现（默认 {@link Disabled}，不参与正式压测结论）：
 * 计数键缺失（冷缓存/过期瞬间）时，{@code toggle} 先发布事件、再查 like_record 真值并
 * {@code INIT_AND_INCR(truth, +1)}；如果消费端在 publish 返回后、查真值前已把这条明细落库，
 * 真值里已经含了本次点赞，再加 1 就会多计。{@code getCount} 冷路径同理。
 *
 * <p>该 +1 正向漂移落在对账 tolerance 内，不会被自动修正，只能等 TTL 过期重建。
 * 修复方向（需改生产代码）：计数键缺失时先定值、再发事件，且避免把在途事件计入真值；
 * 或重新设计冷路径重建与消费端落库的同步关系。</p>
 *
 * <p>本用例用 spy 在 {@code publish} 返回前插入明细，稳定复现该竞态；
 * 修复后去掉 {@link Disabled} 并保持断言 {@code count == 1} 即可作为回归用例。</p>
 */
class KnownIssueColdCacheRaceBench extends CounterScenarioSupport {

    private static final long POST = TEST_POST_BASE + 8;

    @MockitoSpyBean
    private CounterEventProducer producerSpy;

    @AfterEach
    void tearDown() {
        reset(producerSpy);
        cleanupPost(POST);
    }

    @Disabled("已知缺陷复现：冷缓存+在途事件会 +1 多计；修复后移除 @Disabled 并断言 count==1")
    @Test
    void coldCache_inFlightEvent_canDoubleCount() throws Exception {
        cleanupPost(POST);
        ensurePost(POST);
        long uid = TEST_UID_BASE + 9_500_000L;

        // 模拟消费端在 producer.publish 返回之前已把明细写入 like_record
        doAnswer(inv -> {
            jdbc.update("INSERT IGNORE INTO like_record (user_id, post_id, type) VALUES (?,?, 'like')", uid, POST);
            return inv.callRealMethod();
        }).when(producerSpy).publish(any());

        CounterActionResponse r = counterService.toggle(CounterType.LIKE, POST, uid, true);
        long redisCount = counterService.getCount(POST, CounterType.LIKE);
        long dbRows = dbCount(POST, "like");
        benchLog("E1 冷缓存+在途事件: changed=" + r.changed() + " toggle返回count=" + r.count()
                + " redisCount=" + redisCount + " dbRows=" + dbRows
                + " （当前实现=2，正确应为 1）");
        assertEquals(1, r.count(), "冷缓存重建不应把在途事件重复计入");
        assertEquals(1, dbRows);
    }
}
