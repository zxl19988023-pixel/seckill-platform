package com.seckill.common.api;

/**
 * Business error codes. The numeric code is stable API contract; the HTTP status is used
 * by the REST layer so gateways, clients and alerts can rely on standard semantics.
 */
public enum ErrorCode {
    SUCCESS(200, 200, "成功"),

    // 4000-4099: request / business errors
    BAD_CREDENTIALS(4001, 401, "用户名或密码错误"),
    TOKEN_INVALID(4002, 401, "Token 无效或已过期"),
    INVALID_PATH(4003, 403, "非法秒杀地址"),
    ACTIVITY_NOT_STARTED(4004, 409, "活动未开始"),
    ACTIVITY_ENDED(4005, 409, "活动已结束"),
    SOLD_OUT(4006, 409, "商品已售罄"),
    DUPLICATE_PURCHASE(4007, 409, "重复购买"),
    RATE_LIMITED(4008, 429, "请求过于频繁，请稍后再试"),
    QUEUING(4009, 202, "排队中，请稍后查询"),

    UNAUTHORIZED(4010, 401, "未登录或登录已过期"),
    FORBIDDEN(4011, 403, "无权访问"),
    USERNAME_EXISTS(4012, 409, "用户名已存在"),
    USER_DISABLED(4013, 403, "用户已被禁用"),

    GOODS_NOT_FOUND(4020, 404, "商品不存在"),
    ACTIVITY_NOT_FOUND(4021, 404, "活动不存在"),
    ACTIVITY_NOT_READY(4022, 409, "活动未预热，暂不可秒杀"),
    ACTIVITY_INVALID_STATE(4024, 409, "活动当前状态不允许该操作"),

    ORDER_NOT_FOUND(4030, 404, "订单不存在"),
    ORDER_NOT_OWNED(4031, 403, "无权操作该订单"),
    ORDER_STATUS_INVALID(4032, 409, "订单状态不允许该操作"),

    BAD_REQUEST(4040, 400, "请求参数不合法"),
    METHOD_NOT_ALLOWED(4041, 405, "请求方法不支持"),
    NOT_FOUND(4042, 404, "接口不存在"),

    // 5000-5099: system errors
    SYSTEM_BUSY(5000, 503, "系统繁忙，请稍后重试"),
    INTERNAL_ERROR(5001, 500, "系统内部错误");

    private final int code;
    private final int httpStatus;
    private final String message;

    ErrorCode(int code, int httpStatus, String message) {
        this.code = code;
        this.httpStatus = httpStatus;
        this.message = message;
    }

    public int code() {
        return code;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public String message() {
        return message;
    }
}
