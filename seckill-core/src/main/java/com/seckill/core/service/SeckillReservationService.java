package com.seckill.core.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.seckill.common.constant.RedisKeys;
import com.seckill.common.constant.SeckillConstants;
import com.seckill.common.event.SeckillOrderEvent;
import com.seckill.common.exception.SeckillException;
import com.seckill.core.config.SeckillProperties;
import com.seckill.core.dto.SeckillReservationResult;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.OptionalInt;
import java.util.UUID;

/**
 * Low-level Redis operations for the seckill hot path. Every state change is a single Lua
 * script call so that it is atomic on the Redis server.
 */
@Service
public class SeckillReservationService {

    private final StringRedisTemplate redisTemplate;
    private final DefaultRedisScript<Long> executeScript;
    private final DefaultRedisScript<Long> preheatScript;
    private final DefaultRedisScript<Long> rollbackScript;
    private final DefaultRedisScript<Long> endScript;
    private final ObjectMapper objectMapper;
    private final SeckillProperties properties;
    private final SecureRandom secureRandom = new SecureRandom();

    public SeckillReservationService(
            StringRedisTemplate redisTemplate,
            @Qualifier("seckillExecuteScript") DefaultRedisScript<Long> executeScript,
            @Qualifier("seckillPreheatScript") DefaultRedisScript<Long> preheatScript,
            @Qualifier("seckillRollbackScript") DefaultRedisScript<Long> rollbackScript,
            @Qualifier("seckillEndScript") DefaultRedisScript<Long> endScript,
            ObjectMapper objectMapper,
            SeckillProperties properties) {
        this.redisTemplate = redisTemplate;
        this.executeScript = executeScript;
        this.preheatScript = preheatScript;
        this.rollbackScript = rollbackScript;
        this.endScript = endScript;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    /**
     * Issues a new one-time, user-bound path token. A newer token replaces the previous one.
     */
    public String generatePath(long userId, long activityId) {
        byte[] bytes = new byte[18];
        secureRandom.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        redisTemplate.opsForValue().set(
                RedisKeys.path(activityId, userId),
                token,
                Duration.ofSeconds(properties.getPathTtlSeconds()));
        return token;
    }

    /**
     * Executes the atomic reservation script. Redis/network exceptions propagate to the caller
     * so that the API layer can trip its circuit breaker and return a retryable 503.
     */
    public SeckillReservationResult execute(long userId, long activityId, String pathToken) {
        String eventId = UUID.randomUUID().toString();
        SeckillOrderEvent event = new SeckillOrderEvent(eventId, userId, activityId, System.currentTimeMillis());
        String eventJson;
        try {
            eventJson = objectMapper.writeValueAsString(event);
        } catch (JsonProcessingException e) {
            throw new SeckillException(com.seckill.common.api.ErrorCode.SYSTEM_BUSY, "订单事件序列化失败", e);
        }

        List<String> keys = List.of(
                RedisKeys.path(activityId, userId),
                RedisKeys.stock(activityId),
                RedisKeys.sold(activityId),
                RedisKeys.empty(activityId),
                RedisKeys.limit(activityId, userId),
                properties.getStream().getKey(),
                RedisKeys.meta(activityId));

        Long result = redisTemplate.execute(
                executeScript,
                keys,
                String.valueOf(userId),
                pathToken,
                String.valueOf(properties.getUserRateLimit()),
                String.valueOf(properties.getUserRateWindowMs()),
                eventJson);

        int code = result == null ? SeckillConstants.EXECUTE_INTERNAL_ERROR : result.intValue();
        return new SeckillReservationResult(code, code == SeckillConstants.EXECUTE_OK ? eventId : null);
    }

    /**
     * Initializes stock, sold set, sold-out marker and sale-window metadata for a draft activity.
     *
     * @return true if state was initialized; false if Redis already holds live reservations for
     *         the activity (the script refuses to overwrite them)
     */
    public boolean preheat(long activityId, int stockCount, long startAt, long endAt, long expireAt) {
        List<String> keys = List.of(
                RedisKeys.stock(activityId),
                RedisKeys.sold(activityId),
                RedisKeys.empty(activityId),
                RedisKeys.meta(activityId));
        Long result = redisTemplate.execute(
                preheatScript, keys,
                String.valueOf(stockCount),
                String.valueOf(startAt),
                String.valueOf(endAt),
                String.valueOf(expireAt));
        if (result == null) {
            throw new SeckillException(com.seckill.common.api.ErrorCode.SYSTEM_BUSY,
                    "活动预热失败：Redis 未返回结果");
        }
        return result == 1L;
    }

    /**
     * Forces the sale window to end immediately in Redis.
     *
     * @return true if runtime state existed and was updated
     */
    public boolean markEnded(long activityId) {
        Long result = redisTemplate.execute(
                endScript, List.of(RedisKeys.meta(activityId)), "0");
        return result != null && result == 1L;
    }

    /**
     * Idempotently returns a reservation to the stock pool.
     *
     * @return 1 released, 0 already processed, -1 runtime state missing
     */
    public int rollback(long activityId, String idempotencyToken, long buyerId,
                        boolean removeFromSold, long expireAt) {
        List<String> keys = List.of(
                RedisKeys.stock(activityId),
                RedisKeys.sold(activityId),
                RedisKeys.empty(activityId),
                RedisKeys.released(activityId),
                RedisKeys.meta(activityId));
        Long result = redisTemplate.execute(
                rollbackScript, keys,
                idempotencyToken,
                String.valueOf(buyerId),
                removeFromSold ? "1" : "0",
                String.valueOf(expireAt));
        if (result == null) {
            throw new IllegalStateException("Unexpected null result from rollback script");
        }
        return result.intValue();
    }

    public boolean isReserved(long activityId, long userId) {
        return Boolean.TRUE.equals(redisTemplate.opsForSet().isMember(
                RedisKeys.sold(activityId), String.valueOf(userId)));
    }

    public OptionalInt getRemainingStock(long activityId) {
        String value = redisTemplate.opsForValue().get(RedisKeys.stock(activityId));
        if (value == null) {
            return OptionalInt.empty();
        }
        try {
            return OptionalInt.of(Integer.parseInt(value));
        } catch (NumberFormatException e) {
            return OptionalInt.empty();
        }
    }

    public long getSoldCount(long activityId) {
        Long size = redisTemplate.opsForSet().size(RedisKeys.sold(activityId));
        return size == null ? 0L : size;
    }

    public boolean runtimeStateExists(long activityId) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(RedisKeys.meta(activityId)));
    }

    /** Reads raw key value for diagnostics/tests. */
    public String getRaw(String key) {
        return redisTemplate.opsForValue().get(key);
    }

    /** Converts an arbitrary string to bytes for tests that validate script loading. */
    static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
