package com.seckill.worker.consumer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.seckill.common.event.SeckillOrderEvent;
import com.seckill.core.dto.OrderCreateOutcome;
import com.seckill.core.service.OrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/**
 * Main order-creation consumer. Processes at-least-once; OrderService makes creation idempotent
 * through the Redis reservation check, existing-order lookup and DB unique key.
 * Transient exceptions are retried by the container error handler and finally sent to the DLT.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderCreateConsumer {

    private final OrderService orderService;
    private final ObjectMapper objectMapper;

    @KafkaListener(
            topics = "${seckill.kafka.order-topic}",
            groupId = "${seckill.kafka.order-group}",
            containerFactory = "kafkaListenerContainerFactory")
    public void onMessage(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        SeckillOrderEvent event;
        try {
            event = objectMapper.readValue(record.value(), SeckillOrderEvent.class);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Malformed order event at topic=" + record.topic()
                    + " partition=" + record.partition() + " offset=" + record.offset(), e);
        }
        OrderCreateOutcome outcome = orderService.createOrder(event);
        acknowledgment.acknowledge();
        log.debug("Processed order event {} outcome={} partition={} offset={}",
                event.eventId(), outcome, record.partition(), record.offset());
    }
}
