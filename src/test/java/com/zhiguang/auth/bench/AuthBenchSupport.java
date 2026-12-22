package com.zhiguang.auth.bench;

import com.zhiguang.auth.config.AuthProperties;
import com.zhiguang.auth.service.AuthService;
import com.zhiguang.auth.verification.VerificationService;
import com.zhiguang.counter.bench.CounterScenarioSupport;
import com.zhiguang.user.service.UserService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Set;

/**
 * auth 对照压测公共支撑：合成账号、建/删测试用户、清 Redis key、异常捕获。
 * 不启动 Kafka 监听（auth bench 不需要 Kafka），并屏蔽定时任务避免噪声。
 */
@SpringBootTest(properties = {
        "spring.kafka.listener.auto-startup=false"
})
@Import(CounterScenarioSupport.NoSchedulingConfig.class)
public abstract class AuthBenchSupport {

    @Autowired
    protected AuthService authService;
    @Autowired
    protected VerificationService verificationService;
    @Autowired
    protected UserService userService;
    @Autowired
    protected StringRedisTemplate redis;
    @Autowired
    protected JdbcTemplate jdbc;
    @Autowired
    protected AuthProperties authProperties;

    /** 一次调用的结果：成功 / 异常类 / 异常消息 / 耗时毫秒 */
    protected record Outcome(boolean ok, String exClass, String message, double ms) {
    }

    /** 执行一次调用并把异常收成数据，不往外抛（用于统计放行数、报错分布） */
    protected Outcome capture(Runnable action) {
        long t0 = System.nanoTime();
        try {
            action.run();
            return new Outcome(true, null, null, (System.nanoTime() - t0) / 1e6);
        } catch (Throwable t) {
            return new Outcome(false, t.getClass().getSimpleName(), t.getMessage(), (System.nanoTime() - t0) / 1e6);
        }
    }

    /** 直接插一行合成用户（只填登录/注册需要的列），返回自增 id */
    protected long insertBenchUser(String email, String passwordHash) {
        jdbc.update("DELETE FROM users WHERE email = ?", email);
        jdbc.update("INSERT INTO users (email, password_hash, nickname, tags_json) VALUES (?, ?, ?, ?)",
                email, passwordHash, "bench-user", "[]");
        Long id = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
        return id == null ? 0 : id;
    }

    /** 删除合成用户及其 refresh token、登录限流 key */
    protected void cleanupBenchUser(String email) {
        Long id = null;
        try {
            id = jdbc.queryForObject("SELECT id FROM users WHERE email = ?", Long.class, email);
        } catch (Exception ignore) {
            // 用户不存在时无需清理 Redis
        }
        if (id != null) {
            deleteByPattern("auth:rt:" + id + ":*");
        }
        jdbc.update("DELETE FROM users WHERE email = ?", email);
        deleteByPattern("auth:login:pwd:EMAIL:" + email + "*");
        deleteByPattern("auth:code:REGISTER:" + email + "*");
        deleteByPattern("auth:code:last:REGISTER:" + email + "*");
        deleteByPattern("auth:code:count:REGISTER:" + email + "*");
    }

    protected void deleteByPattern(String pattern) {
        Set<String> keys = redis.keys(pattern);
        if (keys != null && !keys.isEmpty()) {
            redis.delete(keys);
        }
    }

    protected static void benchLog(String msg) {
        System.out.println("[BENCH] " + msg);
    }
}
