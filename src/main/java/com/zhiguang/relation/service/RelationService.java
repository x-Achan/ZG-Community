package com.zhiguang.relation.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiguang.knowpost.id.SnowflakeIdGenerator;
import com.zhiguang.relation.cache.RelationListCacheService;
import com.zhiguang.relation.event.OutboxTopics;
import com.zhiguang.relation.event.RelationEvent;
import com.zhiguang.relation.api.dto.RelationCountsResponse;
import com.zhiguang.relation.api.dto.RelationStatusResponse;
import com.zhiguang.relation.api.dto.RelationUserResponse;
import com.zhiguang.counter.model.UserCounterType;
import com.zhiguang.counter.service.UserCounterService;
import com.zhiguang.relation.mapper.RelationMapper;
import com.zhiguang.relation.mapper.OutboxMapper;
import com.zhiguang.relation.ratelimit.TokenBucketRateLimiter;
import com.zhiguang.user.domain.User;
import com.zhiguang.user.mapper.UserMapper;
import com.zhiguang.user.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 关系服务实现（Route C：单表 following + Outbox）。
 * 写路径三步：限流 → 写 following（幂等）→ 同一事务写 outbox。
 * 计数和缓存不在这里做，由消费端异步更新（Batch 4）
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RelationService{

    private final RelationMapper relationMapper;
    private final OutboxMapper outboxMapper;
    private final SnowflakeIdGenerator idGenerator;
    private final TokenBucketRateLimiter rateLimiter;
    private final ObjectMapper objectMapper;
    private final UserService userService;
    private final UserMapper userMapper;
    private final UserCounterService userCounterService;
    private final RelationListCacheService relationListCacheService;

    @Transactional
    public boolean follow(long fromUserId, long toUserId) {
        if (fromUserId == toUserId) throw new IllegalArgumentException("不能关注自己");
        userService.findById(toUserId).orElseThrow(() -> new IllegalArgumentException("被关注用户不存在"));
        // 令牌桶限流
        if (!rateLimiter.tryAcquire(fromUserId)) throw new IllegalStateException("操作过于频繁，请稍后再试");
        // 关系表落库(幂等)
        long relId = idGenerator.nextId();
        boolean inserted = relationMapper.insertFollowingIfAbsent(relId, fromUserId, toUserId) > 0;
        boolean changed = inserted || relationMapper.reviveFollowing(fromUserId, toUserId) > 0;
        if (!changed) return false;
        // outbox表落库（同事务）
        RelationEvent event = RelationEvent.followCreated(fromUserId, toUserId, inserted ? relId : null);
        outboxMapper.insert(OutboxTopics.AGG_FOLLOWING, relId, event.type(), toJson(event));
        log.info("[关注] from={} to={} relId={} eventId={}", fromUserId, toUserId, relId, event.eventId());
        return true;
    }

    @Transactional
    public boolean unfollow(long fromUserId, long toUserId) {
        if (!rateLimiter.tryAcquire(fromUserId)) {throw new IllegalStateException("操作过于频繁，请稍后再试");}
        // 关系表落库（幂等）
        boolean changed = relationMapper.cancelFollowing(fromUserId, toUserId) > 0;
        if (!changed) return false;
        // outbox表落库（同事务）
        RelationEvent event = RelationEvent.followCanceled(fromUserId, toUserId);
        outboxMapper.insert(OutboxTopics.AGG_FOLLOWING, null, event.type(), toJson(event));
        log.info("[取关] from={} to={} eventId={}", fromUserId, toUserId, event.eventId());
        return true;
    }

    public boolean isFollowing(long fromUserId, long toUserId) {
        return relationMapper.existsFollowing(fromUserId, toUserId) > 0;
    }

    @Transactional(readOnly = true)
    public RelationStatusResponse getStatus(long currentUserId, long targetUserId) {
        boolean following = isFollowing(currentUserId, targetUserId);
        boolean followedBy = isFollowing(targetUserId, currentUserId);
        return new RelationStatusResponse(following, followedBy, following && followedBy);
    }

    @Transactional(readOnly = true)
    public List<RelationUserResponse> listFollowings(long userId, int limit, int offset) {
        List<Long> userIds = relationListCacheService.readFollowingIds(userId, limit, offset);
        return toUsers(userIds);
    }

    @Transactional(readOnly = true)
    public List<RelationUserResponse> listFollowers(long userId, int limit, int offset) {
        List<Long> userIds = relationListCacheService.readFollowerIds(userId, limit, offset);
        return toUsers(userIds);
    }

    public RelationCountsResponse getCounts(long userId) {
        long followings = userCounterService.getCount(
                userId,
                UserCounterType.FOLLOWINGS,
                () -> relationMapper.countFollowingActive(userId));
        long followers = userCounterService.getCount(
                userId,
                UserCounterType.FOLLOWERS,
                () -> relationMapper.countFollowerActive(userId));
        return new RelationCountsResponse(followings, followers);
    }


    private RelationUserResponse toRelationUser(User user) {
        return new RelationUserResponse(
                user.getId(), user.getNickname(), user.getAvatar(), user.getBio(),
                user.getZgId(), user.getGender(), user.getBirthday(), user.getSchool(), user.getTagsJson());
    }

    /** 序列化事件体。失败属于编码错误，必须抛出以触发事务回滚。 */
    private String toJson(RelationEvent event) {
        try {
            return objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("关系事件序列化失败: " + event.eventId(), e);
        }
    }

    private List<RelationUserResponse> toUsers(List<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) return List.of();
        Map<Long, User> usersById = new HashMap<>();
        for (User user : userMapper.listByIds(userIds)) {
            usersById.put(user.getId(), user);
        }
        /*
         * 必须按照 Redis ZSet 中的顺序组装。
         */
        return userIds.stream()
                .map(usersById::get)
                .filter(java.util.Objects::nonNull)
                .map(this::toRelationUser)
                .toList();
    }
}
