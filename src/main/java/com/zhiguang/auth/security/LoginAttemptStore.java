package com.zhiguang.auth.security;

import com.zhiguang.auth.config.AuthProperties;
import com.zhiguang.auth.verification.IdentifierType;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 密码登录尝试次数限制（按账号维度）。
 * key: auth:login:pwd:{PHONE|EMAIL}:{identifier}
 * 语义：固定窗口内最多放行 maxFailures 次密码尝试，登录成功清零。
 */
@Component
@RequiredArgsConstructor
public class LoginAttemptStore {

    /**
     * 原子“占坑”：读计数 → 未超限则 INCR +1 并返回 1；已超限返回 0。
     * KEYS[1]=计数 key  ARGV[1]=maxFailures  ARGV[2]=窗口毫秒
     * 必须“先占坑再验密”，不能 GET 判断后再 INCR，否则并发错密能突破上限。
     */
    private static final DefaultRedisScript<Long> TRY_ACQUIRE = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local max = tonumber(ARGV[1])
            local windowMs = tonumber(ARGV[2])
            local current = tonumber(redis.call('GET', key) or '0')
            if current >= max then
                return 0
            end
            local v = redis.call('INCR', key)
            if v == 1 or redis.call('PTTL', key) < 0 then
                redis.call('PEXPIRE', key, windowMs)
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final AuthProperties properties;

    /** 返回 true=放行本次尝试（已占用 1 次额度），false=已超限拒绝 */
    public boolean tryAcquire(IdentifierType type, String identifier) {
        AuthProperties.Password cfg = properties.getPassword();
        if (cfg.getMaxFailures() <= 0 || cfg.getFailureWindow() == null
                || cfg.getFailureWindow().isZero() || cfg.getFailureWindow().isNegative()) {
            return true; // 配置为 0/负数视为关闭限流
        }
        Long r = redis.execute(
                TRY_ACQUIRE,
                List.of(key(type, identifier)),
                String.valueOf(cfg.getMaxFailures()),
                String.valueOf(cfg.getFailureWindow().toMillis()));
        return r != null && r == 1L;
    }

    /** 登录成功后清零 */
    public void clear(IdentifierType type, String identifier) {
        redis.delete(key(type, identifier));
    }

    private static String key(IdentifierType type, String identifier) {
        return "auth:login:pwd:" + type.name() + ":" + identifier;
    }
}
