package com.seckill.core.dto;

/**
 * Result of invoking the atomic reservation Lua script.
 *
 * @param code    Lua code (see SeckillConstants.EXECUTE_*)
 * @param eventId order event id generated before the script call (null when rejected)
 */
public record SeckillReservationResult(int code, String eventId) {
}
