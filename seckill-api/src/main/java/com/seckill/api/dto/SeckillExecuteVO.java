package com.seckill.api.dto;

public record SeckillExecuteVO(
        String eventId,
        String state,
        long activityId
) {
}
