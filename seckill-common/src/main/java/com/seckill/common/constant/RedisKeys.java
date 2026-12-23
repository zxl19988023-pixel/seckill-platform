package com.seckill.common.constant;

/**
 * Redis key layout (all prefixed with {@code seckill:}). Parameter order is always
 * (activityId, userId) where applicable.
 */
public final class RedisKeys {

    public static final String PREFIX = "seckill:";

    private RedisKeys() {
    }

    public static String activityList() {
        return PREFIX + "activity:list";
    }

    public static String activityDetail(long activityId) {
        return PREFIX + "activity:" + activityId + ":detail";
    }

    /** Remaining stock counter (string integer). */
    public static String stock(long activityId) {
        return PREFIX + "stock:" + activityId;
    }

    /** Set of users that hold (or held) a successful reservation for this activity. */
    public static String sold(long activityId) {
        return PREFIX + "sold:" + activityId;
    }

    /** Fast-path sold-out marker. */
    public static String empty(long activityId) {
        return PREFIX + "empty:" + activityId;
    }

    /** Hash holding runtime metadata: startAt, endAt, expireAt (epoch millis). */
    public static String meta(long activityId) {
        return PREFIX + "meta:" + activityId;
    }

    /** One-time dynamic path bound to a single user: value is the random token. */
    public static String path(long activityId, long userId) {
        return PREFIX + "path:" + activityId + ":" + userId;
    }

    /** Fixed-window per-user per-activity request counter. */
    public static String limit(long activityId, long userId) {
        return PREFIX + "limit:" + activityId + ":" + userId;
    }

    /** Idempotency markers for stock reservations released back to the pool. */
    public static String released(long activityId) {
        return PREFIX + "released:" + activityId;
    }

    public static String orderTimeoutLock() {
        return PREFIX + "lock:order-timeout";
    }

    public static String reconcileLock() {
        return PREFIX + "lock:reconcile";
    }
}
