package com.seckill.core.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;

public record OrderVO(
        Long id,
        String orderNo,
        Long userId,
        Long activityId,
        BigDecimal amount,
        Integer status,
        LocalDateTime createTime,
        LocalDateTime payTime,
        LocalDateTime updateTime
) {
}
