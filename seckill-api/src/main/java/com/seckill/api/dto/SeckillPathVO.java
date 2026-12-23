package com.seckill.api.dto;

import java.time.LocalDateTime;

public record SeckillPathVO(
        long activityId,
        String path,
        int expiresInSeconds,
        LocalDateTime serverTime
) {
}
