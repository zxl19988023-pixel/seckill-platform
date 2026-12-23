package com.seckill.core.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * All tunables of the seckill platform. Defaults are safe for a local single-node run;
 * production overrides come from environment variables (see .env.example / README).
 */
@Data
@ConfigurationProperties(prefix = "seckill")
public class SeckillProperties {

    private Jwt jwt = new Jwt();
    private Cors cors = new Cors();
    private Admin admin = new Admin();
    private Stream stream = new Stream();
    private Relay relay = new Relay();
    private Kafka kafka = new Kafka();
    private Order order = new Order();
    private CircuitBreaker circuitBreaker = new CircuitBreaker();

    /** Dynamic path TTL in seconds (one-time use, bound to the requesting user). */
    private int pathTtlSeconds = 30;
    /** Per-user per-activity request limit inside the fixed window. */
    private int userRateLimit = 5;
    /** Fixed-window length for the per-user limit. */
    private long userRateWindowMs = 1000;
    /** Per-instance local rate limit (requests/second) guarding Redis against overload. */
    private int localRateLimit = 5000;
    /** Local Caffeine cache TTL for activity reads. */
    private int activityCacheTtlSeconds = 2;
    /** Seconds a canceled order may still hold a late rollback beyond activity end. */
    private int reservationGraceDays = 7;

    @Data
    public static class Jwt {
        private String secret = "";
        private long expirationMs = 7_200_000L;
        private String issuer = "seckill-platform";
    }

    @Data
    public static class Cors {
        private List<String> allowedOrigins = new ArrayList<>();
    }

    @Data
    public static class Admin {
        private String username = "";
        private String password = "";
    }

    @Data
    public static class Stream {
        private String key = "seckill:stream:orders";
        private String group = "seckill-order-relay";
    }

    @Data
    public static class Relay {
        private boolean enabled = true;
        private long pollIntervalMs = 50;
        private int batchSize = 200;
        private String consumerName = "relay-1";
        private long claimMinIdleMs = 60_000;
        private long claimIntervalMs = 30_000;
        private long kafkaSendTimeoutMs = 5000;
        private long retryBackoffMs = 2000;
        private int maxBatchesPerTick = 20;
        /** Consumer name of the scheduled pending-message reclaimer; one active reclaimer is enough. */
        private String claimerConsumerName = "relay-claimer";
    }

    @Data
    public static class Kafka {
        private String orderTopic = "seckill.order.create.v1";
        private String dltTopic = "seckill.order.create.v1.DLT";
        private String orderGroup = "seckill-order-worker";
        private String dltGroup = "seckill-order-worker-dlt";
        private int partitions = 12;
        private int replicas = 1;
        private int consumerConcurrency = 3;
        private int dltConcurrency = 1;
        private long dltRetryIntervalMs = 2000;
    }

    @Data
    public static class Order {
        private int paymentTimeoutMinutes = 30;
        private long timeoutScanIntervalMs = 30_000;
        private int timeoutBatchSize = 200;
        private long reconcileIntervalMs = 60_000;
        private int reconcileLookbackHours = 24;
        private int reconcileCancelBatchSize = 500;
        private long stockMetricsIntervalMs = 10_000;
    }

    @Data
    public static class CircuitBreaker {
        private float failureRateThreshold = 50f;
        private float slowCallRateThreshold = 80f;
        private long slowCallDurationMs = 2000;
        private long waitDurationInOpenStateSeconds = 10;
        private int slidingWindowSize = 100;
        private int minimumNumberOfCalls = 20;
        private int permittedNumberOfCallsInHalfOpenState = 10;
    }
}
