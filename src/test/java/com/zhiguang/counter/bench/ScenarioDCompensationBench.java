package com.zhiguang.counter.bench;

import com.zhiguang.counter.api.dto.CounterActionResponse;
import com.zhiguang.counter.event.CounterEventProducer;
import com.zhiguang.counter.model.CounterType;
import com.zhiguang.counter.schema.BitmapShard;
import com.zhiguang.counter.schema.CounterKeys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;

/**
 * 场景 D 补充：Kafka 发送失败补偿。
 *
 * <p>业务问题：事件发不出去时，不能留下"位图说我已赞、计数没加"的脏状态。
 * 用 spy 拦截 CounterEventProducer.publish 抛异常，验证位图回滚 + 计数键不创建 + 抛业务异常。</p>
 */
class ScenarioDCompensationBench extends CounterScenarioSupport {

    private static final long POST_COMP = TEST_POST_BASE + 7;

    @MockitoSpyBean
    private CounterEventProducer producerSpy;

    @AfterEach
    void tearDown() {
        reset(producerSpy);
        cleanupPost(POST_COMP);
    }

    @Test
    void sendFailure_rollsBackBitmap_andRetryWorks() throws Exception {
        cleanupPost(POST_COMP);
        ensurePost(POST_COMP);
        long uid = TEST_UID_BASE + 9_000_000L;

        doThrow(new RuntimeException("kafka unavailable")).when(producerSpy).publish(any());

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> counterService.toggle(CounterType.LIKE, POST_COMP, uid, true));
        String bmKey = CounterKeys.bitmap("like", "knowpost", String.valueOf(POST_COMP), BitmapShard.chunkOf(uid));
        Boolean bit = redis.opsForValue().getBit(bmKey, BitmapShard.bitOf(uid));
        String countKey = redis.opsForValue().get(CounterKeys.knowpost(POST_COMP, CounterType.LIKE));
        long dbRows = dbCount(POST_COMP, "like");
        benchLog("D4 发送失败: 异常=\"" + ex.getMessage() + "\" 位图bit=" + bit
                + " 计数键=" + countKey + " dbRows=" + dbRows);

        assertFalse(Boolean.TRUE.equals(bit), "发送失败后位图位必须回滚为 0");
        assertNull(countKey, "发送失败后不应创建计数键");
        assertEquals(0, dbRows, "发送失败后不应有明细");

        // 恢复 Kafka 后再点一次：正常生效
        reset(producerSpy);
        CounterActionResponse ok = counterService.toggle(CounterType.LIKE, POST_COMP, uid, true);
        awaitTrue("恢复后明细落库", 15000, () -> dbCount(POST_COMP, "like") == 1);
        benchLog("D4 恢复后重试: changed=" + ok.changed() + " count=" + ok.count()
                + " dbRows=" + dbCount(POST_COMP, "like"));
        assertTrue(ok.changed());
        assertEquals(1, ok.count());
        assertEquals(1, dbCount(POST_COMP, "like"));
    }
}
