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
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.ratelimiter.RateLimiter;
import io.github.resilience4j.ratelimiter.RateLimiterConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillAppServiceTest {

    @Mock
    private SeckillReservationService reservationService;
    @Mock
    private ActivityService activityService;
    @Mock
    private OrderService orderService;
    @Mock
    private SeckillMetrics metrics;

    private SeckillProperties properties;

    @BeforeEach
    void setUp() {
        properties = new SeckillProperties();
    }

    private SeckillAppService service(RateLimiter rateLimiter, CircuitBreaker circuitBreaker) {
        return new SeckillAppService(reservationService, activityService, orderService,
                rateLimiter, circuitBreaker, metrics, properties);
    }

    private static RateLimiter generousLimiter() {
        return RateLimiter.of("test", RateLimiterConfig.custom()
                .limitForPeriod(1000)
                .limitRefreshPeriod(Duration.ofSeconds(1))
                .timeoutDuration(Duration.ZERO)
                .build());
    }

    private static CircuitBreaker generousBreaker() {
        return CircuitBreaker.of("test", CircuitBreakerConfig.custom()
                .minimumNumberOfCalls(1000)
                .slidingWindowSize(1000)
                .build());
    }

    @Test
    void getPathRejectsActivityStatesBeforeTouchingRedis() {
        when(activityService.getActivity(1L)).thenReturn(activity(SeckillConstants.ACTIVITY_ENDED, -10, 10));
        assertThatThrownBy(() -> service(generousLimiter(), generousBreaker()).getPath(7L, 1L))
                .isInstanceOf(SeckillException.class)
                .extracting(e -> ((SeckillException) e).getErrorCode())
                .isEqualTo(ErrorCode.ACTIVITY_ENDED);

        when(activityService.getActivity(2L)).thenReturn(activity(SeckillConstants.ACTIVITY_DRAFT, -10, 10));
        assertThatThrownBy(() -> service(generousLimiter(), generousBreaker()).getPath(7L, 2L))
                .isInstanceOf(SeckillException.class)
                .extracting(e -> ((SeckillException) e).getErrorCode())
                .isEqualTo(ErrorCode.ACTIVITY_NOT_READY);

        when(activityService.getActivity(3L)).thenReturn(activity(SeckillConstants.ACTIVITY_PREHEATED, 10, 20));
        assertThatThrownBy(() -> service(generousLimiter(), generousBreaker()).getPath(7L, 3L))
                .isInstanceOf(SeckillException.class)
                .extracting(e -> ((SeckillException) e).getErrorCode())
                .isEqualTo(ErrorCode.ACTIVITY_NOT_STARTED);

        verify(reservationService, never()).generatePath(anyLong(), anyLong());
    }

    @Test
    void getPathReturnsTokenForOngoingPreheatedActivity() {
        when(activityService.getActivity(1L)).thenReturn(activity(SeckillConstants.ACTIVITY_PREHEATED, -10, 10));
        when(reservationService.generatePath(7L, 1L)).thenReturn("token-abc");

        SeckillPathVO path = service(generousLimiter(), generousBreaker()).getPath(7L, 1L);

        assertThat(path.path()).isEqualTo("token-abc");
        assertThat(path.activityId()).isEqualTo(1L);
        assertThat(path.expiresInSeconds()).isEqualTo(properties.getPathTtlSeconds());
        assertThat(path.serverTime()).isNotNull();
    }

    @Test
    void getPathMapsRedisFailureToSystemBusy() {
        when(activityService.getActivity(1L)).thenReturn(activity(SeckillConstants.ACTIVITY_PREHEATED, -10, 10));
        when(reservationService.generatePath(7L, 1L)).thenThrow(new IllegalStateException("redis down"));

        assertThatThrownBy(() -> service(generousLimiter(), generousBreaker()).getPath(7L, 1L))
                .isInstanceOf(SeckillException.class)
                .extracting(e -> ((SeckillException) e).getErrorCode())
                .isEqualTo(ErrorCode.SYSTEM_BUSY);
    }

    @Test
    void executeRejectsMalformedPathWithoutCallingRedis() {
        SeckillAppService service = service(generousLimiter(), generousBreaker());

        SeckillExecution nullPath = service.execute(7L, 1L, null);
        SeckillExecution blankPath = service.execute(7L, 1L, "   ");
        SeckillExecution longPath = service.execute(7L, 1L, "x".repeat(129));

        assertThat(nullPath.errorCode()).isEqualTo(ErrorCode.INVALID_PATH);
        assertThat(blankPath.errorCode()).isEqualTo(ErrorCode.INVALID_PATH);
        assertThat(longPath.errorCode()).isEqualTo(ErrorCode.INVALID_PATH);
        verify(reservationService, never()).execute(anyLong(), anyLong(), anyString());
    }

    @Test
    void executeLocalRateLimiterShortCircuitsBeforeRedis() {
        RateLimiter limiter = RateLimiter.of("tiny", RateLimiterConfig.custom()
                .limitForPeriod(1)
                .limitRefreshPeriod(Duration.ofSeconds(10))
                .timeoutDuration(Duration.ZERO)
                .build());
        when(reservationService.execute(7L, 1L, "token"))
                .thenReturn(new SeckillReservationResult(SeckillConstants.EXECUTE_OK, "evt-1"));
        SeckillAppService service = service(limiter, generousBreaker());

        SeckillExecution first = service.execute(7L, 1L, "token");
        SeckillExecution second = service.execute(7L, 1L, "token");

        assertThat(first.successful()).isTrue();
        assertThat(second.errorCode()).isEqualTo(ErrorCode.RATE_LIMITED);
        verify(reservationService, times(1)).execute(7L, 1L, "token");
    }

    @Test
    void executeReturnsSuccessEventIdAndRecordsMetric() {
        when(reservationService.execute(7L, 1L, "token"))
                .thenReturn(new SeckillReservationResult(SeckillConstants.EXECUTE_OK, "evt-1"));

        SeckillExecution execution = service(generousLimiter(), generousBreaker()).execute(7L, 1L, "token");

        assertThat(execution.successful()).isTrue();
        assertThat(execution.eventId()).isEqualTo("evt-1");
        assertThat(execution.message()).isEqualTo(ErrorCode.SUCCESS.message());
        verify(metrics).recordSeckillResult("success");
    }

    @ParameterizedTest
    @CsvSource({
            "0,SOLD_OUT,sold_out",
            "-1,DUPLICATE_PURCHASE,duplicate",
            "-2,INVALID_PATH,invalid_path",
            "-3,RATE_LIMITED,rate_limited",
            "-4,ACTIVITY_NOT_STARTED,not_started",
            "-5,ACTIVITY_ENDED,ended",
            "-6,ACTIVITY_NOT_READY,not_ready",
            "-99,SYSTEM_BUSY,system_busy"
    })
    void executeMapsEveryLuaCodeToStableErrorCode(int luaCode, ErrorCode expected, String metricOutcome) {
        when(reservationService.execute(7L, 1L, "token"))
                .thenReturn(new SeckillReservationResult(luaCode, null));

        SeckillExecution execution = service(generousLimiter(), generousBreaker()).execute(7L, 1L, "token");

        assertThat(execution.successful()).isFalse();
        assertThat(execution.errorCode()).isEqualTo(expected);
        assertThat(execution.eventId()).isNull();
        verify(metrics).recordSeckillResult(metricOutcome);
    }

    @Test
    void executeOpensCircuitAfterRepeatedRedisFailuresAndFailsFast() {
        CircuitBreaker breaker = CircuitBreaker.of("small", CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(2)
                .minimumNumberOfCalls(2)
                .failureRateThreshold(50f)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .build());
        when(reservationService.execute(7L, 1L, "token"))
                .thenThrow(new IllegalStateException("redis down"));
        SeckillAppService service = service(generousLimiter(), breaker);

        SeckillExecution first = service.execute(7L, 1L, "token");
        SeckillExecution second = service.execute(7L, 1L, "token");
        SeckillExecution third = service.execute(7L, 1L, "token");

        assertThat(first.errorCode()).isEqualTo(ErrorCode.SYSTEM_BUSY);
        assertThat(second.errorCode()).isEqualTo(ErrorCode.SYSTEM_BUSY);
        assertThat(third.errorCode()).isEqualTo(ErrorCode.SYSTEM_BUSY);
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.OPEN);
        verify(reservationService, times(2)).execute(7L, 1L, "token");
        verify(metrics, org.mockito.Mockito.atLeastOnce()).updateCircuitOpen(true);
    }

    @Test
    void getResultDelegatesToOrderService() {
        when(orderService.getResult(7L, 1L)).thenReturn(SeckillResultVO.queuing());

        SeckillResultVO result = service(generousLimiter(), generousBreaker()).getResult(7L, 1L);

        assertThat(result.state()).isEqualTo(SeckillResultVO.QUEUING);
    }

    private static ActivityVO activity(int status, int startOffsetMinutes, int endOffsetMinutes) {
        LocalDateTime now = LocalDateTime.now();
        boolean preheated = status == SeckillConstants.ACTIVITY_PREHEATED;
        return new ActivityVO(1L, 1L, "Phone", "Title", null,
                new BigDecimal("7999.00"), new BigDecimal("4999.00"), 10,
                now.plusMinutes(startOffsetMinutes), now.plusMinutes(endOffsetMinutes),
                status, preheated ? "ONGOING" : "DRAFT", preheated);
    }
}
