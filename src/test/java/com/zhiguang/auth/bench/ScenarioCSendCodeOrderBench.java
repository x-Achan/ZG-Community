package com.zhiguang.auth.bench;

import com.zhiguang.auth.verification.CodeSender;
import com.zhiguang.auth.verification.VerificationScene;
import com.zhiguang.counter.bench.BenchUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 场景 C：发码链路顺序（只读预检 → SETNX 闸门 → 扣额度）。
 *
 * <p>业务问题：旧顺序是 SETNX 占 60s 冷却 → INCR 日计数 → 判断超限。
 * 日限拒绝时冷却已被占、计数已 +1，真实原因被"发送太频繁"盖住，计数也和真实发送量对不上。</p>
 */
class ScenarioCSendCodeOrderBench extends AuthBenchSupport {

    private static final String EMAIL = "bench-auth-code@test.local";
    private static final int LIMIT = 10;
    private static final String MSG_LIMIT = "超过每日上限";
    private static final String MSG_TOO_FAST = "发送太频繁，请稍后重试";

    @MockitoSpyBean
    private CodeSender senderSpy;

    @BeforeEach
    void setUp() {
        clearCodeState();
    }

    @AfterEach
    void tearDown() {
        clearCodeState();
    }

    /** C1：第 11 次发码 —— 改前（SETNX→INCR→判断）vs 改后（只读预检→闸门→扣额度） */
    @Test
    void c1_eleventhSend_beforeVsAfter() {
        // ===== 改前复刻 =====
        setCount(LIMIT);
        Outcome old11 = capture(this::oldOrderSend);
        Long oldCount11 = Long.valueOf(redis.opsForValue().get(countKey()));
        Boolean oldLast11 = redis.hasKey(lastKey());
        Long oldLastPttl = redis.getExpire(lastKey(), TimeUnit.MILLISECONDS);
        Outcome oldRetry = capture(this::oldOrderSend);
        // 再点 4 次（每次删冷却 key 模拟 60s 过去；连同第 11 次共 5 次走到 INCR）
        for (int i = 0; i < 4; i++) {
            redis.delete(lastKey());
            capture(this::oldOrderSend);
        }
        Long oldCountAfter5 = Long.valueOf(redis.opsForValue().get(countKey()));

        benchLog("C1 改前(旧顺序) 第11次: 报错=" + old11.message() + " 冷却key存在=" + oldLast11
                + " PTTL=" + oldLastPttl + "ms 计数=" + oldCount11
                + " | 立刻再点=" + oldRetry.message()
                + " | 共5次被拒后计数=" + oldCountAfter5);

        assertEquals(MSG_LIMIT, old11.message(), "改前第 11 次也报超过每日上限");
        assertEquals(11L, oldCount11, "改前被拒不回滚，计数变 11");
        assertTrue(Boolean.TRUE.equals(oldLast11), "改前被拒后冷却 key 已被占住");
        assertTrue(oldLastPttl != null && oldLastPttl > 0 && oldLastPttl <= 60_000L, "冷却 TTL 应约 60s，实测 " + oldLastPttl);
        assertEquals(MSG_TOO_FAST, oldRetry.message(), "改前立刻再点被冷却盖住真实原因");
        assertEquals(15L, oldCountAfter5, "改前每次冷却过期后再点都会 +1，5 次后计数 15");

        // ===== 改后 =====
        clearCodeState();
        setCount(LIMIT);
        Outcome new11 = capture(this::sendCode);
        Long newCount11 = Long.valueOf(redis.opsForValue().get(countKey()));
        Boolean newLast11 = redis.hasKey(lastKey());
        Outcome newRetry = capture(this::sendCode);
        int retryLimit = 0;
        for (int i = 0; i < 5; i++) {
            Outcome o = capture(this::sendCode);
            if (MSG_LIMIT.equals(o.message())) {
                retryLimit++;
            }
        }
        Long newCountAfter = Long.valueOf(redis.opsForValue().get(countKey()));
        long senderCalls = senderCalls();
        Boolean codeExists = redis.hasKey(codeKey());

        benchLog("C1 改后(新顺序) 第11次: 报错=" + new11.message() + " 冷却key存在=" + newLast11
                + " 计数=" + newCount11 + " | 立刻再点=" + newRetry.message()
                + " | 再点5次报上限=" + retryLimit + "/5 计数=" + newCountAfter
                + " codeSender调用=" + senderCalls + " 验证码存在=" + codeExists);

        assertEquals(MSG_LIMIT, new11.message(), "改后第 11 次报超过每日上限");
        assertEquals(10L, newCount11, "改后被拒不扣额度，计数仍为 10");
        assertFalse(Boolean.TRUE.equals(newLast11), "改后被拒不应占冷却 key");
        assertEquals(MSG_LIMIT, newRetry.message(), "改后立刻再点仍是真实原因");
        assertEquals(5, retryLimit, "改后再点 5 次都应是超过每日上限");
        assertEquals(10L, newCountAfter, "改后计数始终为 10");
        assertEquals(0L, senderCalls, "改后被拒不应调用发送器");
        assertFalse(Boolean.TRUE.equals(codeExists), "改后被拒不应写入验证码");
    }

    /** C2：50 并发 —— 日限未满（count=9）不超发；日限已满（count=10）全部看到真实原因且无副作用 */
    @Test
    void c2_concurrent50_beforeVsAfter() throws Exception {
        int n = 50;

        // ===== 子场景 1：count=9，50 并发 =====
        clearCodeState();
        setCount(9);
        List<Outcome> old9 = concurrent(() -> oldOrderSend());
        long old9Ok = old9.stream().filter(Outcome::ok).count();
        long old9Fast = old9.stream().filter(o -> MSG_TOO_FAST.equals(o.message())).count();
        String old9Count = redis.opsForValue().get(countKey());
        Boolean old9Last = redis.hasKey(lastKey());

        clearCodeState();
        setCount(9);
        List<Outcome> new9 = concurrent(this::sendCode);
        long new9Ok = new9.stream().filter(Outcome::ok).count();
        long new9Fast = new9.stream().filter(o -> MSG_TOO_FAST.equals(o.message())).count();
        String new9Count = redis.opsForValue().get(countKey());
        Boolean new9Last = redis.hasKey(lastKey());
        Boolean new9Code = redis.hasKey(codeKey());
        Long new9CodePttl = redis.getExpire(codeKey(), TimeUnit.MILLISECONDS);
        long new9Sender = senderCalls();

        benchLog("C2-1 count=9 50并发 改前: 成功=" + old9Ok + " 太频繁=" + old9Fast
                + " 计数=" + old9Count + " 冷却key=" + old9Last);
        benchLog("C2-1 count=9 50并发 改后: 成功=" + new9Ok + " 太频繁=" + new9Fast
                + " 计数=" + new9Count + " 冷却key=" + new9Last
                + " 验证码key=" + new9Code + " TTL=" + new9CodePttl + "ms sender调用=" + new9Sender);

        assertEquals(1L, old9Ok, "改前 count=9 并发只放行 1 个");
        assertEquals(49L, old9Fast, "改前其余 49 个报发送太频繁");
        assertEquals("10", old9Count, "改前 count 到 10");
        assertTrue(Boolean.TRUE.equals(old9Last), "改前冷却 key 存在");

        assertEquals(1L, new9Ok, "改后 count=9 并发只放行 1 个");
        assertEquals(49L, new9Fast, "改后其余 49 个报发送太频繁");
        assertEquals("10", new9Count, "改后 count 到 10");
        assertTrue(Boolean.TRUE.equals(new9Last), "改后冷却 key 存在");
        assertTrue(Boolean.TRUE.equals(new9Code), "改后应写入验证码 Hash");
        assertTrue(new9CodePttl != null && new9CodePttl > 200_000L && new9CodePttl <= 300_000L,
                "验证码 TTL 应约 300s，实测 " + new9CodePttl);
        assertEquals(1L, new9Sender, "改后只应发送 1 次");

        // ===== 子场景 2：count=10，50 并发 =====
        clearCodeState();
        setCount(LIMIT);
        List<Outcome> old10 = concurrent(() -> oldOrderSend());
        long old10Limit = old10.stream().filter(o -> MSG_LIMIT.equals(o.message())).count();
        long old10Fast = old10.stream().filter(o -> MSG_TOO_FAST.equals(o.message())).count();
        String old10Count = redis.opsForValue().get(countKey());
        Boolean old10Last = redis.hasKey(lastKey());

        clearCodeState();
        setCount(LIMIT);
        List<Outcome> new10 = concurrent(this::sendCode);
        long new10Limit = new10.stream().filter(o -> MSG_LIMIT.equals(o.message())).count();
        long new10Fast = new10.stream().filter(o -> MSG_TOO_FAST.equals(o.message())).count();
        String new10Count = redis.opsForValue().get(countKey());
        Boolean new10Last = redis.hasKey(lastKey());
        Boolean new10Code = redis.hasKey(codeKey());
        long new10Sender = senderCalls();

        benchLog("C2-2 count=10 50并发 改前: 报上限=" + old10Limit + " 太频繁=" + old10Fast
                + " 计数=" + old10Count + " 冷却key=" + old10Last);
        benchLog("C2-2 count=10 50并发 改后: 报上限=" + new10Limit + " 太频繁=" + new10Fast
                + " 计数=" + new10Count + " 冷却key=" + new10Last
                + " 验证码key=" + new10Code + " sender调用=" + new10Sender);

        assertEquals(1L, old10Limit, "改前只有抢到冷却闸门的 1 个看到真实原因");
        assertEquals(49L, old10Fast, "改前其余 49 个被发送太频繁误导");
        assertEquals("11", old10Count, "改前被拒仍多扣 1 次额度");
        assertTrue(Boolean.TRUE.equals(old10Last), "改前被拒仍白占冷却 key");

        assertEquals(50L, new10Limit, "改后 50 个都应看到超过每日上限");
        assertEquals(0L, new10Fast, "改后不应有发送太频繁");
        assertEquals("10", new10Count, "改后计数仍为 10");
        assertFalse(Boolean.TRUE.equals(new10Last), "改后不应占冷却 key");
        assertFalse(Boolean.TRUE.equals(new10Code), "改后不应写入验证码");
        assertEquals(0L, new10Sender, "改后不应调用发送器");
    }

    private List<Outcome> concurrent(Runnable action) throws Exception {
        List<Outcome> list = Collections.synchronizedList(new ArrayList<>());
        BenchUtil.RunSummary rs = BenchUtil.runThreads(50, i -> list.add(capture(action)));
        assertEquals(0, rs.errors().size(), "并发异常: " + rs.errors());
        return list;
    }

    /** 改后真实链路 */
    private void sendCode() {
        verificationService.sendCode(VerificationScene.REGISTER, EMAIL);
    }

    /** 改前旧顺序的等价复刻：SETNX 占冷却 → INCR 日计数 → 判断超限 */
    private void oldOrderSend() {
        Boolean ok = redis.opsForValue().setIfAbsent(lastKey(), "1", Duration.ofSeconds(60));
        if (!Boolean.TRUE.equals(ok)) {
            throw new RuntimeException(MSG_TOO_FAST);
        }
        Long c = redis.opsForValue().increment(countKey());
        if (c != null && c == 1L) {
            redis.expire(countKey(), Duration.ofDays(1));
        }
        if (c != null && c > LIMIT) {
            throw new RuntimeException(MSG_LIMIT);
        }
    }

    private void clearCodeState() {
        redis.delete(List.of(codeKey(), lastKey(), countKey()));
        Mockito.clearInvocations(senderSpy);
    }

    private void setCount(int count) {
        redis.opsForValue().set(countKey(), String.valueOf(count), Duration.ofDays(1));
    }

    private String codeKey() {
        return "auth:code:REGISTER:" + EMAIL;
    }

    private String lastKey() {
        return "auth:code:last:REGISTER:" + EMAIL;
    }

    private String countKey() {
        return "auth:code:count:REGISTER:" + EMAIL + ":" + LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
    }

    private long senderCalls() {
        return Mockito.mockingDetails(senderSpy).getInvocations().stream()
                .filter(inv -> inv.getMethod().getName().equals("sendCode"))
                .count();
    }
}
