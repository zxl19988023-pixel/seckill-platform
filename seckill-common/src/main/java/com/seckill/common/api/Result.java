package com.seckill.common.api;

import com.seckill.common.exception.SeckillException;

/**
 * Unified JSON response envelope: {@code {code, message, data, timestamp, success}}.
 */
public final class Result<T> {

    private final int code;
    private final String message;
    private final T data;
    private final long timestamp;
    private final boolean success;

    private Result(int code, String message, T data, boolean success) {
        this.code = code;
        this.message = message;
        this.data = data;
        this.timestamp = System.currentTimeMillis();
        this.success = success;
    }

    public static <T> Result<T> success(T data) {
        return new Result<>(ErrorCode.SUCCESS.code(), ErrorCode.SUCCESS.message(), data, true);
    }

    public static <T> Result<T> success() {
        return success(null);
    }

    public static <T> Result<T> error(int code, String message) {
        return new Result<>(code, message, null, false);
    }

    public static <T> Result<T> error(ErrorCode errorCode) {
        return new Result<>(errorCode.code(), errorCode.message(), null, false);
    }

    public static <T> Result<T> error(ErrorCode errorCode, String message) {
        return new Result<>(errorCode.code(), message, null, false);
    }

    public static <T> Result<T> error(SeckillException e) {
        return new Result<>(e.getCode(), e.getMessage(), null, false);
    }

    public int getCode() {
        return code;
    }

    public String getMessage() {
        return message;
    }

    public T getData() {
        return data;
    }

    public long getTimestamp() {
        return timestamp;
    }

    public boolean isSuccess() {
        return success;
    }
}
