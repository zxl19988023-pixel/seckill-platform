package com.seckill.api.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

public record CreateGoodsRequest(
        @NotBlank @Size(max = 128) String goodsName,
        @Size(max = 256) String goodsTitle,
        @Size(max = 512) String goodsImg,
        @NotNull @DecimalMin("0.01") @Digits(integer = 8, fraction = 2) BigDecimal goodsPrice,
        @Size(max = 20000) String goodsDetail
) {
}
