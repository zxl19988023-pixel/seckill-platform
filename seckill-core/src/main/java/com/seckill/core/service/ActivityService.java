package com.seckill.core.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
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
import com.seckill.core.support.TimeUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.OptionalInt;
import java.util.stream.Collectors;

/**
 * Activity lifecycle and read model.
 *
 * <p>Lifecycle: DRAFT (not sellable) -> PREHEATED (runtime state in Redis, sellable within
 * [startTime, endTime)) -> ENDED. The DB transition DRAFT -> PREHEATED is an atomic conditional
 * update, so only one node initializes Redis stock. Manual end updates both DB and Redis runtime
 * metadata so it takes effect immediately across all API replicas.</p>
 */
@Slf4j
@Service
public class ActivityService {

    private final ActivityMapper activityMapper;
    private final GoodsMapper goodsMapper;
    private final OrderMapper orderMapper;
    private final SeckillReservationService reservationService;
    private final SeckillMetrics metrics;
    private final SeckillProperties properties;
    private final Cache<Long, ActivityVO> detailCache;
    private final Cache<String, List<ActivityVO>> listCache;

    public ActivityService(ActivityMapper activityMapper,
                           GoodsMapper goodsMapper,
                           OrderMapper orderMapper,
                           SeckillReservationService reservationService,
                           SeckillMetrics metrics,
                           SeckillProperties properties) {
        this.activityMapper = activityMapper;
        this.goodsMapper = goodsMapper;
        this.orderMapper = orderMapper;
        this.reservationService = reservationService;
        this.metrics = metrics;
        this.properties = properties;
        Duration ttl = Duration.ofSeconds(Math.max(1, properties.getActivityCacheTtlSeconds()));
        this.detailCache = Caffeine.newBuilder().maximumSize(2000).expireAfterWrite(ttl).build();
        this.listCache = Caffeine.newBuilder().maximumSize(4).expireAfterWrite(ttl).build();
    }

    public List<ActivityVO> listActivities() {
        return listCache.get("all", key -> {
            LocalDateTime now = LocalDateTime.now();
            return activityMapper.selectList(null).stream()
                    .map(activity -> toVO(activity, goodsMapper.selectById(activity.getGoodsId()), now))
                    .collect(Collectors.toUnmodifiableList());
        });
    }

    public ActivityVO getActivity(long activityId) {
        return detailCache.get(activityId, this::loadActivityVO);
    }

    public ActivityVO createActivity(long goodsId, BigDecimal seckillPrice, int stockCount,
                                     LocalDateTime startTime, LocalDateTime endTime) {
        if (seckillPrice == null || seckillPrice.signum() <= 0) {
            throw new SeckillException(ErrorCode.BAD_REQUEST, "秒杀价格必须大于 0");
        }
        if (stockCount <= 0) {
            throw new SeckillException(ErrorCode.BAD_REQUEST, "库存数量必须大于 0");
        }
        if (startTime == null || endTime == null || !startTime.isBefore(endTime)) {
            throw new SeckillException(ErrorCode.BAD_REQUEST, "活动开始时间必须早于结束时间");
        }
        if (!endTime.isAfter(LocalDateTime.now())) {
            throw new SeckillException(ErrorCode.BAD_REQUEST, "活动结束时间必须晚于当前时间");
        }
        Goods goods = goodsMapper.selectById(goodsId);
        if (goods == null) {
            throw new SeckillException(ErrorCode.GOODS_NOT_FOUND);
        }
        SeckillActivity activity = new SeckillActivity();
        activity.setGoodsId(goodsId);
        activity.setSeckillPrice(seckillPrice);
        activity.setStockCount(stockCount);
        activity.setStartTime(startTime);
        activity.setEndTime(endTime);
        activity.setStatus(SeckillConstants.ACTIVITY_DRAFT);
        activity.setVersion(0);
        activityMapper.insert(activity);
        invalidateCaches(activity.getId());
        return getActivity(activity.getId());
    }

    /**
     * Moves a DRAFT activity to PREHEATED and initializes Redis runtime state. Idempotent when
     * the activity is already preheated and runtime state exists.
     */
    public ActivityVO preheat(long activityId) {
        SeckillActivity activity = activityMapper.selectById(activityId);
        if (activity == null) {
            throw new SeckillException(ErrorCode.ACTIVITY_NOT_FOUND);
        }
        int status = activity.getStatus();
        if (status == SeckillConstants.ACTIVITY_ENDED) {
            throw new SeckillException(ErrorCode.ACTIVITY_ENDED);
        }
        if (status == SeckillConstants.ACTIVITY_PREHEATED) {
            if (reservationService.runtimeStateExists(activityId)) {
                return getActivity(activityId);
            }
            throw new SeckillException(ErrorCode.SYSTEM_BUSY,
                    "活动已标记预热但 Redis 运行态缺失，请人工核对后再处理");
        }
        if (!LocalDateTime.now().isBefore(activity.getEndTime())) {
            throw new SeckillException(ErrorCode.ACTIVITY_ENDED);
        }

        int updated = activityMapper.markPreheated(activityId);
        if (updated == 0) {
            SeckillActivity latest = activityMapper.selectById(activityId);
            if (latest == null) {
                throw new SeckillException(ErrorCode.ACTIVITY_NOT_FOUND);
            }
            if (latest.getStatus() == SeckillConstants.ACTIVITY_ENDED) {
                throw new SeckillException(ErrorCode.ACTIVITY_ENDED);
            }
            if (latest.getStatus() == SeckillConstants.ACTIVITY_PREHEATED
                    && reservationService.runtimeStateExists(activityId)) {
                return getActivity(activityId);
            }
            throw new SeckillException(ErrorCode.ACTIVITY_INVALID_STATE);
        }

        long startAt = TimeUtils.toEpochMillis(activity.getStartTime());
        long endAt = TimeUtils.toEpochMillis(activity.getEndTime());
        long expireAt = TimeUtils.runtimeExpireAt(activity.getEndTime(), properties.getReservationGraceDays());
        try {
            boolean initialized = reservationService.preheat(
                    activityId, activity.getStockCount(), startAt, endAt, expireAt);
            if (initialized) {
                metrics.updateStockRemaining(activityId, activity.getStockCount());
            } else {
                // The DB transitioned DRAFT -> PREHEATED, but Redis already holds live
                // reservations for this activity (e.g. a previous preheat response was lost and a
                // buyer reserved before a retry). Keep the activity PREHEATED and reuse the live
                // state instead of reverting to DRAFT and stranding those reservations.
                log.warn("Preheat for activity {} found existing live Redis reservations; keeping PREHEATED state",
                        activityId);
                reservationService.getRemainingStock(activityId)
                        .ifPresent(remaining -> metrics.updateStockRemaining(activityId, remaining));
            }
        } catch (RuntimeException e) {
            revertPreheat(activityId);
            invalidateCaches(activityId);
            log.error("Preheat failed for activity {}", activityId, e);
            throw new SeckillException(ErrorCode.SYSTEM_BUSY, "活动预热失败，请稍后重试", e);
        }
        invalidateCaches(activityId);
        return getActivity(activityId);
    }

    /** Preheats all DRAFT activities whose end time is still in the future. Returns success count. */
    public int preheatAllPending() {
        LocalDateTime now = LocalDateTime.now();
        int success = 0;
        for (SeckillActivity activity : activityMapper.selectList(null)) {
            if (activity.getStatus() == SeckillConstants.ACTIVITY_DRAFT
                    && activity.getEndTime().isAfter(now)) {
                try {
                    preheat(activity.getId());
                    success++;
                } catch (RuntimeException e) {
                    log.warn("Skipping preheat for activity {}: {}", activity.getId(), e.getMessage());
                }
            }
        }
        return success;
    }

    /**
     * Ends an activity immediately. DB status and Redis runtime endAt are both updated; if Redis
     * update fails the caller can retry safely (the DB update is idempotent and the Redis update
     * is retried even when status is already ENDED).
     */
    public ActivityVO endActivity(long activityId) {
        SeckillActivity activity = activityMapper.selectById(activityId);
        if (activity == null) {
            throw new SeckillException(ErrorCode.ACTIVITY_NOT_FOUND);
        }
        // End the sale in Redis first: the hot path only consults Redis meta endAt, so this
        // stops new reservations immediately. The DB status update then makes the end visible to
        // read APIs. Both steps are idempotent, so a failed second step can simply be retried.
        try {
            reservationService.markEnded(activityId);
        } catch (RuntimeException e) {
            log.error("Failed to mark activity {} ended in Redis", activityId, e);
            throw new SeckillException(ErrorCode.SYSTEM_BUSY, "Redis 运行态结束失败，请重试", e);
        }
        if (activity.getStatus() != SeckillConstants.ACTIVITY_ENDED) {
            try {
                activityMapper.markEnded(activityId);
            } catch (RuntimeException e) {
                log.error("Activity {} ended in Redis but DB status update failed; retry end", activityId, e);
                throw new SeckillException(ErrorCode.SYSTEM_BUSY, "活动状态更新失败，请重试", e);
            }
        }
        invalidateCaches(activityId);
        return getActivity(activityId);
    }

    public ActivityStatsVO getStats(long activityId) {
        SeckillActivity activity = activityMapper.selectById(activityId);
        if (activity == null) {
            throw new SeckillException(ErrorCode.ACTIVITY_NOT_FOUND);
        }
        OptionalInt remaining = reservationService.getRemainingStock(activityId);
        long soldSetSize = reservationService.getSoldCount(activityId);
        long unpaidOrders = orderMapper.countByActivityAndStatus(activityId, SeckillConstants.ORDER_UNPAID);
        long paidOrders = orderMapper.countByActivityAndStatus(activityId, SeckillConstants.ORDER_PAID);
        long canceledOrders = orderMapper.countByActivityAndStatus(activityId, SeckillConstants.ORDER_CANCELED);
        long activeOrders = unpaidOrders + paidOrders;
        long totalOrders = activeOrders + canceledOrders;
        LocalDateTime now = LocalDateTime.now();
        String phase = phase(activity, now);
        boolean consistent;
        if (remaining.isPresent()) {
            consistent = (long) remaining.getAsInt() + activeOrders == activity.getStockCount();
        } else {
            consistent = activity.getStatus() == SeckillConstants.ACTIVITY_DRAFT || "ENDED".equals(phase);
        }
        return new ActivityStatsVO(
                activityId,
                activity.getStockCount(),
                remaining.isPresent() ? (long) remaining.getAsInt() : null,
                soldSetSize,
                unpaidOrders,
                paidOrders,
                canceledOrders,
                activeOrders,
                totalOrders,
                consistent,
                phase,
                activity.getStartTime(),
                activity.getEndTime());
    }

    private ActivityVO loadActivityVO(Long activityId) {
        SeckillActivity activity = activityMapper.selectById(activityId);
        if (activity == null) {
            throw new SeckillException(ErrorCode.ACTIVITY_NOT_FOUND);
        }
        Goods goods = goodsMapper.selectById(activity.getGoodsId());
        return toVO(activity, goods, LocalDateTime.now());
    }

    private ActivityVO toVO(SeckillActivity activity, Goods goods, LocalDateTime now) {
        return new ActivityVO(
                activity.getId(),
                activity.getGoodsId(),
                goods == null ? null : goods.getGoodsName(),
                goods == null ? null : goods.getGoodsTitle(),
                goods == null ? null : goods.getGoodsImg(),
                goods == null ? null : goods.getGoodsPrice(),
                activity.getSeckillPrice(),
                activity.getStockCount(),
                activity.getStartTime(),
                activity.getEndTime(),
                activity.getStatus(),
                phase(activity, now),
                activity.getStatus() == SeckillConstants.ACTIVITY_PREHEATED);
    }

    static String phase(SeckillActivity activity, LocalDateTime now) {
        if (activity.getStatus() == SeckillConstants.ACTIVITY_ENDED || !now.isBefore(activity.getEndTime())) {
            return "ENDED";
        }
        if (activity.getStatus() == SeckillConstants.ACTIVITY_DRAFT) {
            return "DRAFT";
        }
        if (now.isBefore(activity.getStartTime())) {
            return "UPCOMING";
        }
        return "ONGOING";
    }

    private void revertPreheat(long activityId) {
        try {
            activityMapper.revertPreheated(activityId);
        } catch (RuntimeException e) {
            log.error("Failed to revert preheat status for activity {}", activityId, e);
        }
    }

    private void invalidateCaches(long activityId) {
        detailCache.invalidate(activityId);
        listCache.invalidateAll();
    }
}
