package com.seckill.api.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record SeckillExecuteRequest(
        @NotNull @Positive Long activityId
) {
}
