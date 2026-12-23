package com.seckill.core.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;

/**
 * Declares the Kafka topics via Spring Kafka's KafkaAdmin; creation is idempotent.
 */
@Configuration
public class KafkaTopicConfig {

    @Bean
    public NewTopic seckillOrderTopic(SeckillProperties properties) {
        return TopicBuilder.name(properties.getKafka().getOrderTopic())
                .partitions(properties.getKafka().getPartitions())
                .replicas(properties.getKafka().getReplicas())
                .config("cleanup.policy", "delete")
                .build();
    }

    @Bean
    public NewTopic seckillOrderDltTopic(SeckillProperties properties) {
        return TopicBuilder.name(properties.getKafka().getDltTopic())
                .partitions(properties.getKafka().getPartitions())
                .replicas(properties.getKafka().getReplicas())
                .config("cleanup.policy", "delete")
                .build();
    }
}
