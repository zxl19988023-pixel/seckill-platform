package com.seckill.core.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.seckill.common.constant.RedisKeys;
import com.seckill.common.constant.SeckillConstants;
import com.seckill.core.config.SeckillProperties;
import com.seckill.core.dto.SeckillReservationResult;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exercises the real Lua scripts against a real Redis server. Skipped unless
 * {@code SECKILL_IT_REDIS=true}; point {@code REDIS_HOST}/{@code REDIS_PORT} at a disposable
 * Redis instance (scripts/test-lua.sh starts one and runs this test).
 */
class SeckillReservationIntegrationTest {

    private static LettuceConnectionFactory connectionFactory;
    private static StringRedisTemplate redisTemplate;
    private static SeckillReservationService service;

    private long activityId;

    @BeforeAll
    static void connect() {
        Assumptions.assumeTrue("true".equalsIgnoreCase(System.getenv("SECKILL_IT_REDIS")),
                "Set SECKILL_IT_REDIS=true and start a disposable Redis to run Lua integration tests");

        String host = System.getenv().getOrDefault("REDIS_HOST", "127.0.0.1");
        int port = Integer.parseInt(System.getenv().getOrDefault("REDIS_PORT", "6399"));
        String password = System.getenv().getOrDefault("REDIS_PASSWORD", "");

        RedisStandaloneConfiguration config = new RedisStandaloneConfiguration(host, port);
        if (!password.isBlank()) {
            config.setPassword(RedisPassword.of(password));
        }
        connectionFactory = new LettuceConnectionFactory(config);
        connectionFactory.afterPropertiesSet();
        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();

        DefaultRedisScript<Long> execute = script("lua/seckill_execute.lua");
        DefaultRedisScript<Long> preheat = script("lua/seckill_preheat.lua");
        DefaultRedisScript<Long> rollback = script("lua/seckill_rollback.lua");
        DefaultRedisScript<Long> end = script("lua/seckill_end.lua");

        SeckillProperties properties = new SeckillProperties();
        properties.setUserRateLimit(5);
        properties.setUserRateWindowMs(60_000);
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        service = new SeckillReservationService(redisTemplate, execute, preheat, rollback, end,
                objectMapper, properties);
    }

    @AfterAll
    static void disconnect() {
        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }

    @BeforeEach
    void allocateActivityId() {
        Assumptions.assumeTrue(redisTemplate != null, "Redis not connected");
        activityId = 900_000_000L + (System.nanoTime() % 100_000_000L);
    }

    @Test
    void hotPathLifecycleIsAtomicAndIdempotent() {
        long now = System.currentTimeMillis();
        long expireAt = now + Duration.ofDays(1).toMillis();
        long id = activityId;

        assertThat(service.preheat(id, 2, now - 5_000, now + 300_000, expireAt)).isTrue();
        assertThat(service.getRemainingStock(id)).hasValue(2);
        assertThat(service.runtimeStateExists(id)).isTrue();

        // Invalid token is rejected and does not consume the stored path.
        String user1Path = service.generatePath(101L, id);
        assertThat(service.execute(101L, id, "wrong-token").code())
                .isEqualTo(SeckillConstants.EXECUTE_INVALID_PATH);

        // One-time path use: the same token cannot be replayed.
        SeckillReservationResult ok = service.execute(101L, id, user1Path);
        assertThat(ok.code()).isEqualTo(SeckillConstants.EXECUTE_OK);
        assertThat(ok.eventId()).isNotBlank();
        assertThat(service.execute(101L, id, user1Path).code())
                .isEqualTo(SeckillConstants.EXECUTE_INVALID_PATH);

        // A fresh path still yields a duplicate-purchase rejection for the same user.
        String user1SecondPath = service.generatePath(101L, id);
        assertThat(service.execute(101L, id, user1SecondPath).code())
                .isEqualTo(SeckillConstants.EXECUTE_DUPLICATE);

        // Second distinct buyer takes the last unit.
        String user2Path = service.generatePath(102L, id);
        assertThat(service.execute(102L, id, user2Path).code())
                .isEqualTo(SeckillConstants.EXECUTE_OK);
        assertThat(service.getRemainingStock(id)).hasValue(0);

        // Sold-out fast path.
        String user3Path = service.generatePath(103L, id);
        assertThat(service.execute(103L, id, user3Path).code())
                .isEqualTo(SeckillConstants.EXECUTE_SOLD_OUT);
        assertThat(Boolean.TRUE.equals(redisTemplate.hasKey(RedisKeys.empty(id)))).isTrue();

        // Event payloads were appended to the Redis Stream in the same script call.
        assertThat(streamContains("" + id, ok.eventId())).isTrue();

        // A retried preheat must never overwrite live reservations.
        assertThat(service.preheat(id, 2, now - 5_000, now + 300_000, expireAt)).isFalse();
        assertThat(service.getRemainingStock(id)).hasValue(0);

        // Dead-letter rollback: stock returns, sold-out marker is cleared, buyer may retry.
        assertThat(service.rollback(id, "event:" + ok.eventId(), 101L, true, expireAt))
                .isEqualTo(SeckillConstants.ROLLBACK_RELEASED);
        assertThat(service.rollback(id, "event:" + ok.eventId(), 101L, true, expireAt))
                .isEqualTo(SeckillConstants.ROLLBACK_ALREADY_PROCESSED);
        assertThat(service.getRemainingStock(id)).hasValue(1);
        assertThat(Boolean.TRUE.equals(redisTemplate.hasKey(RedisKeys.empty(id)))).isFalse();
        assertThat(service.isReserved(id, 101L)).isFalse();
        String retryPath = service.generatePath(101L, id);
        assertThat(service.execute(101L, id, retryPath).code()).isEqualTo(SeckillConstants.EXECUTE_OK);
        assertThat(service.getRemainingStock(id)).hasValue(0);

        // Order-cancel rollback keeps the buyer in the sold set (no re-buy after cancel).
        assertThat(service.rollback(id, "order:55", 102L, false, expireAt))
                .isEqualTo(SeckillConstants.ROLLBACK_RELEASED);
        assertThat(service.getRemainingStock(id)).hasValue(1);
        assertThat(service.isReserved(id, 102L)).isTrue();
        String user2Again = service.generatePath(102L, id);
        assertThat(service.execute(102L, id, user2Again).code())
                .isEqualTo(SeckillConstants.EXECUTE_DUPLICATE);

        // Manual end is immediate for the hot path.
        assertThat(service.markEnded(id)).isTrue();
        String latePath = service.generatePath(104L, id);
        assertThat(service.execute(104L, id, latePath).code())
                .isEqualTo(SeckillConstants.EXECUTE_ENDED);
        assertThat(service.markEnded(activityId + 777)).isFalse();

        cleanup(id);
    }

    @Test
    void enforcesPerUserRateLimitSaleWindowAndNotReady() {
        long id = activityId;
        long now = System.currentTimeMillis();

        // Per-user fixed window (window is 60s in this test setup).
        assertThat(service.preheat(id, 100, now - 5_000, now + 300_000, now + 86_400_000L)).isTrue();
        // Attempt 1 succeeds; attempts 2-5 pass the limiter and are rejected as duplicates;
        // attempt 6 exceeds the 5-per-minute window for this test configuration.
        for (int i = 0; i < 5; i++) {
            String path = service.generatePath(201L, id);
            int expected = i == 0 ? SeckillConstants.EXECUTE_OK : SeckillConstants.EXECUTE_DUPLICATE;
            assertThat(service.execute(201L, id, path).code()).isEqualTo(expected);
        }
        String sixthPath = service.generatePath(201L, id);
        assertThat(service.execute(201L, id, sixthPath).code())
                .isEqualTo(SeckillConstants.EXECUTE_RATE_LIMITED);
        // Another user is unaffected by user 201's window.
        String otherUserPath = service.generatePath(202L, id);
        assertThat(service.execute(202L, id, otherUserPath).code())
                .isEqualTo(SeckillConstants.EXECUTE_OK);
        cleanup(id);

        long futureId = activityId + 1;
        assertThat(service.preheat(futureId, 10, now + 60_000, now + 120_000, now + 86_400_000L)).isTrue();
        String earlyPath = service.generatePath(202L, futureId);
        assertThat(service.execute(202L, futureId, earlyPath).code())
                .isEqualTo(SeckillConstants.EXECUTE_NOT_STARTED);
        cleanup(futureId);

        long pastId = activityId + 2;
        assertThat(service.preheat(pastId, 10, now - 60_000, now - 1_000, now + 86_400_000L)).isTrue();
        String latePath = service.generatePath(203L, pastId);
        assertThat(service.execute(203L, pastId, latePath).code())
                .isEqualTo(SeckillConstants.EXECUTE_ENDED);
        cleanup(pastId);

        // Path key exists but runtime metadata does not: activity is not ready.
        long missingId = activityId + 3;
        redisTemplate.opsForValue().set(RedisKeys.path(missingId, 204L), "tok", Duration.ofSeconds(30));
        assertThat(service.execute(204L, missingId, "tok").code())
                .isEqualTo(SeckillConstants.EXECUTE_NOT_READY);
        assertThat(service.rollback(missingId, "event:x", 204L, true, now))
                .isEqualTo(SeckillConstants.ROLLBACK_RUNTIME_STATE_MISSING);
        cleanup(missingId);
    }

    @Test
    void concurrentBuyersNeverOversellAndEverySuccessHasAnEvent() throws Exception {
        long id = activityId;
        long now = System.currentTimeMillis();
        int stock = 10;
        int buyers = 120;
        assertThat(service.preheat(id, stock, now - 5_000, now + 300_000, now + 86_400_000L)).isTrue();

        List<String> paths = new ArrayList<>();
        for (int i = 0; i < buyers; i++) {
            paths.add(service.generatePath(1000L + i, id));
        }

        ExecutorService pool = Executors.newFixedThreadPool(32);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<SeckillReservationResult>> futures = new ArrayList<>();
        for (int i = 0; i < buyers; i++) {
            final int index = i;
            Callable<SeckillReservationResult> task = () -> {
                startGate.await(10, TimeUnit.SECONDS);
                return service.execute(1000L + index, id, paths.get(index));
            };
            futures.add(pool.submit(task));
        }
        startGate.countDown();
        pool.shutdown();
        assertThat(pool.awaitTermination(60, TimeUnit.SECONDS)).isTrue();

        AtomicInteger ok = new AtomicInteger();
        AtomicInteger soldOut = new AtomicInteger();
        AtomicInteger other = new AtomicInteger();
        Set<String> eventIds = new HashSet<>();
        for (Future<SeckillReservationResult> future : futures) {
            SeckillReservationResult result = future.get(10, TimeUnit.SECONDS);
            if (result.code() == SeckillConstants.EXECUTE_OK) {
                ok.incrementAndGet();
                assertThat(result.eventId()).isNotBlank();
                eventIds.add(result.eventId());
            } else if (result.code() == SeckillConstants.EXECUTE_SOLD_OUT) {
                soldOut.incrementAndGet();
            } else {
                other.incrementAndGet();
            }
        }

        assertThat(ok.get()).isEqualTo(stock);
        assertThat(eventIds).hasSize(stock);
        assertThat(soldOut.get()).isEqualTo(buyers - stock);
        assertThat(other.get()).isZero();
        assertThat(service.getRemainingStock(id)).hasValue(0);
        assertThat(service.getSoldCount(id)).isEqualTo(stock);

        List<MapRecord<String, Object, Object>> records =
                redisTemplate.opsForStream().range(properties().getStream().getKey(), Range.unbounded());
        long matchingEvents = records == null ? 0 : records.stream()
                .filter(record -> record.getValue() != null
                        && String.valueOf(record.getValue().get("event"))
                        .contains("\"activityId\":" + id))
                .count();
        assertThat(matchingEvents).isEqualTo(stock);
        for (String eventId : eventIds) {
            assertThat(streamContains("" + id, eventId)).isTrue();
        }
        cleanup(id);
    }

    private static SeckillProperties properties() {
        return new SeckillProperties();
    }

    private boolean streamContains(String activityIdLiteral, String eventId) {
        List<MapRecord<String, Object, Object>> records =
                redisTemplate.opsForStream().range("seckill:stream:orders", Range.unbounded());
        if (records == null) {
            return false;
        }
        return records.stream().anyMatch(record -> record.getValue() != null
                && String.valueOf(record.getValue().get("event")).contains("\"eventId\":\"" + eventId + "\"")
                && String.valueOf(record.getValue().get("event")).contains("\"activityId\":" + activityIdLiteral));
    }

    private static void cleanup(long id) {
        redisTemplate.delete(List.of(
                RedisKeys.stock(id),
                RedisKeys.sold(id),
                RedisKeys.empty(id),
                RedisKeys.meta(id),
                RedisKeys.released(id)));
        Set<String> extra = redisTemplate.keys("seckill:path:" + id + ":*");
        if (extra != null && !extra.isEmpty()) {
            redisTemplate.delete(extra);
        }
        Set<String> limits = redisTemplate.keys("seckill:limit:" + id + ":*");
        if (limits != null && !limits.isEmpty()) {
            redisTemplate.delete(limits);
        }
    }

    private static DefaultRedisScript<Long> script(String location) {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(location));
        script.setResultType(Long.class);
        return script;
    }
}
