package com.seckill.api.config;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import com.seckill.core.config.SeckillProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * Hot-path guards: a per-instance token bucket (last line of defence against Redis overload)
 * and a circuit breaker that short-circuits to 503 when Redis is failing.
 */
@Configuration
public class SeckillGuardsConfig {

    @Bean
    public RateLimiter seckillLocalRateLimiter(SeckillProperties properties) {
        return RateLimiter.of("seckill-local", RateLimiterConfig.custom()
                .limitForPeriod(Math.max(1, properties.getLocalRateLimit()))
                .limitRefreshPeriod(Duration.ofSeconds(1))
                .timeoutDuration(Duration.ZERO)
                .build());
    }

    @Bean
    public CircuitBreaker seckillCircuitBreaker(SeckillProperties properties) {
        SeckillProperties.CircuitBreaker cb = properties.getCircuitBreaker();
        return CircuitBreaker.of("seckill-redis", CircuitBreakerConfig.custom()
                .failureRateThreshold(cb.getFailureRateThreshold())
                .slowCallRateThreshold(cb.getSlowCallRateThreshold())
                .slowCallDurationThreshold(Duration.ofMillis(cb.getSlowCallDurationMs()))
                .waitDurationInOpenState(Duration.ofSeconds(cb.getWaitDurationInOpenStateSeconds()))
                .slidingWindowSize(cb.getSlidingWindowSize())
                .minimumNumberOfCalls(cb.getMinimumNumberOfCalls())
                .permittedNumberOfCallsInHalfOpenState(cb.getPermittedNumberOfCallsInHalfOpenState())
                .automaticTransitionFromOpenToHalfOpenEnabled(true)
                .build());
    }
}
