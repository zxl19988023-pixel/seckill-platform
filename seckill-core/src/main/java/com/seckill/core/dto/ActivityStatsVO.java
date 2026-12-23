package com.seckill.core.dto;

import java.time.LocalDateTime;

public record ActivityStatsVO(
        Long activityId,
        Integer initialStock,
        Long remainingStock,
        Long soldSetSize,
        long unpaidOrders,
        long paidOrders,
        long canceledOrders,
        long activeOrders,
        long totalOrders,
        boolean consistent,
        String phase,
        LocalDateTime startTime,
        LocalDateTime endTime
) {
}
