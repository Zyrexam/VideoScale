package com.example.VideoScale.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

@Configuration
public class KafkaTopicConfig {

    @Bean
    public NewTopic videoProcessingTopic(
            @Value("${spring.kafka.topic.video-processing}") String topic,
            @Value("${videoscale.topic.partitions:6}") int partitions) {
        return TopicBuilder.name(topic)
                .partitions(partitions)
                .replicas(1)
                .build();
    }

    @Bean
    public NewTopic videoProcessingDltTopic(
            @Value("${spring.kafka.topic.video-processing.dlt}") String dltTopic,
            @Value("${videoscale.topic.partitions:6}") int partitions) {
        // A failed job's parking location must exist, or the record is lost silently.
        return TopicBuilder.name(dltTopic)
                .partitions(partitions)
                .replicas(1)
                .build();
    }
}
