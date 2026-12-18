package com.zhiguang.counter.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiguang.counter.model.CounterEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 计数事件生产者
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CounterEventProducer {

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;

    @Value("${counter.kafka.topic:counter-events}")
    private String topic;

    /**
     * 发送并等待 broker 确认；超时按"已发送"处理（消息仍在 producer 重试队列里），确定失败才抛异常。
     */
    public void publish(CounterEvent event) {
        String payload;
        try {
            payload = objectMapper.writeValueAsString(event);
        } catch (Exception e) {
            throw new IllegalStateException("计数事件序列化失败: " + event.eventId(), e);
        }
        try {
            kafkaTemplate.send(topic, event.eid() + ":" + event.uid(), payload).get(5, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            // 超时异常：超时 ≠ 失败：消息可能仍在重试队列，最终会送达
            log.warn("[计数事件] 等待 broker 确认超时(5s)，按已发送处理 eventId={}", event.eventId());
        } catch (InterruptedException e) {
            // 中断异常
            Thread.currentThread().interrupt();
            throw new IllegalStateException("发送计数事件被中断: " + event.eventId(), e);
        } catch (Exception e) {
            // 其他异常
            throw new IllegalStateException("发送计数事件失败: " + event.eventId(), e);
        }
    }
}
