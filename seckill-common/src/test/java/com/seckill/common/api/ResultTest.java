package com.seckill.common.api;

import com.seckill.common.exception.SeckillException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ResultTest {

    @Test
    void successEnvelopeCarriesDataAndCode() {
        Result<String> result = Result.success("ok");
        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData()).isEqualTo("ok");
        assertThat(result.getTimestamp()).isPositive();
    }

    @Test
    void errorFromExceptionPreservesCodeAndMessage() {
        Result<Void> result = Result.error(new SeckillException(ErrorCode.SOLD_OUT));
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getCode()).isEqualTo(4006);
        assertThat(result.getMessage()).isEqualTo("商品已售罄");
    }

    @Test
    void errorFromEnumUsesHttpStatusMetadata() {
        assertThat(ErrorCode.RATE_LIMITED.code()).isEqualTo(4008);
        assertThat(ErrorCode.RATE_LIMITED.httpStatus()).isEqualTo(429);
        assertThat(ErrorCode.SYSTEM_BUSY.httpStatus()).isEqualTo(503);
    }
}
