package com.seckill.common.exception;

import com.seckill.common.api.ErrorCode;

/**
 * Business/runtime exception carrying a stable {@link ErrorCode}.
 */
public class SeckillException extends RuntimeException {

    private final ErrorCode errorCode;

    public SeckillException(ErrorCode errorCode) {
        super(errorCode.message());
        this.errorCode = errorCode;
    }

    public SeckillException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = errorCode;
    }

    public SeckillException(ErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    public ErrorCode getErrorCode() {
        return errorCode;
    }

    public int getCode() {
        return errorCode.code();
    }

    public int getHttpStatus() {
        return errorCode.httpStatus();
    }
}
