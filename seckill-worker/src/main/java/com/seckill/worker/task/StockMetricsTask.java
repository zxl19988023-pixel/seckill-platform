package com.seckill.worker.task;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.seckill.common.constant.SeckillConstants;
import com.seckill.core.entity.SeckillActivity;
import com.seckill.core.mapper.ActivityMapper;
import com.seckill.core.metrics.SeckillMetrics;
import com.seckill.core.service.SeckillReservationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.OptionalInt;

/**
 * Refreshes the per-activity remaining-stock Prometheus gauge from Redis.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StockMetricsTask {

    private final ActivityMapper activityMapper;
    private final SeckillReservationService reservationService;
    private final SeckillMetrics metrics;

    @Scheduled(fixedDelayString = "${seckill.order.stock-metrics-interval-ms:10000}",
            initialDelayString = "${seckill.order.stock-metrics-initial-delay-ms:5000}")
    public void updateStockGauges() {
        try {
            for (SeckillActivity activity : activityMapper.selectList(
                    Wrappers.<SeckillActivity>lambdaQuery().eq(SeckillActivity::getStatus, SeckillConstants.ACTIVITY_PREHEATED))) {
                OptionalInt remaining = reservationService.getRemainingStock(activity.getId());
                if (remaining.isPresent()) {
                    metrics.updateStockRemaining(activity.getId(), remaining.getAsInt());
                }
            }
        } catch (RuntimeException e) {
            log.warn("Failed to refresh stock gauges: {}", e.toString());
        }
    }
}
