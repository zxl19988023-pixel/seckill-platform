package com.seckill.core.service;

import com.seckill.common.api.ErrorCode;
import com.seckill.common.constant.SeckillConstants;
import com.seckill.common.exception.SeckillException;
import com.seckill.core.config.SeckillProperties;
import com.seckill.core.dto.ActivityStatsVO;
import com.seckill.core.dto.ActivityVO;
import com.seckill.core.entity.Goods;
import com.seckill.core.entity.SeckillActivity;
import com.seckill.core.mapper.ActivityMapper;
import com.seckill.core.mapper.GoodsMapper;
import com.seckill.core.mapper.OrderMapper;
import com.seckill.core.metrics.SeckillMetrics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.OptionalInt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ActivityServiceTest {

    @Mock
    private ActivityMapper activityMapper;
    @Mock
    private GoodsMapper goodsMapper;
    @Mock
    private OrderMapper orderMapper;
    @Mock
    private SeckillReservationService reservationService;
    @Mock
    private SeckillMetrics metrics;

    private SeckillProperties properties;
    private ActivityService activityService;

    @BeforeEach
    void setUp() {
        properties = new SeckillProperties();
        activityService = new ActivityService(activityMapper, goodsMapper, orderMapper,
                reservationService, metrics, properties);
    }

    @Test
    void preheatTransitionsDraftAndInitializesRedis() {
        SeckillActivity activity = activity(1L, SeckillConstants.ACTIVITY_DRAFT, -60, 60, 10);
        when(activityMapper.selectById(1L)).thenReturn(activity);
        when(activityMapper.markPreheated(1L)).thenAnswer(inv -> {
            activity.setStatus(SeckillConstants.ACTIVITY_PREHEATED);
            return 1;
        });
        when(goodsMapper.selectById(activity.getGoodsId())).thenReturn(goods());
        when(reservationService.preheat(eq(1L), eq(10), anyLong(), anyLong(), anyLong())).thenReturn(true);

        ActivityVO vo = activityService.preheat(1L);

        assertThat(vo.status()).isEqualTo(SeckillConstants.ACTIVITY_PREHEATED);
        assertThat(vo.ready()).isTrue();
        verify(reservationService).preheat(eq(1L), eq(10), anyLong(), anyLong(), anyLong());
        verify(metrics).updateStockRemaining(1L, 10);
        verify(activityMapper, never()).revertPreheated(anyLong());
    }

    @Test
    void preheatKeepsPreheatedStateWhenRedisAlreadyHoldsLiveReservations() {
        SeckillActivity activity = activity(1L, SeckillConstants.ACTIVITY_DRAFT, -60, 60, 10);
        when(activityMapper.selectById(1L)).thenReturn(activity);
        when(activityMapper.markPreheated(1L)).thenAnswer(inv -> {
            activity.setStatus(SeckillConstants.ACTIVITY_PREHEATED);
            return 1;
        });
        when(goodsMapper.selectById(activity.getGoodsId())).thenReturn(goods());
        when(reservationService.preheat(eq(1L), eq(10), anyLong(), anyLong(), anyLong())).thenReturn(false);
        when(reservationService.getRemainingStock(1L)).thenReturn(OptionalInt.of(7));

        ActivityVO vo = activityService.preheat(1L);

        assertThat(vo.status()).isEqualTo(SeckillConstants.ACTIVITY_PREHEATED);
        verify(activityMapper, never()).revertPreheated(anyLong());
        verify(metrics).updateStockRemaining(1L, 7);
    }

    @Test
    void preheatRevertsDbStatusWhenRedisInitializationFails() {
        SeckillActivity activity = activity(1L, SeckillConstants.ACTIVITY_DRAFT, -60, 60, 10);
        when(activityMapper.selectById(1L)).thenReturn(activity);
        when(activityMapper.markPreheated(1L)).thenAnswer(inv -> {
            activity.setStatus(SeckillConstants.ACTIVITY_PREHEATED);
            return 1;
        });
        when(reservationService.preheat(eq(1L), eq(10), anyLong(), anyLong(), anyLong()))
                .thenThrow(new IllegalStateException("redis down"));

        assertThatThrownBy(() -> activityService.preheat(1L))
                .isInstanceOf(SeckillException.class)
                .extracting(e -> ((SeckillException) e).getErrorCode())
                .isEqualTo(ErrorCode.SYSTEM_BUSY);

        verify(activityMapper).revertPreheated(1L);
        verify(metrics, never()).updateStockRemaining(anyLong(), anyLong());
    }

    @Test
    void preheatRejectsEndedActivityWithoutTouchingRedis() {
        SeckillActivity activity = activity(1L, SeckillConstants.ACTIVITY_DRAFT, -120, -1, 10);
        when(activityMapper.selectById(1L)).thenReturn(activity);

        assertThatThrownBy(() -> activityService.preheat(1L))
                .isInstanceOf(SeckillException.class)
                .extracting(e -> ((SeckillException) e).getErrorCode())
                .isEqualTo(ErrorCode.ACTIVITY_ENDED);

        verify(activityMapper, never()).markPreheated(anyLong());
        verify(reservationService, never()).preheat(anyLong(), anyInt(), anyLong(), anyLong(), anyLong());
    }

    @Test
    void preheatIsIdempotentWhenAlreadyPreheatedAndRuntimeStateExists() {
        SeckillActivity activity = activity(1L, SeckillConstants.ACTIVITY_PREHEATED, -60, 60, 10);
        when(activityMapper.selectById(1L)).thenReturn(activity);
        when(goodsMapper.selectById(activity.getGoodsId())).thenReturn(goods());
        when(reservationService.runtimeStateExists(1L)).thenReturn(true);

        ActivityVO vo = activityService.preheat(1L);

        assertThat(vo.status()).isEqualTo(SeckillConstants.ACTIVITY_PREHEATED);
        verify(activityMapper, never()).markPreheated(anyLong());
        verify(reservationService, never()).preheat(anyLong(), anyInt(), anyLong(), anyLong(), anyLong());
    }

    @Test
    void preheatFailsWhenPreheatedStatusLostItsRuntimeState() {
        SeckillActivity activity = activity(1L, SeckillConstants.ACTIVITY_PREHEATED, -60, 60, 10);
        when(activityMapper.selectById(1L)).thenReturn(activity);
        when(reservationService.runtimeStateExists(1L)).thenReturn(false);

        assertThatThrownBy(() -> activityService.preheat(1L))
                .isInstanceOf(SeckillException.class)
                .extracting(e -> ((SeckillException) e).getErrorCode())
                .isEqualTo(ErrorCode.SYSTEM_BUSY);

        verify(reservationService, never()).preheat(anyLong(), anyInt(), anyLong(), anyLong(), anyLong());
    }

    @Test
    void preheatAllPendingOnlyProcessesFutureDraftActivities() {
        SeckillActivity futureDraft = activity(1L, SeckillConstants.ACTIVITY_DRAFT, -10, 60, 10);
        SeckillActivity pastDraft = activity(2L, SeckillConstants.ACTIVITY_DRAFT, -120, -10, 10);
        SeckillActivity ended = activity(3L, SeckillConstants.ACTIVITY_ENDED, -120, 60, 10);
        when(activityMapper.selectList(null)).thenReturn(List.of(futureDraft, pastDraft, ended));
        when(activityMapper.selectById(1L)).thenReturn(futureDraft);
        when(activityMapper.markPreheated(1L)).thenAnswer(inv -> {
            futureDraft.setStatus(SeckillConstants.ACTIVITY_PREHEATED);
            return 1;
        });
        when(goodsMapper.selectById(futureDraft.getGoodsId())).thenReturn(goods());
        when(reservationService.preheat(eq(1L), eq(10), anyLong(), anyLong(), anyLong())).thenReturn(true);

        int count = activityService.preheatAllPending();

        assertThat(count).isEqualTo(1);
        verify(activityMapper, never()).markPreheated(2L);
        verify(activityMapper, never()).markPreheated(3L);
    }

    @Test
    void endActivityUpdatesRedisBeforeDatabase() {
        SeckillActivity activity = activity(1L, SeckillConstants.ACTIVITY_PREHEATED, -10, 60, 10);
        when(activityMapper.selectById(1L)).thenReturn(activity);
        when(reservationService.markEnded(1L)).thenReturn(true);
        when(activityMapper.markEnded(1L)).thenAnswer(inv -> {
            activity.setStatus(SeckillConstants.ACTIVITY_ENDED);
            return 1;
        });
        when(goodsMapper.selectById(activity.getGoodsId())).thenReturn(goods());

        ActivityVO vo = activityService.endActivity(1L);

        assertThat(vo.status()).isEqualTo(SeckillConstants.ACTIVITY_ENDED);
        InOrder order = inOrder(reservationService, activityMapper);
        order.verify(reservationService).markEnded(1L);
        order.verify(activityMapper).markEnded(1L);
    }

    @Test
    void endActivityDoesNotTouchDatabaseWhenRedisEndFails() {
        SeckillActivity activity = activity(1L, SeckillConstants.ACTIVITY_PREHEATED, -10, 60, 10);
        when(activityMapper.selectById(1L)).thenReturn(activity);
        when(reservationService.markEnded(1L)).thenThrow(new IllegalStateException("redis down"));

        assertThatThrownBy(() -> activityService.endActivity(1L))
                .isInstanceOf(SeckillException.class)
                .extracting(e -> ((SeckillException) e).getErrorCode())
                .isEqualTo(ErrorCode.SYSTEM_BUSY);

        verify(activityMapper, never()).markEnded(anyLong());
    }

    @Test
    void statsDetectConsistentAndInconsistentState() {
        SeckillActivity activity = activity(1L, SeckillConstants.ACTIVITY_PREHEATED, -10, 60, 10);
        when(activityMapper.selectById(1L)).thenReturn(activity);
        when(reservationService.getSoldCount(1L)).thenReturn(5L, 6L);
        when(orderMapper.countByActivityAndStatus(1L, SeckillConstants.ORDER_UNPAID)).thenReturn(2L, 2L);
        when(orderMapper.countByActivityAndStatus(1L, SeckillConstants.ORDER_PAID)).thenReturn(3L, 3L);
        when(orderMapper.countByActivityAndStatus(1L, SeckillConstants.ORDER_CANCELED)).thenReturn(1L, 2L);
        when(reservationService.getRemainingStock(1L))
                .thenReturn(OptionalInt.of(5), OptionalInt.of(6));

        ActivityStatsVO consistent = activityService.getStats(1L);
        assertThat(consistent.consistent()).isTrue();
        assertThat(consistent.remainingStock()).isEqualTo(5L);
        assertThat(consistent.activeOrders()).isEqualTo(5L);
        assertThat(consistent.totalOrders()).isEqualTo(6L);
        assertThat(consistent.phase()).isEqualTo("ONGOING");

        ActivityStatsVO inconsistent = activityService.getStats(1L);
        assertThat(inconsistent.consistent()).isFalse();
    }

    @Test
    void phaseReflectsDraftWindowAndEndedStatus() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 23, 12, 0);
        SeckillActivity draft = activityAt(1L, SeckillConstants.ACTIVITY_DRAFT, now, 10, 20, 5);
        SeckillActivity upcoming = activityAt(2L, SeckillConstants.ACTIVITY_PREHEATED, now, 10, 20, 5);
        SeckillActivity ongoing = activityAt(3L, SeckillConstants.ACTIVITY_PREHEATED, now, -10, 20, 5);
        SeckillActivity endedByTime = activityAt(4L, SeckillConstants.ACTIVITY_PREHEATED, now, -20, -1, 5);
        SeckillActivity endedByStatus = activityAt(5L, SeckillConstants.ACTIVITY_ENDED, now, -10, 20, 5);

        assertThat(ActivityService.phase(draft, now)).isEqualTo("DRAFT");
        assertThat(ActivityService.phase(upcoming, now)).isEqualTo("UPCOMING");
        assertThat(ActivityService.phase(ongoing, now)).isEqualTo("ONGOING");
        assertThat(ActivityService.phase(endedByTime, now)).isEqualTo("ENDED");
        assertThat(ActivityService.phase(endedByStatus, now)).isEqualTo("ENDED");
    }

    private static SeckillActivity activity(long id, int status, int startOffsetMinutes,
                                            int endOffsetMinutes, int stock) {
        return activityAt(id, status, LocalDateTime.now(), startOffsetMinutes, endOffsetMinutes, stock);
    }

    private static SeckillActivity activityAt(long id, int status, LocalDateTime base,
                                              int startOffsetMinutes, int endOffsetMinutes, int stock) {
        SeckillActivity activity = new SeckillActivity();
        activity.setId(id);
        activity.setGoodsId(1L);
        activity.setSeckillPrice(new BigDecimal("4999.00"));
        activity.setStockCount(stock);
        activity.setStartTime(base.plusMinutes(startOffsetMinutes));
        activity.setEndTime(base.plusMinutes(endOffsetMinutes));
        activity.setStatus(status);
        activity.setVersion(0);
        return activity;
    }

    private static Goods goods() {
        Goods goods = new Goods();
        goods.setId(1L);
        goods.setGoodsName("Phone");
        goods.setGoodsTitle("Title");
        goods.setGoodsPrice(new BigDecimal("7999.00"));
        return goods;
    }
}
