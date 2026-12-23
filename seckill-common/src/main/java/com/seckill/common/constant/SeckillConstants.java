package com.seckill.common.constant;

/**
 * Shared status constants and Lua return-code mapping.
 */
public final class SeckillConstants {

    private SeckillConstants() {
    }

    // Activity status (t_seckill_activity.status)
    public static final int ACTIVITY_DRAFT = 0;
    public static final int ACTIVITY_PREHEATED = 1;
    public static final int ACTIVITY_ENDED = 2;

    // Order status (t_seckill_order.status)
    public static final int ORDER_UNPAID = 0;
    public static final int ORDER_PAID = 1;
    public static final int ORDER_CANCELED = 2;

    // User roles
    public static final String ROLE_USER = "USER";
    public static final String ROLE_ADMIN = "ADMIN";

    // Lua execute results
    public static final int EXECUTE_OK = 1;
    public static final int EXECUTE_SOLD_OUT = 0;
    public static final int EXECUTE_DUPLICATE = -1;
    public static final int EXECUTE_INVALID_PATH = -2;
    public static final int EXECUTE_RATE_LIMITED = -3;
    public static final int EXECUTE_NOT_STARTED = -4;
    public static final int EXECUTE_ENDED = -5;
    public static final int EXECUTE_NOT_READY = -6;
    public static final int EXECUTE_INTERNAL_ERROR = -99;

    // Lua rollback results
    public static final int ROLLBACK_RELEASED = 1;
    public static final int ROLLBACK_ALREADY_PROCESSED = 0;
    public static final int ROLLBACK_RUNTIME_STATE_MISSING = -1;

    /** HTTP header carrying the correlation/trace id. */
    public static final String TRACE_HEADER = "X-Request-Id";
}
