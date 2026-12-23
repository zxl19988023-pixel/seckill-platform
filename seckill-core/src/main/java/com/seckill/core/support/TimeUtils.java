package com.seckill.core.support;

import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * The platform stores local date-times (Asia/Shanghai in Docker) while Redis scripts compare
 * against epoch milliseconds from Redis server TIME. This helper centralizes the conversion.
 */
public final class TimeUtils {

    private TimeUtils() {
    }

    public static long toEpochMillis(LocalDateTime dateTime) {
        return dateTime.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    public static long runtimeExpireAt(LocalDateTime endTime, int graceDays) {
        return toEpochMillis(endTime) + graceDays * 86_400_000L;
    }
}
