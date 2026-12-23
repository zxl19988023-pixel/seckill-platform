package com.seckill.core.service;

import com.seckill.common.api.ErrorCode;
import com.seckill.common.constant.SeckillConstants;
import com.seckill.common.event.SeckillOrderEvent;
import com.seckill.common.exception.SeckillException;
import com.seckill.core.config.SeckillProperties;
import com.seckill.core.dto.OrderCreateOutcome;
import com.seckill.core.dto.OrderVO;
import com.seckill.core.dto.SeckillResultVO;
import com.seckill.core.entity.SeckillActivity;
import com.seckill.core.entity.SeckillOrder;
import com.seckill.core.mapper.ActivityMapper;
import com.seckill.core.mapper.OrderMapper;
import com.seckill.core.metrics.SeckillMetrics;
import com.seckill.core.support.TimeUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Order persistence and lifecycle operations shared by API and worker.
 *
 * <p>Order creation is idempotent: the Redis reservation is verified, existing orders are checked,
 * and the database unique key {@code uk_user_activity} is the final arbiter. Cancellation is a
 * conditional DB state transition followed by an idempotent Redis stock release; if Redis is
 * unavailable, the DB remains the source of truth and the reconcile/timeout task retries the
 * release using the same idempotency token.</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderService {

    private final OrderMapper orderMapper;
    private final ActivityMapper activityMapper;
    private final SeckillReservationService reservationService;
    private final SeckillProperties properties;
    private final SeckillMetrics metrics;

    /**
     * Creates the order for a successfully reserved event. Called from the Kafka consumer.
     * Any transient exception is intentionally propagated so that Kafka retries and finally
     * dead-letters the event.
     */
    public OrderCreateOutcome createOrder(SeckillOrderEvent event) {
        if (!reservationService.isReserved(event.activityId(), event.userId())) {
            metrics.recordOrderOutcome(OrderCreateOutcome.SKIPPED_NOT_RESERVED);
            log.warn("Skipping event {}: user {} no longer holds a reservation for activity {}",
                    event.eventId(), event.userId(), event.activityId());
            return OrderCreateOutcome.SKIPPED_NOT_RESERVED;
        }
        SeckillOrder existing = orderMapper.selectByUserAndActivity(event.userId(), event.activityId());
        if (existing != null) {
            metrics.recordOrderOutcome(OrderCreateOutcome.DUPLICATE);
            log.info("Duplicate event {} for user {} activity {} ignored, orderId={}",
                    event.eventId(), event.userId(), event.activityId(), existing.getId());
            return OrderCreateOutcome.DUPLICATE;
        }
        SeckillActivity activity = activityMapper.selectById(event.activityId());
        if (activity == null) {
            throw new IllegalStateException("Activity " + event.activityId() + " not found for event " + event.eventId());
        }
        SeckillOrder order = new SeckillOrder();
        order.setUserId(event.userId());
        order.setActivityId(event.activityId());
        order.setOrderNo(UUID.randomUUID().toString().replace("-", ""));
        order.setAmount(activity.getSeckillPrice());
        order.setStatus(SeckillConstants.ORDER_UNPAID);
        try {
            orderMapper.insert(order);
        } catch (DuplicateKeyException e) {
            metrics.recordOrderOutcome(OrderCreateOutcome.DUPLICATE);
            log.info("Unique constraint blocked duplicate order for user {} activity {}",
                    event.userId(), event.activityId());
            return OrderCreateOutcome.DUPLICATE;
        }
        metrics.recordOrderOutcome(OrderCreateOutcome.CREATED);
        log.info("Order created orderId={} orderNo={} userId={} activityId={} eventId={}",
                order.getId(), order.getOrderNo(), event.userId(), event.activityId(), event.eventId());
        return OrderCreateOutcome.CREATED;
    }

    public SeckillResultVO getResult(long userId, long activityId) {
        SeckillOrder order = orderMapper.selectByUserAndActivity(userId, activityId);
        if (order != null) {
            return SeckillResultVO.created(toVO(order));
        }
        if (reservationService.isReserved(activityId, userId)) {
            return SeckillResultVO.queuing();
        }
        return SeckillResultVO.notReserved();
    }

    public OrderVO getOrderForUser(long orderId, long userId, boolean admin) {
        SeckillOrder order = orderMapper.selectById(orderId);
        if (order == null) {
            throw new SeckillException(ErrorCode.ORDER_NOT_FOUND);
        }
        if (!admin && !Objects.equals(order.getUserId(), userId)) {
            throw new SeckillException(ErrorCode.ORDER_NOT_OWNED);
        }
        return toVO(order);
    }

    /** Simulated payment: atomic UNPAID -> PAID transition; already-paid is idempotent. */
    public OrderVO payOrder(long orderId, long userId) {
        SeckillOrder order = requireOwned(orderId, userId);
        if (order.getStatus() == SeckillConstants.ORDER_PAID) {
            return toVO(order);
        }
        if (order.getStatus() == SeckillConstants.ORDER_CANCELED) {
            throw new SeckillException(ErrorCode.ORDER_STATUS_INVALID);
        }
        int updated = orderMapper.markPaid(orderId, userId);
        SeckillOrder latest = orderMapper.selectById(orderId);
        if (latest == null) {
            throw new SeckillException(ErrorCode.ORDER_NOT_FOUND);
        }
        if (updated == 0 && latest.getStatus() == SeckillConstants.ORDER_UNPAID) {
            throw new SeckillException(ErrorCode.SYSTEM_BUSY, "订单状态更新冲突，请重试");
        }
        if (latest.getStatus() == SeckillConstants.ORDER_CANCELED) {
            throw new SeckillException(ErrorCode.ORDER_STATUS_INVALID);
        }
        return toVO(latest);
    }

    /**
     * User-initiated cancellation. DB transition is conditional; Redis release is idempotent and
     * may be retried by the compensation task if it fails transiently.
     */
    public OrderVO cancelOrder(long orderId, long userId) {
        SeckillOrder order = requireOwned(orderId, userId);
        if (order.getStatus() == SeckillConstants.ORDER_CANCELED) {
            releaseCanceledOrder(order);
            return toVO(order);
        }
        if (order.getStatus() == SeckillConstants.ORDER_PAID) {
            throw new SeckillException(ErrorCode.ORDER_STATUS_INVALID);
        }
        int updated = orderMapper.markCanceledByUser(orderId, userId);
        SeckillOrder latest = orderMapper.selectById(orderId);
        if (latest == null) {
            throw new SeckillException(ErrorCode.ORDER_NOT_FOUND);
        }
        if (updated == 0) {
            if (latest.getStatus() == SeckillConstants.ORDER_CANCELED) {
                releaseCanceledOrder(latest);
                return toVO(latest);
            }
            if (latest.getStatus() == SeckillConstants.ORDER_PAID) {
                throw new SeckillException(ErrorCode.ORDER_STATUS_INVALID);
            }
            throw new SeckillException(ErrorCode.SYSTEM_BUSY, "订单状态更新冲突，请重试");
        }
        releaseCanceledOrder(latest);
        metrics.recordOrderCanceled("user");
        return toVO(latest);
    }

    /**
     * System timeout cancellation used by the scheduled task. Returns true only when this call
     * performed the UNPAID -> CANCELED transition.
     */
    public boolean cancelExpiredOrder(SeckillOrder expired) {
        if (expired.getStatus() != SeckillConstants.ORDER_UNPAID) {
            return false;
        }
        int updated = orderMapper.markCanceledBySystem(expired.getId());
        if (updated != 1) {
            return false;
        }
        expired.setStatus(SeckillConstants.ORDER_CANCELED);
        releaseCanceledOrder(expired);
        metrics.recordOrderCanceled("timeout");
        return true;
    }

    /**
     * Retries the Redis release for an already-canceled order. Safe to call repeatedly: the
     * released-marker set in Redis makes the Lua script idempotent.
     */
    public boolean compensateCanceledOrder(SeckillOrder order) {
        if (order.getStatus() != SeckillConstants.ORDER_CANCELED) {
            return false;
        }
        return releaseCanceledOrder(order);
    }

    /**
     * Dead-letter compensation for an event that could never be turned into an order.
     * Removes the buyer from the sold set so the user may retry, and returns stock to the pool.
     * If an order exists in the DB (e.g. commit succeeded but acknowledgement failed), nothing
     * is rolled back.
     */
    public boolean releaseReservationForDeadEvent(SeckillOrderEvent event) {
        SeckillOrder existing = orderMapper.selectByUserAndActivity(event.userId(), event.activityId());
        if (existing != null) {
            metrics.recordDltProcessed("skipped_order_exists");
            log.warn("Dead event {} ignored: order {} already exists", event.eventId(), existing.getId());
            return false;
        }
        SeckillActivity activity = activityMapper.selectById(event.activityId());
        if (activity == null) {
            metrics.recordDltProcessed("failed_activity_missing");
            log.error("Cannot roll back dead event {}: activity {} missing", event.eventId(), event.activityId());
            return false;
        }
        long expireAt = TimeUtils.runtimeExpireAt(activity.getEndTime(), properties.getReservationGraceDays());
        try {
            int code = reservationService.rollback(
                    event.activityId(), "event:" + event.eventId(), event.userId(), true, expireAt);
            if (code == SeckillConstants.ROLLBACK_RUNTIME_STATE_MISSING) {
                metrics.recordDltProcessed("failed_runtime_missing");
                log.error("Dead event {} not rolled back: Redis runtime state missing for activity {}",
                        event.eventId(), event.activityId());
                return false;
            }
            metrics.recordDltProcessed(code == SeckillConstants.ROLLBACK_RELEASED ? "rolled_back" : "already_processed");
            log.warn("Dead event {} compensated, activityId={} userId={} code={}",
                    event.eventId(), event.activityId(), event.userId(), code);
            return code == SeckillConstants.ROLLBACK_RELEASED;
        } catch (RuntimeException e) {
            metrics.recordDltProcessed("failed_exception");
            log.error("Dead event {} rollback failed, will retry", event.eventId(), e);
            throw e;
        }
    }

    public List<SeckillOrder> listExpiredUnpaidOrders(int limit) {
        LocalDateTime deadline = LocalDateTime.now().minusMinutes(properties.getOrder().getPaymentTimeoutMinutes());
        return orderMapper.selectExpiredUnpaid(deadline, limit);
    }

    public List<SeckillOrder> listRecentlyCanceledOrders(int limit) {
        LocalDateTime since = LocalDateTime.now().minusHours(properties.getOrder().getReconcileLookbackHours());
        return orderMapper.selectRecentlyCanceled(since, limit);
    }

    public long countActiveOrders(long activityId) {
        return orderMapper.countActiveByActivity(activityId);
    }

    private SeckillOrder requireOwned(long orderId, long userId) {
        SeckillOrder order = orderMapper.selectById(orderId);
        if (order == null) {
            throw new SeckillException(ErrorCode.ORDER_NOT_FOUND);
        }
        if (!Objects.equals(order.getUserId(), userId)) {
            throw new SeckillException(ErrorCode.ORDER_NOT_OWNED);
        }
        return order;
    }

    /**
     * Releases stock for a canceled order. The buyer stays in the sold set (one order per user per
     * activity, cancellation does not re-enable buying). Failures are logged and left for the
     * compensation task; the caller never fails the already-committed cancellation.
     */
    private boolean releaseCanceledOrder(SeckillOrder order) {
        try {
            SeckillActivity activity = activityMapper.selectById(order.getActivityId());
            if (activity == null) {
                metrics.recordCancelRollbackFailed();
                log.error("Cannot release stock for canceled order {}: activity {} missing",
                        order.getId(), order.getActivityId());
                return false;
            }
            long expireAt = TimeUtils.runtimeExpireAt(activity.getEndTime(), properties.getReservationGraceDays());
            int code = reservationService.rollback(
                    order.getActivityId(), "order:" + order.getId(), order.getUserId(), false, expireAt);
            if (code == SeckillConstants.ROLLBACK_RUNTIME_STATE_MISSING) {
                metrics.recordCancelRollbackFailed();
                log.error("Canceled order {} stock release skipped: Redis runtime state missing for activity {}",
                        order.getId(), order.getActivityId());
                return false;
            }
            if (code == SeckillConstants.ROLLBACK_RELEASED) {
                log.info("Stock released for canceled order {} activityId={}", order.getId(), order.getActivityId());
            }
            return true;
        } catch (RuntimeException e) {
            metrics.recordCancelRollbackFailed();
            log.error("Failed to release stock for canceled order {}, will retry via compensation",
                    order.getId(), e);
            return false;
        }
    }

    static OrderVO toVO(SeckillOrder order) {
        return new OrderVO(
                order.getId(),
                order.getOrderNo(),
                order.getUserId(),
                order.getActivityId(),
                order.getAmount(),
                order.getStatus(),
                order.getCreateTime(),
                order.getPayTime(),
                order.getUpdateTime());
    }
}
