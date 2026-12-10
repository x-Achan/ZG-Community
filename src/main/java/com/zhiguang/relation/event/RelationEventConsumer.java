package com.zhiguang.relation.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiguang.counter.model.UserCounterType;
import com.zhiguang.counter.service.UserCounterService;
import com.zhiguang.feed.service.FeedRelationProjector;
import com.zhiguang.relation.cache.RelationListCacheService;
import com.zhiguang.relation.mapper.RelationMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class RelationEventConsumer {

    private final OutboxMessageParser parser;
    private final ObjectMapper objectMapper;
    private final RelationMapper relationMapper;
    private final UserCounterService userCounterService;
    private final RelationListCacheService relationListCacheService;
    private final FeedRelationProjector feedRelationProjector;

    @KafkaListener(topics = "${relation.outbox.topic:canal-outbox}", groupId = "${relation.outbox.consumer-group:relation-projection}")
    public void onMessages(List<String> messages, Acknowledgment acknowledgment) {
        try {
            for (String message : messages) {
                List<String> payloads = parser.extractRelationPayloads(message);
                for (String payload : payloads) {
                    RelationEvent event = objectMapper.readValue(payload, RelationEvent.class);
                    process(event);
                }
            }
            acknowledgment.acknowledge();
        } catch (Exception exception) {
            log.error("关系事件消费失败，将由 Kafka 重试", exception);
            throw new IllegalStateException("关系事件消费失败", exception);
        }
    }

    public void process(RelationEvent event) {
        /*
         * 因为当前 ZSet 只缓存部分分页数据，
         * 关注关系变化后直接删除两个相关缓存。
         * 下一次读取时，再从 MySQL 按分页重建。
         */
        if (event.isCreated() || RelationEvent.TYPE_FOLLOW_CANCELED.equals(event.type())) {
            relationListCacheService.invalidateFollowCache(event.fromUserId(), event.toUserId());
        } else {
            log.warn("忽略未知关系事件 type={}, eventId={}", event.type(), event.eventId());
            return;
        }
        /*
         * 计数根据数据库真实值刷新。
         * 不使用简单 INCR/DECR，避免重复消息和乱序消息导致计数错误。
         */
        long followings = relationMapper.countFollowingActive(event.fromUserId());
        long followers = relationMapper.countFollowerActive(event.toUserId());
        // 将关注数量写入 key并等级索引
        userCounterService.writeThrough(event.fromUserId(), UserCounterType.FOLLOWINGS, followings);
        userCounterService.writeThrough(event.toUserId(), UserCounterType.FOLLOWERS, followers);
        //更新关注 Feed inbox / pull 作者集合
        feedRelationProjector.project(event);
        log.debug("[关系事件处理完成] eventId={}, type={}, from={}, to={}", event.eventId(), event.type(), event.fromUserId(), event.toUserId()
        );
    }
}