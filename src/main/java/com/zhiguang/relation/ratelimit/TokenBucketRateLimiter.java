package com.zhiguang.relation.ratelimit;

import com.zhiguang.relation.schema.RelationKeys;
import lombok.AllArgsConstructor;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 令牌桶限流（Lua 实现，原子）。
 * 桶结构：Hash，两个字段 last：上次补充时间  tokens 当前令牌数
 * 读请求时先按经过的时间补充令牌（不超过容量），再尝试扣 1 个
 */
@Component
@RequiredArgsConstructor
public class TokenBucketRateLimiter {
    /**
     * 时间必须取 Redis 的 TIME，所有实例共用一个时间基准
     * <p>KEYS[1]=桶键　ARGV[1]=容量　ARGV[2]=每秒补充速率<br>
     * 返回 1=取到令牌；0=桶空被拒</p>
     */
    private static final DefaultRedisScript<Long> ACQUIRE = new DefaultRedisScript<>("""
            local key = KEYS[1]                     -- 限流键（如: rate_limit:user:123）
            local capacity = tonumber(ARGV[1])      -- 桶容量（最大令牌数）
            local rate = tonumber(ARGV[2])          -- 令牌生成速率（个/秒）

            -- 获取 Redis 服务器当前时间（秒级时间戳）
            local now = redis.call('TIME')[1]
            
            -- 从 Hash 中读取上次更新时间 和 当前令牌数
            local last = redis.call('HGET', key, 'last')
            local tokens = redis.call('HGET', key, 'tokens')
            
            -- 首次访问：初始化
            if not last then
                last = now
                tokens = capacity   -- 初始时桶是满的
            end

            -- 计算距上次更新过了多少秒
            local elapsed = tonumber(now) - tonumber(last)
            -- 补充令牌：经过的时间 × 速率，但不超过容量
            tokens = math.min(capacity, tonumber(tokens) + elapsed * rate)

            -- 令牌不足 1 个 → 拒绝请求，返回 0
            if tokens < 1 then
                redis.call('HSET', key, 'last', now)
                redis.call('HSET', key, 'tokens', tokens)
                redis.call('EXPIRE', key, 60)
                return 0
            end

            -- 令牌足够 → 扣 1 个，放行，返回 1
            tokens = tokens - 1
            redis.call('HSET', key, 'last', now)
            redis.call('HSET', key, 'tokens', tokens)
            redis.call('EXPIRE', key, 60)
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private long capacity = 100;
    private long rate = 1;

    /**
     * 尝试为某个用户取一个令牌。
     * @return true = 允许本次操作；false = 被限流
     */
    public boolean tryAcquire(long userId) {
        Long r = redis.execute(
                ACQUIRE,
                List.of(RelationKeys.followRateLimit(userId)),
                String.valueOf(capacity),
                String.valueOf(rate));
        return r != null && r == 1L;
    }
}