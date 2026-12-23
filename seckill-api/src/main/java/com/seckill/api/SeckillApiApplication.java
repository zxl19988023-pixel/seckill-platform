package com.seckill.api;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

// The API only writes order events to Redis Streams; Kafka is consumed by the worker, so Kafka
// auto-configuration (and its admin client startup checks) is excluded here.
@SpringBootApplication(scanBasePackages = "com.seckill", exclude = KafkaAutoConfiguration.class)
@ConfigurationPropertiesScan("com.seckill")
public class SeckillApiApplication {

    public static void main(String[] args) {
        SpringApplication.run(SeckillApiApplication.class, args);
    }
}
