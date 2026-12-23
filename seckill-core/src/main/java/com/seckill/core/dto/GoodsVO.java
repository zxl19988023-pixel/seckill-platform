package com.seckill.core.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;

public record GoodsVO(
        Long id,
        String goodsName,
        String goodsTitle,
        String goodsImg,
        BigDecimal goodsPrice,
        String goodsDetail,
        LocalDateTime createTime
) {
}
