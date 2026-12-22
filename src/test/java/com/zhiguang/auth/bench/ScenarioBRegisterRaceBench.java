package com.zhiguang.auth.bench;

import com.zhiguang.auth.api.dto.RegisterRequest;
import com.zhiguang.auth.verification.IdentifierType;
import com.zhiguang.auth.verification.VerificationCheckResult;
import com.zhiguang.auth.verification.VerificationCodeStatus;
import com.zhiguang.auth.verification.VerificationScene;
import com.zhiguang.auth.verification.VerificationService;
import com.zhiguang.counter.bench.BenchUtil;
import com.zhiguang.user.domain.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;

/**
 * 场景 B：注册并发兜底（唯一键 + 捕获 DuplicateKeyException）。
 *
 * <p>业务问题：register 先 identifierExists 预检查、再 createUser，两步之间不是原子的；
 * 并发注册同一账号时多个请求都能通过预检查，最后靠 DB 唯一键兜底。</p>
 */
class ScenarioBRegisterRaceBench extends AuthBenchSupport {

    private static final String EMAIL = "bench-auth-reg@test.local";
    private static final String CODE = "123456";
    private static final String PWD = "Bench1234";

    /**
     * verify 目前是 HGETALL→判断→DEL 非原子（已知未修问题），并发下只有一个线程能过验证码校验，
     * 其余会得到"验证码过期"，根本走不到写库。这里让 verify 恒成功，把变量隔离到唯一键冲突上。
     */
    @MockitoSpyBean
    private VerificationService verifySpy;

    @BeforeEach
    void setUp() {
        cleanupBenchUser(EMAIL);
        doReturn(new VerificationCheckResult(VerificationCodeStatus.SUCCESS, 0, 5))
                .when(verifySpy).verify(any(VerificationScene.class), anyString(), anyString());
    }

    @AfterEach
    void tearDown() {
        cleanupBenchUser(EMAIL);
    }

    /** B1：50 并发注册同一账号 —— 改前（裸抛 DuplicateKeyException）vs 改后（兜底为"用户已经注册过了"） */
    @Test
    void b1_concurrentRegister50_beforeVsAfter() throws Exception {
        int n = 50;

        // ===== 改前复刻：预检查通过 → createUser 无 try/catch =====
        // barrier 卡在预检查之后、insert 之前，稳定复现"50 个线程都通过预检查"的最坏时序
        CountDownLatch prechecked = new CountDownLatch(n);
        AtomicInteger precheckHit = new AtomicInteger();
        List<Outcome> old = Collections.synchronizedList(new ArrayList<>());
        BenchUtil.RunSummary oldRs = BenchUtil.runThreads(n, i -> {
            boolean exists = userService.existsByEmail(EMAIL);
            prechecked.countDown();
            if (!prechecked.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("预检查 barrier 超时");
            }
            if (exists) {
                precheckHit.incrementAndGet();
                return;
            }
            old.add(capture(() -> userService.createUser(newBenchUser())));
        });

        long oldOk = old.stream().filter(Outcome::ok).count();
        long oldDup = old.stream().filter(o -> "DuplicateKeyException".equals(o.exClass())).count();
        long oldOther = old.size() - oldOk - oldDup;

        benchLog("B1 改前(无兜底) 50并发注册: 成功=" + oldOk + " DuplicateKeyException=" + oldDup
                + " 预检查命中=" + precheckHit.get() + " 其他异常=" + oldOther
                + " wall=" + oldRs.wallMs() + "ms");

        assertEquals(0, oldRs.errors().size(), "并发异常: " + oldRs.errors());
        assertEquals(0, precheckHit.get(), "改前复刻应让 50 个线程都通过预检查");
        assertEquals(1L, oldOk, "并发注册只应有 1 个成功");
        assertEquals(49L, oldDup, "其余 49 个应裸抛 DuplicateKeyException");
        assertEquals(0L, oldOther, "不应出现其他异常");

        // ===== 改后：真实 register 链路 =====
        cleanupBenchUser(EMAIL);
        List<Outcome> now = Collections.synchronizedList(new ArrayList<>());
        BenchUtil.RunSummary nowRs = BenchUtil.runThreads(n, i -> now.add(capture(
                () -> authService.register(new RegisterRequest(IdentifierType.EMAIL, EMAIL, CODE, PWD, true)))));

        long nowOk = now.stream().filter(Outcome::ok).count();
        long nowDupMsg = now.stream().filter(o -> "用户已经注册过了".equals(o.message())).count();
        long nowDupLeaked = now.stream().filter(o -> "DuplicateKeyException".equals(o.exClass())).count();
        long nowOther = now.size() - nowOk - nowDupMsg;

        Long dbRows = jdbc.queryForObject("SELECT COUNT(*) FROM users WHERE email = ?", Long.class, EMAIL);
        Long userId = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, EMAIL);
        Set<String> rtKeys = redis.keys("auth:rt:" + userId + ":*");
        int rtCount = rtKeys == null ? 0 : rtKeys.size();

        benchLog("B1 改后(唯一键兜底) 50并发注册: 成功=" + nowOk + " 已注册提示=" + nowDupMsg
                + " DuplicateKeyException泄漏=" + nowDupLeaked + " 其他=" + nowOther
                + " | users行数=" + dbRows + " refreshToken数=" + rtCount
                + " wall=" + nowRs.wallMs() + "ms");

        assertEquals(0, nowRs.errors().size(), "并发异常: " + nowRs.errors());
        assertEquals(1L, nowOk, "并发注册只应有 1 个成功");
        assertEquals(49L, nowDupMsg, "其余 49 个应得到'用户已经注册过了'");
        assertEquals(0L, nowDupLeaked, "改后不应再泄漏 DuplicateKeyException");
        assertEquals(0L, nowOther, "不应出现其他异常");
        assertEquals(1L, dbRows, "users 表应只有 1 行");
        assertEquals(1, rtCount, "只应写入 1 个 refresh token");
        assertTrue(userId != null && userId > 0, "应能查到成功注册的用户 id");
    }

    private User newBenchUser() {
        return User.builder()
                .email(EMAIL)
                .nickname("bench-" + UUID.randomUUID().toString().substring(0, 8))
                .avatar("https://static.zhiguang.cn/default-avatar.png")
                .tagsJson("[]")
                .build();
    }
}
