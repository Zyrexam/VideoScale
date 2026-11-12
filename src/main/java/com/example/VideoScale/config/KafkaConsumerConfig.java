package com.example.VideoScale.config;

import com.example.VideoScale.dto.VideoJobMessage;
import org.apache.kafka.common.TopicPartition;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.ExponentialBackOff;

@Configuration
@EnableKafka
public class KafkaConsumerConfig {

    private static final Logger logger = LoggerFactory.getLogger(KafkaConsumerConfig.class);

    /**
     * Bounded retries with a dead-letter topic.
     *
     * The previous listener caught the exception and returned normally, which meant this
     * machinery never engaged at all: a corrupt video was redelivered on every rebalance
     * forever, re-running download/transcode/upload each time. Now a poison message costs
     * at most {@code maxAttempts} attempts and then lands in the DLT with the cause in a
     * header, where an operator can see why without reading logs.
     *
     * Transient failures (S3 timeout, DB blip) get exponential backoff and usually
     * succeed. Permanent failures get parked quickly instead of burning CPU forever.
     */
    @Bean
    public DefaultErrorHandler videoProcessingErrorHandler(
            KafkaTemplate<String, VideoJobMessage> kafkaTemplate,
            @org.springframework.beans.factory.annotation.Value(
                    "${spring.kafka.topic.video-processing.dlt}") String dltTopic) {

        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                kafkaTemplate,
                (record, ex) -> new TopicPartition(dltTopic, record.partition()));

        ExponentialBackOff backOff = new ExponentialBackOff(1000L, 2);
        backOff.setMaxAttempts(3);

        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);
        // Without this the container would keep seeking back to the recovered record.
        handler.setCommitRecovered(true);

        logger.info("Kafka error handling: 3 attempts, exponential backoff, DLT suffix .DLT");
        return handler;
    }
}