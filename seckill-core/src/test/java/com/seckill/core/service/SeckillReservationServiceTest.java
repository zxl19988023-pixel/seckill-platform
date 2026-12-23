package com.seckill.core.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.seckill.common.api.ErrorCode;
import com.seckill.common.constant.RedisKeys;
import com.seckill.common.constant.SeckillConstants;
import com.seckill.common.exception.SeckillException;
import com.seckill.core.config.SeckillProperties;
import com.seckill.core.dto.SeckillReservationResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.DefaultRedisScript;

import java.time.Duration;
import java.util.List;
import java.util.OptionalInt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SeckillReservationServiceTest {

    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private ValueOperations<String, String> valueOps;
    @Mock
    private SetOperations<String, String> setOps;

    private DefaultRedisScript<Long> executeScript;
    private DefaultRedisScript<Long> preheatScript;
    private DefaultRedisScript<Long> rollbackScript;
    private DefaultRedisScript<Long> endScript;
    private SeckillProperties properties;
    private SeckillReservationService service;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        executeScript = mock(DefaultRedisScript.class);
        preheatScript = mock(DefaultRedisScript.class);
        rollbackScript = mock(DefaultRedisScript.class);
        endScript = mock(DefaultRedisScript.class);
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
        lenient().when(redisTemplate.opsForSet()).thenReturn(setOps);
        properties = new SeckillProperties();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        service = new SeckillReservationService(redisTemplate, executeScript, preheatScript,
                rollbackScript, endScript, objectMapper, properties);
    }

    @Test
    void generatePathStoresUserBoundTokenWithConfiguredTtl() {
        String token = service.generatePath(7L, 3L);

        assertThat(token).isNotBlank().doesNotContain("=", "+", "/");
        ArgumentCaptor<String> value = ArgumentCaptor.forClass(String.class);
        verify(valueOps).set(eq(RedisKeys.path(3L, 7L)), value.capture(),
                eq(Duration.ofSeconds(properties.getPathTtlSeconds())));
        assertThat(value.getValue()).isEqualTo(token);
    }

    @Test
    void executePassesKeysAndArgumentsInScriptOrder() {
        when(redisTemplate.execute(eq(executeScript), anyList(), any(), any(), any(), any(), any()))
                .thenReturn(1L);

        SeckillReservationResult result = service.execute(7L, 3L, "token-1");

        assertThat(result.code()).isEqualTo(SeckillConstants.EXECUTE_OK);
        assertThat(result.eventId()).isNotBlank();
        ArgumentCaptor<List<String>> keysCaptor = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(redisTemplate).execute(eq(executeScript), keysCaptor.capture(), argsCaptor.capture());
        assertThat(keysCaptor.getValue()).containsExactly(
                "seckill:path:3:7",
                "seckill:stock:3",
                "seckill:sold:3",
                "seckill:empty:3",
                "seckill:limit:3:7",
                "seckill:stream:orders",
                "seckill:meta:3");
        Object[] args = argsCaptor.getValue();
        assertThat(args).hasSize(5);
        assertThat(args[0]).isEqualTo("7");
        assertThat(args[1]).isEqualTo("token-1");
        assertThat(args[2]).isEqualTo("5");
        assertThat(args[3]).isEqualTo("1000");
        assertThat((String) args[4]).contains("\"eventId\":\"" + result.eventId() + "\"")
                .contains("\"userId\":7")
                .contains("\"activityId\":3");
    }

    @Test
    void executeMapsRejectionCodeAndOmitsEventId() {
        when(redisTemplate.execute(eq(executeScript), anyList(), any(), any(), any(), any(), any()))
                .thenReturn(-1L);

        SeckillReservationResult result = service.execute(7L, 3L, "token-1");

        assertThat(result.code()).isEqualTo(SeckillConstants.EXECUTE_DUPLICATE);
        assertThat(result.eventId()).isNull();
    }

    @Test
    void executeTreatsNullScriptResultAsInternalError() {
        when(redisTemplate.execute(eq(executeScript), anyList(), any(), any(), any(), any(), any())).thenReturn(null);

        SeckillReservationResult result = service.execute(7L, 3L, "token-1");

        assertThat(result.code()).isEqualTo(SeckillConstants.EXECUTE_INTERNAL_ERROR);
        assertThat(result.eventId()).isNull();
    }

    @Test
    void preheatReturnsTrueWhenInitializedAndFalseWhenRefused() {
        when(redisTemplate.execute(eq(preheatScript), anyList(), any(), any(), any(), any()))
                .thenReturn(1L, 0L, null);

        assertThat(service.preheat(3L, 10, 1000L, 2000L, 3000L)).isTrue();
        assertThat(service.preheat(3L, 10, 1000L, 2000L, 3000L)).isFalse();
        assertThatThrownBy(() -> service.preheat(3L, 10, 1000L, 2000L, 3000L))
                .isInstanceOf(SeckillException.class)
                .extracting(e -> ((SeckillException) e).getErrorCode())
                .isEqualTo(ErrorCode.SYSTEM_BUSY);
    }

    @Test
    void rollbackPassesIdempotencyTokenAndBooleanFlag() {
        when(redisTemplate.execute(eq(rollbackScript), anyList(), any(), any(), any(), any())).thenReturn(1L);

        int code = service.rollback(3L, "event:abc", 7L, true, 9999L);

        assertThat(code).isEqualTo(1);
        ArgumentCaptor<Object[]> argsCaptor = ArgumentCaptor.forClass(Object[].class);
        verify(redisTemplate).execute(eq(rollbackScript), anyList(), argsCaptor.capture());
        assertThat(argsCaptor.getValue()).containsExactly("event:abc", "7", "1", "9999");
    }

    @Test
    void markEndedReflectsScriptResult() {
        when(redisTemplate.execute(eq(endScript), eq(List.of(RedisKeys.meta(3L))), any()))
                .thenReturn(1L, 0L);

        assertThat(service.markEnded(3L)).isTrue();
        assertThat(service.markEnded(3L)).isFalse();
    }

    @Test
    void remainingStockParsesValueAndHandlesMissingOrCorrupt() {
        when(valueOps.get("seckill:stock:3")).thenReturn("42", null, "oops");

        assertThat(service.getRemainingStock(3L)).isEqualTo(OptionalInt.of(42));
        assertThat(service.getRemainingStock(3L)).isEmpty();
        assertThat(service.getRemainingStock(3L)).isEmpty();
    }

    @Test
    void soldCountDefaultsToZeroWhenKeyMissing() {
        when(setOps.size("seckill:sold:3")).thenReturn(null, 9L);

        assertThat(service.getSoldCount(3L)).isZero();
        assertThat(service.getSoldCount(3L)).isEqualTo(9L);
    }

    @Test
    void runtimeStateExistsChecksMetaKey() {
        when(redisTemplate.hasKey("seckill:meta:3")).thenReturn(true, false);

        assertThat(service.runtimeStateExists(3L)).isTrue();
        assertThat(service.runtimeStateExists(3L)).isFalse();
    }
}
