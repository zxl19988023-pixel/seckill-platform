package com.seckill.worker.consumer;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.seckill.common.event.SeckillOrderEvent;
import com.seckill.core.metrics.SeckillMetrics;
import com.seckill.core.service.OrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/**
 * Dead-letter consumer: compensates Redis reservations for events that could never become an
 * order. Retries indefinitely (with fixed backoff from the DLT container error handler) until
 * compensation succeeds or the order is found to exist in the DB.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderDltConsumer {

    private final OrderService orderService;
    private final ObjectMapper objectMapper;
    private final SeckillMetrics metrics;

    @KafkaListener(
            topics = "${seckill.kafka.dlt-topic}",
            groupId = "${seckill.kafka.dlt-group}",
            containerFactory = "dltKafkaListenerContainerFactory")
    public void onMessage(ConsumerRecord<String, String> record, Acknowledgment acknowledgment) {
        SeckillOrderEvent event;
        try {
            event = objectMapper.readValue(record.value(), SeckillOrderEvent.class);
        } catch (JsonProcessingException e) {
            metrics.recordDltProcessed("unparseable");
            log.error("Unparseable DLT payload at partition={} offset={}: {}",
                    record.partition(), record.offset(), record.value(), e);
            acknowledgment.acknowledge();
            return;
        }
        // Propagates on Redis/DB failure so the DLT error handler retries instead of dropping it.
        orderService.releaseReservationForDeadEvent(event);
        acknowledgment.acknowledge();
    }
}
