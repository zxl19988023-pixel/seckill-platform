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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderServiceTest {

    @Mock
    private OrderMapper orderMapper;
    @Mock
    private ActivityMapper activityMapper;
    @Mock
    private SeckillReservationService reservationService;
    @Mock
    private SeckillMetrics metrics;

    private SeckillProperties properties;
    private OrderService orderService;

    @BeforeEach
    void setUp() {
        properties = new SeckillProperties();
        orderService = new OrderService(orderMapper, activityMapper, reservationService, properties, metrics);
    }

    @Test
    void createOrderPersistsUnpaidOrderForReservedUser() {
        SeckillOrderEvent event = new SeckillOrderEvent("evt-1", 7L, 3L, System.currentTimeMillis());
        when(reservationService.isReserved(3L, 7L)).thenReturn(true);
        when(orderMapper.selectByUserAndActivity(7L, 3L)).thenReturn(null);
        when(activityMapper.selectById(3L)).thenReturn(activity());
        when(orderMapper.insert(any(SeckillOrder.class))).thenAnswer(inv -> {
            SeckillOrder order = inv.getArgument(0);
            order.setId(100L);
            return 1;
        });

        OrderCreateOutcome outcome = orderService.createOrder(event);

        assertThat(outcome).isEqualTo(OrderCreateOutcome.CREATED);
        verify(orderMapper).insert(org.mockito.ArgumentMatchers.argThat(order ->
                order.getUserId().equals(7L)
                        && order.getActivityId().equals(3L)
                        && order.getStatus() == SeckillConstants.ORDER_UNPAID
                        && order.getAmount().compareTo(new BigDecimal("4999.00")) == 0
                        && order.getOrderNo() != null && order.getOrderNo().length() == 32));
        verify(metrics).recordOrderOutcome(OrderCreateOutcome.CREATED);
    }

    @Test
    void createOrderSkipsWhenReservationNoLongerExists() {
        SeckillOrderEvent event = new SeckillOrderEvent("evt-1", 7L, 3L, System.currentTimeMillis());
        when(reservationService.isReserved(3L, 7L)).thenReturn(false);

        OrderCreateOutcome outcome = orderService.createOrder(event);

        assertThat(outcome).isEqualTo(OrderCreateOutcome.SKIPPED_NOT_RESERVED);
        verify(orderMapper, never()).insert(any(SeckillOrder.class));
        verify(metrics).recordOrderOutcome(OrderCreateOutcome.SKIPPED_NOT_RESERVED);
    }

    @Test
    void createOrderIsIdempotentWhenOrderAlreadyExists() {
        SeckillOrderEvent event = new SeckillOrderEvent("evt-1", 7L, 3L, System.currentTimeMillis());
        when(reservationService.isReserved(3L, 7L)).thenReturn(true);
        when(orderMapper.selectByUserAndActivity(7L, 3L)).thenReturn(order(55L, 7L, 3L, SeckillConstants.ORDER_UNPAID));

        OrderCreateOutcome outcome = orderService.createOrder(event);

        assertThat(outcome).isEqualTo(OrderCreateOutcome.DUPLICATE);
        verify(orderMapper, never()).insert(any(SeckillOrder.class));
    }

    @Test
    void createOrderHandlesUniqueKeyRaceAsDuplicate() {
        SeckillOrderEvent event = new SeckillOrderEvent("evt-1", 7L, 3L, System.currentTimeMillis());
        when(reservationService.isReserved(3L, 7L)).thenReturn(true);
        when(orderMapper.selectByUserAndActivity(7L, 3L)).thenReturn(null);
        when(activityMapper.selectById(3L)).thenReturn(activity());
        when(orderMapper.insert(any(SeckillOrder.class))).thenThrow(new DuplicateKeyException("dup"));

        OrderCreateOutcome outcome = orderService.createOrder(event);

        assertThat(outcome).isEqualTo(OrderCreateOutcome.DUPLICATE);
    }

    @Test
    void createOrderPropagatesTransientDatabaseFailures() {
        SeckillOrderEvent event = new SeckillOrderEvent("evt-1", 7L, 3L, System.currentTimeMillis());
        when(reservationService.isReserved(3L, 7L)).thenReturn(true);
        when(orderMapper.selectByUserAndActivity(7L, 3L)).thenReturn(null);
        when(activityMapper.selectById(3L)).thenReturn(activity());
        when(orderMapper.insert(any(SeckillOrder.class)))
                .thenThrow(new DataAccessResourceFailureException("db down"));

        assertThatThrownBy(() -> orderService.createOrder(event))
                .isInstanceOf(DataAccessResourceFailureException.class);
        verify(metrics, never()).recordOrderOutcome(any());
    }

    @Test
    void getResultReportsCreatedQueuingOrNotReserved() {
        when(orderMapper.selectByUserAndActivity(7L, 3L))
                .thenReturn(order(55L, 7L, 3L, SeckillConstants.ORDER_UNPAID))
                .thenReturn(null)
                .thenReturn(null);
        when(reservationService.isReserved(3L, 7L)).thenReturn(true, false);

        SeckillResultVO created = orderService.getResult(7L, 3L);
        assertThat(created.state()).isEqualTo(SeckillResultVO.ORDER_CREATED);
        assertThat(created.order().id()).isEqualTo(55L);

        SeckillResultVO queuing = orderService.getResult(7L, 3L);
        assertThat(queuing.state()).isEqualTo(SeckillResultVO.QUEUING);
        assertThat(queuing.order()).isNull();

        SeckillResultVO none = orderService.getResult(7L, 3L);
        assertThat(none.state()).isEqualTo(SeckillResultVO.NOT_RESERVED);
    }

    @Test
    void getOrderEnforcesOwnershipUnlessAdmin() {
        when(orderMapper.selectById(55L)).thenReturn(order(55L, 7L, 3L, SeckillConstants.ORDER_PAID));
        when(orderMapper.selectById(99L)).thenReturn(null);

        assertThat(orderService.getOrderForUser(55L, 7L, false).id()).isEqualTo(55L);
        assertThat(orderService.getOrderForUser(55L, 8L, true).id()).isEqualTo(55L);

        assertThatThrownBy(() -> orderService.getOrderForUser(55L, 8L, false))
                .isInstanceOf(SeckillException.class)
                .extracting(e -> ((SeckillException) e).getErrorCode())
                .isEqualTo(ErrorCode.ORDER_NOT_OWNED);
        assertThatThrownBy(() -> orderService.getOrderForUser(99L, 7L, false))
                .isInstanceOf(SeckillException.class)
                .extracting(e -> ((SeckillException) e).getErrorCode())
                .isEqualTo(ErrorCode.ORDER_NOT_FOUND);
    }

    @Test
    void payOrderTransitionsUnpaidToPaid() {
        SeckillOrder unpaid = order(55L, 7L, 3L, SeckillConstants.ORDER_UNPAID);
        SeckillOrder paid = order(55L, 7L, 3L, SeckillConstants.ORDER_PAID);
        when(orderMapper.selectById(55L)).thenReturn(unpaid, paid);
        when(orderMapper.markPaid(55L, 7L)).thenReturn(1);

        OrderVO vo = orderService.payOrder(55L, 7L);

        assertThat(vo.status()).isEqualTo(SeckillConstants.ORDER_PAID);
    }

    @Test
    void payOrderIsIdempotentForAlreadyPaidOrder() {
        when(orderMapper.selectById(55L)).thenReturn(order(55L, 7L, 3L, SeckillConstants.ORDER_PAID));

        OrderVO vo = orderService.payOrder(55L, 7L);

        assertThat(vo.status()).isEqualTo(SeckillConstants.ORDER_PAID);
        verify(orderMapper, never()).markPaid(anyLong(), anyLong());
    }

    @Test
    void payOrderRejectsCanceledOrderAndHandlesConcurrentCancellation() {
        when(orderMapper.selectById(55L))
                .thenReturn(order(55L, 7L, 3L, SeckillConstants.ORDER_CANCELED))
                .thenReturn(order(55L, 7L, 3L, SeckillConstants.ORDER_UNPAID),
                        order(55L, 7L, 3L, SeckillConstants.ORDER_CANCELED));
        when(orderMapper.markPaid(55L, 7L)).thenReturn(0);

        assertThatThrownBy(() -> orderService.payOrder(55L, 7L))
                .isInstanceOf(SeckillException.class)
                .extracting(e -> ((SeckillException) e).getErrorCode())
                .isEqualTo(ErrorCode.ORDER_STATUS_INVALID);
        assertThatThrownBy(() -> orderService.payOrder(55L, 7L))
                .isInstanceOf(SeckillException.class)
                .extracting(e -> ((SeckillException) e).getErrorCode())
                .isEqualTo(ErrorCode.ORDER_STATUS_INVALID);
    }

    @Test
    void payOrderReportsBusyWhenTransitionLosesWithoutStatusChange() {
        when(orderMapper.selectById(55L))
                .thenReturn(order(55L, 7L, 3L, SeckillConstants.ORDER_UNPAID),
                        order(55L, 7L, 3L, SeckillConstants.ORDER_UNPAID));
        when(orderMapper.markPaid(55L, 7L)).thenReturn(0);

        assertThatThrownBy(() -> orderService.payOrder(55L, 7L))
                .isInstanceOf(SeckillException.class)
                .extracting(e -> ((SeckillException) e).getErrorCode())
                .isEqualTo(ErrorCode.SYSTEM_BUSY);
    }

    @Test
    void cancelOrderReleasesStockWhileKeepingBuyerInSoldSet() {
        SeckillOrder unpaid = order(55L, 7L, 3L, SeckillConstants.ORDER_UNPAID);
        SeckillOrder canceled = order(55L, 7L, 3L, SeckillConstants.ORDER_CANCELED);
        when(orderMapper.selectById(55L)).thenReturn(unpaid, canceled);
        when(orderMapper.markCanceledByUser(55L, 7L)).thenReturn(1);
        when(activityMapper.selectById(3L)).thenReturn(activity());
        when(reservationService.rollback(eq(3L), eq("order:55"), eq(7L), eq(false), anyLong())).thenReturn(1);

        OrderVO vo = orderService.cancelOrder(55L, 7L);

        assertThat(vo.status()).isEqualTo(SeckillConstants.ORDER_CANCELED);
        verify(reservationService).rollback(eq(3L), eq("order:55"), eq(7L), eq(false), anyLong());
        verify(metrics).recordOrderCanceled("user");
    }

    @Test
    void cancelOrderRejectsPaidOrder() {
        when(orderMapper.selectById(55L)).thenReturn(order(55L, 7L, 3L, SeckillConstants.ORDER_PAID));

        assertThatThrownBy(() -> orderService.cancelOrder(55L, 7L))
                .isInstanceOf(SeckillException.class)
                .extracting(e -> ((SeckillException) e).getErrorCode())
                .isEqualTo(ErrorCode.ORDER_STATUS_INVALID);
        verify(orderMapper, never()).markCanceledByUser(anyLong(), anyLong());
        verify(reservationService, never()).rollback(anyLong(), anyString(), anyLong(), anyBoolean(), anyLong());
    }

    @Test
    void cancelOrderSucceedsEvenWhenRedisReleaseFails() {
        SeckillOrder unpaid = order(55L, 7L, 3L, SeckillConstants.ORDER_UNPAID);
        SeckillOrder canceled = order(55L, 7L, 3L, SeckillConstants.ORDER_CANCELED);
        when(orderMapper.selectById(55L)).thenReturn(unpaid, canceled);
        when(orderMapper.markCanceledByUser(55L, 7L)).thenReturn(1);
        when(activityMapper.selectById(3L)).thenReturn(activity());
        when(reservationService.rollback(eq(3L), eq("order:55"), eq(7L), eq(false), anyLong()))
                .thenThrow(new IllegalStateException("redis down"));

        OrderVO vo = orderService.cancelOrder(55L, 7L);

        assertThat(vo.status()).isEqualTo(SeckillConstants.ORDER_CANCELED);
        verify(metrics).recordCancelRollbackFailed();
    }

    @Test
    void cancelOrderTreatsAlreadyCanceledAsIdempotentAndRetriesRelease() {
        when(orderMapper.selectById(55L)).thenReturn(order(55L, 7L, 3L, SeckillConstants.ORDER_CANCELED));
        when(activityMapper.selectById(3L)).thenReturn(activity());
        when(reservationService.rollback(eq(3L), eq("order:55"), eq(7L), eq(false), anyLong())).thenReturn(0);

        OrderVO vo = orderService.cancelOrder(55L, 7L);

        assertThat(vo.status()).isEqualTo(SeckillConstants.ORDER_CANCELED);
        verify(orderMapper, never()).markCanceledByUser(anyLong(), anyLong());
        verify(reservationService).rollback(eq(3L), eq("order:55"), eq(7L), eq(false), anyLong());
    }

    @Test
    void cancelExpiredOrderOnlyTransitionsOnce() {
        SeckillOrder expired = order(55L, 7L, 3L, SeckillConstants.ORDER_UNPAID);
        when(orderMapper.markCanceledBySystem(55L)).thenReturn(1);
        when(activityMapper.selectById(3L)).thenReturn(activity());
        when(reservationService.rollback(eq(3L), eq("order:55"), eq(7L), eq(false), anyLong())).thenReturn(1);

        assertThat(orderService.cancelExpiredOrder(expired)).isTrue();
        assertThat(expired.getStatus()).isEqualTo(SeckillConstants.ORDER_CANCELED);
        verify(metrics).recordOrderCanceled("timeout");
    }

    @Test
    void cancelExpiredOrderDoesNothingWhenAnotherNodeWonTheRace() {
        SeckillOrder expired = order(55L, 7L, 3L, SeckillConstants.ORDER_UNPAID);
        when(orderMapper.markCanceledBySystem(55L)).thenReturn(0);

        assertThat(orderService.cancelExpiredOrder(expired)).isFalse();
        verify(reservationService, never()).rollback(anyLong(), anyString(), anyLong(), anyBoolean(), anyLong());
        verify(metrics, never()).recordOrderCanceled(anyString());
    }

    @Test
    void compensateCanceledOrderRetriesReleaseOnlyForCanceledOrders() {
        SeckillOrder canceled = order(55L, 7L, 3L, SeckillConstants.ORDER_CANCELED);
        when(activityMapper.selectById(3L)).thenReturn(activity());
        when(reservationService.rollback(eq(3L), eq("order:55"), eq(7L), eq(false), anyLong())).thenReturn(1);

        assertThat(orderService.compensateCanceledOrder(canceled)).isTrue();
        assertThat(orderService.compensateCanceledOrder(order(56L, 7L, 3L, SeckillConstants.ORDER_PAID))).isFalse();
    }

    @Test
    void deadEventRollbackRemovesBuyerFromSoldSetSoUserMayRetry() {
        SeckillOrderEvent event = new SeckillOrderEvent("evt-9", 7L, 3L, System.currentTimeMillis());
        when(orderMapper.selectByUserAndActivity(7L, 3L)).thenReturn(null);
        when(activityMapper.selectById(3L)).thenReturn(activity());
        when(reservationService.rollback(eq(3L), eq("event:evt-9"), eq(7L), eq(true), anyLong())).thenReturn(1);

        boolean rolledBack = orderService.releaseReservationForDeadEvent(event);

        assertThat(rolledBack).isTrue();
        verify(metrics).recordDltProcessed("rolled_back");
    }

    @Test
    void deadEventRollbackIsSkippedWhenOrderAlreadyExists() {
        SeckillOrderEvent event = new SeckillOrderEvent("evt-9", 7L, 3L, System.currentTimeMillis());
        when(orderMapper.selectByUserAndActivity(7L, 3L)).thenReturn(order(55L, 7L, 3L, SeckillConstants.ORDER_UNPAID));

        boolean rolledBack = orderService.releaseReservationForDeadEvent(event);

        assertThat(rolledBack).isFalse();
        verify(reservationService, never()).rollback(anyLong(), anyString(), anyLong(), anyBoolean(), anyLong());
        verify(metrics).recordDltProcessed("skipped_order_exists");
    }

    @Test
    void deadEventRollbackReportsMissingRuntimeStateAndPropagatesExceptions() {
        SeckillOrderEvent event = new SeckillOrderEvent("evt-9", 7L, 3L, System.currentTimeMillis());
        when(orderMapper.selectByUserAndActivity(7L, 3L)).thenReturn(null);
        when(activityMapper.selectById(3L)).thenReturn(activity());
        when(reservationService.rollback(eq(3L), eq("event:evt-9"), eq(7L), eq(true), anyLong()))
                .thenReturn(-1, 0);
        when(reservationService.rollback(eq(3L), eq("event:evt-8"), eq(7L), eq(true), anyLong()))
                .thenThrow(new IllegalStateException("redis down"));

        assertThat(orderService.releaseReservationForDeadEvent(event)).isFalse();
        verify(metrics).recordDltProcessed("failed_runtime_missing");

        SeckillOrderEvent duplicateProcessed = new SeckillOrderEvent("evt-9", 7L, 3L, System.currentTimeMillis());
        assertThat(orderService.releaseReservationForDeadEvent(duplicateProcessed)).isFalse();
        verify(metrics).recordDltProcessed("already_processed");

        SeckillOrderEvent failing = new SeckillOrderEvent("evt-8", 7L, 3L, System.currentTimeMillis());
        assertThatThrownBy(() -> orderService.releaseReservationForDeadEvent(failing))
                .isInstanceOf(IllegalStateException.class);
        verify(metrics).recordDltProcessed("failed_exception");
    }

    private static SeckillActivity activity() {
        SeckillActivity activity = new SeckillActivity();
        activity.setId(3L);
        activity.setGoodsId(1L);
        activity.setSeckillPrice(new BigDecimal("4999.00"));
        activity.setStockCount(10);
        activity.setStartTime(LocalDateTime.now().minusHours(1));
        activity.setEndTime(LocalDateTime.now().plusHours(1));
        activity.setStatus(SeckillConstants.ACTIVITY_PREHEATED);
        return activity;
    }

    private static SeckillOrder order(long id, long userId, long activityId, int status) {
        SeckillOrder order = new SeckillOrder();
        order.setId(id);
        order.setUserId(userId);
        order.setActivityId(activityId);
        order.setOrderNo("order-no-" + id);
        order.setAmount(new BigDecimal("4999.00"));
        order.setStatus(status);
        order.setCreateTime(LocalDateTime.now());
        order.setUpdateTime(LocalDateTime.now());
        return order;
    }
}
