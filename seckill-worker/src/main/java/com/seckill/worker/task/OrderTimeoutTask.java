package com.seckill.worker.task;

import com.seckill.common.constant.RedisKeys;
import com.seckill.core.config.SeckillProperties;
import com.seckill.core.entity.SeckillOrder;
import com.seckill.core.service.OrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Cancels unpaid orders after the configured payment timeout. A Redisson lock prevents
 * duplicate scanning across worker instances; the actual state transition is a conditional DB
 * update so even duplicate execution cannot double-cancel or double-release stock.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderTimeoutTask {

    private final RedissonClient redissonClient;
    private final OrderService orderService;
    private final SeckillProperties properties;

    @Scheduled(fixedDelayString = "${seckill.order.timeout-scan-interval-ms:30000}",
            initialDelayString = "${seckill.order.timeout-initial-delay-ms:15000}")
    public void cancelExpiredOrders() {
        RLock lock = redissonClient.getLock(RedisKeys.orderTimeoutLock());
        boolean locked = false;
        try {
            locked = lock.tryLock(0, 60, TimeUnit.SECONDS);
            if (!locked) {
                return;
            }
            List<SeckillOrder> expired = orderService.listExpiredUnpaidOrders(
                    properties.getOrder().getTimeoutBatchSize());
            int canceled = 0;
            for (SeckillOrder order : expired) {
                try {
                    if (orderService.cancelExpiredOrder(order)) {
                        canceled++;
                    }
                } catch (RuntimeException e) {
                    log.error("Failed to cancel expired order {}", order.getId(), e);
                }
            }
            if (canceled > 0) {
                log.info("Timeout task canceled {} unpaid orders", canceled);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            log.error("Order timeout task failed", e);
        } finally {
            if (locked && lock.isHeldByCurrentThread()) {
                try {
                    lock.unlock();
                } catch (RuntimeException e) {
                    log.warn("Failed to unlock timeout task lock: {}", e.toString());
                }
            }
        }
    }
}
