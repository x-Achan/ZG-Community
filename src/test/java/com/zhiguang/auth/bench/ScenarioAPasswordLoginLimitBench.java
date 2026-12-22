package com.zhiguang.auth.bench;

import com.zhiguang.auth.api.dto.LoginRequest;
import com.zhiguang.auth.verification.IdentifierType;
import com.zhiguang.counter.bench.BenchUtil;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 场景 A：密码登录限流（LoginAttemptStore，Lua 先占坑再 BCrypt）。
 *
 * <p>业务问题：没有限流时，撞库可以对同一账号无限次尝试，每次都要跑一遍 BCrypt（cost=12，约 250ms CPU），
 * 既是暴力破解入口，也能把 CPU 打满。</p>
 */
class ScenarioAPasswordLoginLimitBench extends AuthBenchSupport {

    private static final String EMAIL = "bench-auth-login@test.local";
    private static final String RIGHT_PWD = "Bench1234";
    private static final String WRONG_PWD = "Wrong1234";
    private static final String MSG_WRONG = "账号或密码错误";
    private static final String MSG_LIMIT = "登录失败次数过多，请稍后重试或使用验证码登录";

    @MockitoSpyBean
    private PasswordEncoder passwordEncoder;

    private long userId;
    private String passwordHash;

    @BeforeEach
    void setUp() {
        cleanupBenchUser(EMAIL);
        passwordHash = new BCryptPasswordEncoder(12).encode(RIGHT_PWD);
        userId = insertBenchUser(EMAIL, passwordHash);
        redis.delete(loginKey());
        Mockito.clearInvocations(passwordEncoder);
    }

    @AfterEach
    void tearDown() {
        cleanupBenchUser(EMAIL);
    }

    /** A1：串行 20 次错密 —— 改前（无限制）vs 改后（Lua 占坑），再验证登录成功清零 */
    @Test
    void a1_serial20Wrong_beforeVsAfter() {
        // ===== 改前复刻：没有限流，每次都直接 BCrypt =====
        List<Outcome> old = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            old.add(capture(() -> {
                if (!passwordEncoder.matches(WRONG_PWD, passwordHash)) {
                    throw new RuntimeException(MSG_WRONG);
                }
            }));
        }
        long oldMatches = matchesCalls();
        double oldAvgMs = avgMs(old);

        // ===== 改后：真实 login 链路 =====
        redis.delete(loginKey());
        Mockito.clearInvocations(passwordEncoder);
        List<Outcome> now = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            now.add(capture(() -> authService.login(new LoginRequest(IdentifierType.EMAIL, EMAIL, null, WRONG_PWD))));
        }
        long nowMatches = matchesCalls();
        double nowFirst5AvgMs = avgMs(now.subList(0, 5));
        double nowRestAvgMs = avgMs(now.subList(5, 20));
        String countAfter20 = redis.opsForValue().get(loginKey());
        Long ttlMs = redis.getExpire(loginKey(), TimeUnit.MILLISECONDS);

        benchLog("A1 改前(无限制) 20次错密: matches=" + oldMatches + " 全部=" + MSG_WRONG
                + " avg=" + String.format("%.1fms", oldAvgMs));
        benchLog("A1 改后(Lua限流) 20次错密: matches=" + nowMatches
                + " 前5次=" + MSG_WRONG + " avg=" + String.format("%.1fms", nowFirst5AvgMs)
                + " | 后15次=" + MSG_LIMIT + " avg=" + String.format("%.1fms", nowRestAvgMs)
                + " | 计数=" + countAfter20 + " PTTL=" + ttlMs + "ms");

        assertEquals(20, old.size());
        assertTrue(old.stream().allMatch(o -> MSG_WRONG.equals(o.message())), "改前每次错密都应是密码错误");
        assertEquals(20L, oldMatches, "改前 20 次错密应执行 20 次 BCrypt");
        assertTrue(oldAvgMs > 50, "改前单次耗时应在 BCrypt 量级，实测 " + oldAvgMs + "ms");

        assertEquals(5L, nowMatches, "改后 20 次错密只应执行 5 次 BCrypt");
        for (int i = 0; i < 5; i++) {
            assertEquals(MSG_WRONG, now.get(i).message(), "前 5 次应返回密码错误");
        }
        for (int i = 5; i < 20; i++) {
            assertEquals(MSG_LIMIT, now.get(i).message(), "第 6 次起应返回次数过多");
        }
        assertEquals("5", countAfter20, "被拒不应再增加计数");
        assertTrue(ttlMs != null && ttlMs > 0 && ttlMs <= 15 * 60 * 1000L, "计数 key 应有 15 分钟窗口 TTL，实测 " + ttlMs);
        assertTrue(nowFirst5AvgMs > 50, "前 5 次仍应执行 BCrypt，实测 " + nowFirst5AvgMs + "ms");
        assertTrue(nowRestAvgMs < 50, "第 6 次起不执行 BCrypt，应显著更快，实测 " + nowRestAvgMs + "ms");

        // ===== 改后追加：登录成功清零 =====
        redis.delete(loginKey());
        for (int i = 0; i < 4; i++) {
            Outcome o = capture(() -> authService.login(new LoginRequest(IdentifierType.EMAIL, EMAIL, null, WRONG_PWD)));
            assertEquals(MSG_WRONG, o.message(), "清零前 4 次错密应返回密码错误");
        }
        Outcome success = capture(() -> authService.login(new LoginRequest(IdentifierType.EMAIL, EMAIL, null, RIGHT_PWD)));
        assertTrue(success.ok(), "第 5 次用正确密码应登录成功");
        boolean keyAfterClear = Boolean.TRUE.equals(redis.hasKey(loginKey()));
        assertFalse(keyAfterClear, "登录成功后计数 key 应被清零");

        for (int i = 1; i <= 5; i++) {
            Outcome o = capture(() -> authService.login(new LoginRequest(IdentifierType.EMAIL, EMAIL, null, WRONG_PWD)));
            assertEquals(MSG_WRONG, o.message(), "清零后第 " + i + " 次错密应返回密码错误");
        }
        Outcome sixth = capture(() -> authService.login(new LoginRequest(IdentifierType.EMAIL, EMAIL, null, WRONG_PWD)));
        assertEquals(MSG_LIMIT, sixth.message(), "清零后再错 5 次，第 6 次才应被限流");

        benchLog("A1 成功清零: 4次错密→正确密码登录成功→key存在=" + keyAfterClear
                + " →再错5次均=" + MSG_WRONG + "，第6次=" + MSG_LIMIT);
    }

    /** A2：50 并发错密 —— 改前（无限制）/ 反例（GET→INCR 非原子）/ 改后（Lua 占坑） */
    @Test
    void a2_concurrent50_beforeNaiveAfter() throws Exception {
        int n = 50;

        // ===== 改前：无限制 =====
        redis.delete(loginKey());
        Mockito.clearInvocations(passwordEncoder);
        List<Outcome> old = Collections.synchronizedList(new ArrayList<>());
        BenchUtil.runThreads(n, i -> old.add(capture(() -> {
            if (!passwordEncoder.matches(WRONG_PWD, passwordHash)) {
                throw new RuntimeException(MSG_WRONG);
            }
        })));
        long oldAllowed = old.stream().filter(o -> MSG_WRONG.equals(o.message())).count();
        long oldMatches = matchesCalls();

        // ===== 反例：GET 判断 → 睡 200ms 放大竞态窗口 → INCR（仅测试内复刻，不代表真实耗时） =====
        String naiveKey = loginKey() + ":naive";
        redis.delete(naiveKey);
        AtomicInteger naiveAllowed = new AtomicInteger();
        BenchUtil.runThreads(n, i -> {
            if (naiveTryAcquire(naiveKey, 5)) {
                naiveAllowed.incrementAndGet();
            }
        });
        String naiveCount = redis.opsForValue().get(naiveKey);
        redis.delete(naiveKey);

        // ===== 改后：Lua 占坑 =====
        redis.delete(loginKey());
        Mockito.clearInvocations(passwordEncoder);
        List<Outcome> now = Collections.synchronizedList(new ArrayList<>());
        BenchUtil.runThreads(n, i -> now.add(capture(
                () -> authService.login(new LoginRequest(IdentifierType.EMAIL, EMAIL, null, WRONG_PWD)))));
        long nowWrong = now.stream().filter(o -> MSG_WRONG.equals(o.message())).count();
        long nowLimit = now.stream().filter(o -> MSG_LIMIT.equals(o.message())).count();
        long nowMatches = matchesCalls();
        String nowCount = redis.opsForValue().get(loginKey());
        Long nowTtl = redis.getExpire(loginKey(), TimeUnit.MILLISECONDS);

        benchLog("A2 改前(无限制) 50并发错密: 进入BCrypt=" + oldAllowed + "/" + n + " matches=" + oldMatches);
        benchLog("A2 反例(GET→INCR) 50并发: 放行=" + naiveAllowed.get() + "/" + n + " 计数=" + naiveCount);
        benchLog("A2 改后(Lua占坑) 50并发: 密码错误=" + nowWrong + " 次数过多=" + nowLimit
                + " matches=" + nowMatches + " 计数=" + nowCount + " PTTL=" + nowTtl + "ms");

        assertEquals(50L, oldAllowed, "改前 50 并发应全部进入 BCrypt");
        assertEquals(50L, oldMatches, "改前应执行 50 次 BCrypt");
        assertEquals(50, naiveAllowed.get(), "非原子限流下 50 并发应全部放行（竞态窗口被放大）");
        assertEquals("50", naiveCount, "非原子限流下计数应被加到 50");

        assertEquals(5L, nowMatches, "改后 50 并发最多只应执行 5 次 BCrypt");
        assertEquals(5L, nowWrong, "改后应有 5 个请求进入验密并得到密码错误");
        assertEquals(45L, nowLimit, "其余 45 个应被限流直接拒绝");
        assertEquals("5", nowCount, "计数应停在 5");
        assertTrue(nowTtl != null && nowTtl > 0, "计数 key 应有 TTL");
    }

    /** 反例专用：先 GET 判断、再 INCR，两步之间留 200ms 窗口 */
    private boolean naiveTryAcquire(String key, int max) {
        String v = redis.opsForValue().get(key);
        int c = v == null ? 0 : Integer.parseInt(v);
        if (c >= max) {
            return false;
        }
        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Long n = redis.opsForValue().increment(key);
        if (n != null && n == 1L) {
            redis.expire(key, Duration.ofMinutes(15));
        }
        return true;
    }

    private String loginKey() {
        return "auth:login:pwd:EMAIL:" + EMAIL;
    }

    private long matchesCalls() {
        return Mockito.mockingDetails(passwordEncoder).getInvocations().stream()
                .filter(inv -> inv.getMethod().getName().equals("matches"))
                .count();
    }

    private static double avgMs(List<Outcome> list) {
        return list.stream().mapToDouble(Outcome::ms).average().orElse(0);
    }
}
