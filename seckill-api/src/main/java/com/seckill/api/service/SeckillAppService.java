package com.seckill.api.service;

import com.seckill.api.dto.SeckillExecution;
import com.seckill.api.dto.SeckillPathVO;
import com.seckill.common.api.ErrorCode;
import com.seckill.common.constant.SeckillConstants;
import com.seckill.common.exception.SeckillException;
import com.seckill.core.config.SeckillProperties;
import com.seckill.core.dto.ActivityVO;
import com.seckill.core.dto.SeckillReservationResult;
import com.seckill.core.dto.SeckillResultVO;
import com.seckill.core.metrics.SeckillMetrics;
import com.seckill.core.service.ActivityService;
import com.seckill.core.service.OrderService;
import com.seckill.core.service.SeckillReservationService;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.ratelimiter.RateLimiter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * Application service for seckill endpoints. Guards are applied in this order:
 * local rate limiter -> circuit breaker -> atomic Redis script.
 * Expected business outcomes are returned as values (no exception-driven control flow).
 */
@Slf4j
@Service
public class SeckillAppService {

    private final SeckillReservationService reservationService;
    private final ActivityService activityService;
    private final OrderService orderService;
    private final RateLimiter localRateLimiter;
    private final CircuitBreaker circuitBreaker;
    private final SeckillMetrics metrics;
    private final SeckillProperties properties;

    public SeckillAppService(SeckillReservationService reservationService,
                             ActivityService activityService,
                             OrderService orderService,
                             RateLimiter seckillLocalRateLimiter,
                             CircuitBreaker seckillCircuitBreaker,
                             SeckillMetrics metrics,
                             SeckillProperties properties) {
        this.reservationService = reservationService;
        this.activityService = activityService;
        this.orderService = orderService;
        this.localRateLimiter = seckillLocalRateLimiter;
        this.circuitBreaker = seckillCircuitBreaker;
        this.metrics = metrics;
        this.properties = properties;
    }

    public SeckillPathVO getPath(long userId, long activityId) {
        ActivityVO activity = activityService.getActivity(activityId);
        LocalDateTime now = LocalDateTime.now();
        if (activity.status() == SeckillConstants.ACTIVITY_ENDED
                || activity.endTime() == null || !now.isBefore(activity.endTime())) {
            throw new SeckillException(ErrorCode.ACTIVITY_ENDED);
        }
        if (activity.status() != SeckillConstants.ACTIVITY_PREHEATED) {
            throw new SeckillException(ErrorCode.ACTIVITY_NOT_READY);
        }
        if (activity.startTime() == null || now.isBefore(activity.startTime())) {
            throw new SeckillException(ErrorCode.ACTIVITY_NOT_STARTED);
        }
        try {
            String token = reservationService.generatePath(userId, activityId);
            return new SeckillPathVO(activityId, token, properties.getPathTtlSeconds(), now);
        } catch (RuntimeException e) {
            log.error("Failed to generate seckill path for activity {}", activityId, e);
            throw new SeckillException(ErrorCode.SYSTEM_BUSY, "获取秒杀地址失败，请稍后重试", e);
        }
    }

    public SeckillExecution execute(long userId, long activityId, String path) {
        if (path == null || path.isBlank() || path.length() > 128) {
            return reject("invalid_path", ErrorCode.INVALID_PATH);
        }
        if (!localRateLimiter.acquirePermission()) {
            return reject("rate_limited", ErrorCode.RATE_LIMITED);
        }
        SeckillReservationResult result;
        try {
            result = circuitBreaker.executeSupplier(() -> reservationService.execute(userId, activityId, path));
        } catch (CallNotPermittedException e) {
            return reject("circuit_open", ErrorCode.SYSTEM_BUSY);
        } catch (SeckillException e) {
            log.error("Seckill execution rejected by internal error, activityId={}", activityId, e);
            return reject("system_busy", ErrorCode.SYSTEM_BUSY);
        } catch (RuntimeException e) {
            log.error("Seckill execution failed (Redis unavailable?), activityId={}", activityId, e);
            return reject("system_busy", ErrorCode.SYSTEM_BUSY);
        } finally {
            CircuitBreaker.State state = circuitBreaker.getState();
            metrics.updateCircuitOpen(state == CircuitBreaker.State.OPEN || state == CircuitBreaker.State.FORCED_OPEN);
        }

        switch (result.code()) {
            case SeckillConstants.EXECUTE_OK -> {
                metrics.recordSeckillResult("success");
                return SeckillExecution.success(result.eventId());
            }
            case SeckillConstants.EXECUTE_SOLD_OUT -> {
                return reject("sold_out", ErrorCode.SOLD_OUT);
            }
            case SeckillConstants.EXECUTE_DUPLICATE -> {
                return reject("duplicate", ErrorCode.DUPLICATE_PURCHASE);
            }
            case SeckillConstants.EXECUTE_INVALID_PATH -> {
                return reject("invalid_path", ErrorCode.INVALID_PATH);
            }
            case SeckillConstants.EXECUTE_RATE_LIMITED -> {
                return reject("rate_limited", ErrorCode.RATE_LIMITED);
            }
            case SeckillConstants.EXECUTE_NOT_STARTED -> {
                return reject("not_started", ErrorCode.ACTIVITY_NOT_STARTED);
            }
            case SeckillConstants.EXECUTE_ENDED -> {
                return reject("ended", ErrorCode.ACTIVITY_ENDED);
            }
            case SeckillConstants.EXECUTE_NOT_READY -> {
                return reject("not_ready", ErrorCode.ACTIVITY_NOT_READY);
            }
            default -> {
                return reject("system_busy", ErrorCode.SYSTEM_BUSY);
            }
        }
    }

    public SeckillResultVO getResult(long userId, long activityId) {
        return orderService.getResult(userId, activityId);
    }

    private SeckillExecution reject(String metricOutcome, ErrorCode errorCode) {
        metrics.recordSeckillResult(metricOutcome);
        return SeckillExecution.rejected(errorCode);
    }
}
