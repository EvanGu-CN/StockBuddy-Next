package com.stockbuddy.core.config;

import com.fasterxml.jackson.core.JsonProcessingException;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.annotation.EnableKafka;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

@Configuration
@EnableKafka
public class KafkaConfig {

    @Value("${stockbuddy.kafka.dispatch-topic:stockbuddy.ai.task.dispatch}")
    private String dispatchTopic;

    @Value("${stockbuddy.kafka.event-topic:stockbuddy.ai.task.event}")
    private String eventTopic;

    @Value("${stockbuddy.kafka.dlq-topic:stockbuddy.ai.task.dlq}")
    private String dlqTopic;

    @Value("${stockbuddy.kafka.job-dispatch-topic:stockbuddy.ai.job.dispatch}")
    private String jobDispatchTopic;

    @Value("${stockbuddy.kafka.job-event-topic:stockbuddy.ai.job.event}")
    private String jobEventTopic;

    @Bean
    public NewTopic aiTaskDispatchTopic() {
        return TopicBuilder.name(dispatchTopic).partitions(6).replicas(1).build();
    }

    @Bean
    public NewTopic aiTaskEventTopic() {
        return TopicBuilder.name(eventTopic).partitions(6).replicas(1).build();
    }

    @Bean
    public NewTopic aiTaskDlqTopic() {
        return TopicBuilder.name(dlqTopic).partitions(3).replicas(1).build();
    }

    @Bean
    public NewTopic aiJobDispatchTopic() {
        return TopicBuilder.name(jobDispatchTopic).partitions(3).replicas(1).build();
    }

    @Bean
    public NewTopic aiJobEventTopic() {
        return TopicBuilder.name(jobEventTopic).partitions(3).replicas(1).build();
    }

    @Bean
    public CommonErrorHandler kafkaErrorHandler(KafkaTemplate<?, ?> kafkaTemplate) {
        // Use partition -1 so 6-partition source topics route cleanly to the 3-partition DLQ topic.
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                kafkaTemplate, (record, ex) -> new TopicPartition(dlqTopic, -1));
        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, new FixedBackOff(1000L, 2L));
        handler.addNotRetryableExceptions(IllegalArgumentException.class, JsonProcessingException.class);
        return handler;
    }
}
