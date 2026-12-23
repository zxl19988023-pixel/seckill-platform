package com.seckill.core.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.script.DefaultRedisScript;

@Configuration
public class RedisConfig {

    @Bean
    public DefaultRedisScript<Long> seckillExecuteScript() {
        return script("lua/seckill_execute.lua");
    }

    @Bean
    public DefaultRedisScript<Long> seckillPreheatScript() {
        return script("lua/seckill_preheat.lua");
    }

    @Bean
    public DefaultRedisScript<Long> seckillRollbackScript() {
        return script("lua/seckill_rollback.lua");
    }

    @Bean
    public DefaultRedisScript<Long> seckillEndScript() {
        return script("lua/seckill_end.lua");
    }

    private static DefaultRedisScript<Long> script(String location) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(location));
        script.setResultType(Long.class);
        return script;
    }
}
