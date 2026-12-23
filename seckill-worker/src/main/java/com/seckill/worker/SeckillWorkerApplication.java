package com.seckill.worker;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(scanBasePackages = "com.seckill")
@ConfigurationPropertiesScan("com.seckill")
@EnableScheduling
public class SeckillWorkerApplication {

    public static void main(String[] args) {
        SpringApplication.run(SeckillWorkerApplication.class, args);
    }
}
