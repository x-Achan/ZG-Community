package com.zhiguang.counter.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
public class CounterKafkaConfig {

    /**
     * 显式建 topic：分区键是 eid:uid，必须多分区才有意义。
     * Spring Boot 自动装配的 KafkaAdmin 会在启动时创建（已存在则跳过）。
     */
    @Bean
    public NewTopic counterEventsTopic(@Value("${counter.kafka.topic:counter-events}") String topic) {
        return TopicBuilder.name(topic).partitions(6).replicas(1).build();
    }
}
