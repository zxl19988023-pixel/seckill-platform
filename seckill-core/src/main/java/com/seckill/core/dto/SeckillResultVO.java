package com.seckill.core.dto;

/**
 * Result of polling a seckill attempt.
 * {@code ORDER_CREATED} carries the order; {@code QUEUING} means the reservation succeeded and
 * the order event is still being processed; {@code NOT_RESERVED} means no live reservation exists.
 */
public record SeckillResultVO(String state, OrderVO order) {

    public static final String ORDER_CREATED = "ORDER_CREATED";
    public static final String QUEUING = "QUEUING";
    public static final String NOT_RESERVED = "NOT_RESERVED";

    public static SeckillResultVO created(OrderVO order) {
        return new SeckillResultVO(ORDER_CREATED, order);
    }

    public static SeckillResultVO queuing() {
        return new SeckillResultVO(QUEUING, null);
    }

    public static SeckillResultVO notReserved() {
        return new SeckillResultVO(NOT_RESERVED, null);
    }
}
