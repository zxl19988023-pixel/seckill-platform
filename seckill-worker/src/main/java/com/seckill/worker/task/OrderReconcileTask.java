package com.seckill.worker.task;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.seckill.common.constant.RedisKeys;
import com.seckill.common.constant.SeckillConstants;
import com.seckill.core.config.SeckillProperties;
import com.seckill.core.entity.SeckillActivity;
import com.seckill.core.entity.SeckillOrder;
import com.seckill.core.mapper.ActivityMapper;
import com.seckill.core.mapper.OrderMapper;
import com.seckill.core.metrics.SeckillMetrics;
import com.seckill.core.service.OrderService;
import com.seckill.core.service.SeckillReservationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.OptionalInt;
import java.util.concurrent.TimeUnit;

/**
 * Periodic compensation and consistency audit:
 * <ol>
 *   <li>Retries Redis release for recently canceled orders whose immediate release failed;</li>
 *   <li>Checks invariants for preheated activities:
 *     <ul>
 *       <li>remaining stock + active (unpaid/paid) orders must never exceed initial stock;</li>
 *       <li>sold-set size must be at least active + canceled orders (canceled buyers stay in sold);</li>
 *       <li>after the activity ended and the Redis Stream is drained, remaining + active must
 *           equal initial stock.</li>
 *     </ul>
 * </li>
 * </ol>
 * The audit only reports and exposes metrics; it never overwrites stock automatically, because
 * blind correction during partial failures can turn a visible inconsistency into an oversell.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderReconcileTask {

    private final RedissonClient redissonClient;
    private final OrderService orderService;
    private final SeckillReservationService reservationService;
    private final ActivityMapper activityMapper;
    private final OrderMapper orderMapper;
    private final StringRedisTemplate redisTemplate;
    private final SeckillMetrics metrics;
    private final SeckillProperties properties;

    @Scheduled(fixedDelayString = "${seckill.order.reconcile-interval-ms:60000}",
            initialDelayString = "${seckill.order.reconcile-initial-delay-ms:30000}")
    public void reconcile() {
        RLock lock = redissonClient.getLock(RedisKeys.reconcileLock());
        boolean locked = false;
        try {
            locked = lock.tryLock(0, 120, TimeUnit.SECONDS);
            if (!locked) {
                return;
            }
            retryCanceledOrderReleases();
            auditActiveActivities();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            log.error("Reconcile task failed", e);
        } finally {
            if (locked && lock.isHeldByCurrentThread()) {
                try {
                    lock.unlock();
                } catch (RuntimeException e) {
                    log.warn("Failed to unlock reconcile task lock: {}", e.toString());
                }
            }
        }
    }

    private void retryCanceledOrderReleases() {
        List<SeckillOrder> canceled = orderService.listRecentlyCanceledOrders(
                properties.getOrder().getReconcileCancelBatchSize());
        int failures = 0;
        for (SeckillOrder order : canceled) {
            try {
                if (!orderService.compensateCanceledOrder(order)) {
                    failures++;
                }
            } catch (RuntimeException e) {
                failures++;
                log.error("Compensation failed for canceled order {}", order.getId(), e);
            }
        }
        if (failures > 0) {
            log.warn("Reconcile: {} of {} canceled orders still have unreleased stock", failures, canceled.size());
        }
    }

    private void auditActiveActivities() {
        List<SeckillActivity> activities = activityMapper.selectList(
                Wrappers.<SeckillActivity>lambdaQuery().eq(SeckillActivity::getStatus, SeckillConstants.ACTIVITY_PREHEATED));
        if (activities.isEmpty()) {
            metrics.updateConsistencyMismatches(0);
            return;
        }
        boolean pipelineDrained = isPipelineDrained();
        LocalDateTime now = LocalDateTime.now();
        long mismatches = 0;
        for (SeckillActivity activity : activities) {
            long id = activity.getId();
            int initial = activity.getStockCount();
            OptionalInt remainingOpt = reservationService.getRemainingStock(id);
            if (remainingOpt.isEmpty()) {
                mismatches++;
                log.error("Consistency violation: activity {} preheated but Redis stock key is missing", id);
                continue;
            }
            int remaining = remainingOpt.getAsInt();
            long sold = reservationService.getSoldCount(id);
            long active = orderMapper.countActiveByActivity(id);
            long canceled = orderMapper.countByActivityAndStatus(id, SeckillConstants.ORDER_CANCELED);
            metrics.updateStockRemaining(id, remaining);

            boolean violation = false;
            if ((long) remaining + active > initial) {
                violation = true;
                log.error("Consistency violation: activity {} remaining({}) + active({}) > initial({})",
                        id, remaining, active, initial);
            }
            if (sold < active + canceled) {
                violation = true;
                log.error("Consistency violation: activity {} soldSet({}) < active({}) + canceled({})",
                        id, sold, active, canceled);
            }
            boolean ended = activity.getStatus() == SeckillConstants.ACTIVITY_ENDED
                    || !now.isBefore(activity.getEndTime());
            if (ended && pipelineDrained && (long) remaining + active != initial) {
                violation = true;
                log.error("Post-sale consistency violation: activity {} remaining({}) + active({}) != initial({})",
                        id, remaining, active, initial);
            }
            if (violation) {
                mismatches++;
            }
        }
        metrics.updateConsistencyMismatches(mismatches);
    }

    private boolean isPipelineDrained() {
        try {
            StreamOperations<String, Object, Object> streamOps = redisTemplate.opsForStream();
            String streamKey = properties.getStream().getKey();
            String group = properties.getStream().getGroup();
            Long length = streamOps.size(streamKey);
            PendingMessagesSummary summary = streamOps.pending(streamKey, group);
            long pending = summary == null ? 0 : summary.getTotalPendingMessages();
            return (length == null || length == 0) && pending == 0;
        } catch (RuntimeException e) {
            log.debug("Could not determine pipeline drain state: {}", e.toString());
            return false;
        }
    }
}
