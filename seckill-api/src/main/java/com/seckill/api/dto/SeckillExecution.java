package com.seckill.api.dto;

import com.seckill.common.api.ErrorCode;

/**
 * Hot-path execution result. Business rejections are returned as values instead of exceptions
 * to avoid stack-trace overhead under tens of thousands of rejected requests per second.
 */
public record SeckillExecution(ErrorCode errorCode, String message, String eventId) {

    public static SeckillExecution success(String eventId) {
        return new SeckillExecution(ErrorCode.SUCCESS, ErrorCode.SUCCESS.message(), eventId);
    }

    public static SeckillExecution rejected(ErrorCode errorCode) {
        return new SeckillExecution(errorCode, errorCode.message(), null);
    }

    public static SeckillExecution rejected(ErrorCode errorCode, String message) {
        return new SeckillExecution(errorCode, message, null);
    }

    public boolean successful() {
        return errorCode == ErrorCode.SUCCESS;
    }
}
