package com.seckill.api.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Activity creation payload. Times are ISO local date-times in server timezone (Asia/Shanghai),
 * e.g. {@code 2026-12-23T20:00:00}.
 */
public record CreateActivityRequest(
        @NotNull @Positive Long goodsId,
        @NotNull @DecimalMin("0.01") @Digits(integer = 8, fraction = 2) BigDecimal seckillPrice,
        @NotNull @Min(1) @Max(10_000_000) Integer stockCount,
        @NotNull @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss") LocalDateTime startTime,
        @NotNull @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss") LocalDateTime endTime
) {
}
