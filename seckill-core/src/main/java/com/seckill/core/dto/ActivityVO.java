package com.seckill.core.dto;

import java.math.BigDecimal;
import java.time.LocalDateTime;

public record ActivityVO(
        Long id,
        Long goodsId,
        String goodsName,
        String goodsTitle,
        String goodsImg,
        BigDecimal goodsPrice,
        BigDecimal seckillPrice,
        Integer stockCount,
        LocalDateTime startTime,
        LocalDateTime endTime,
        Integer status,
        String phase,
        boolean ready
) {
}
