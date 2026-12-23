package com.seckill.common.event;

/**
 * Order-creation event. Written atomically into the Redis Stream together with the stock
 * deduction, then relayed to Kafka by the worker. {@code eventId} is used for tracing and
 * for idempotent compensation (e.g. dead-letter rollback).
 */
public record SeckillOrderEvent(
        String eventId,
        long userId,
        long activityId,
        long requestedAt
) {
}
