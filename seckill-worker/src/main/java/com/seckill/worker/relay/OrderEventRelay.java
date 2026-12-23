package com.seckill.worker.relay;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.seckill.common.event.SeckillOrderEvent;
import com.seckill.core.config.SeckillProperties;
import com.seckill.core.metrics.SeckillMetrics;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Reliable outbox relay: Redis Stream -> Kafka.
 *
 * <p>The API writes stock deduction and the order event atomically into a Redis Stream.
 * This relay reads events with a consumer group, publishes them to Kafka (idempotent producer,
 * acks=all), and only acknowledges + deletes the Stream entry after Kafka confirms the send.
 * Failed sends stay in the Pending Entries List and are retried; a reclaimer moves entries idle
 * for too long from dead relay instances to itself.</p>
 */
@Slf4j
@Component
public class OrderEventRelay {

    private static final String EVENT_FIELD = "event";

    private final StringRedisTemplate redisTemplate;
    private final StreamOperations<String, Object, Object> streamOps;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final SeckillProperties properties;
    private final SeckillMetrics metrics;
    private final AtomicLong nextAttemptAt = new AtomicLong(0);

    public OrderEventRelay(StringRedisTemplate redisTemplate,
                           KafkaTemplate<String, String> kafkaTemplate,
                           ObjectMapper objectMapper,
                           SeckillProperties properties,
                           SeckillMetrics metrics) {
        this.redisTemplate = redisTemplate;
        this.streamOps = redisTemplate.opsForStream();
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
        this.metrics = metrics;
    }

    @PostConstruct
    void initGroup() {
        if (!properties.getRelay().isEnabled()) {
            return;
        }
        String streamKey = properties.getStream().getKey();
        String group = properties.getStream().getGroup();
        try {
            streamOps.createGroup(streamKey, ReadOffset.from("0"), group);
            log.info("Created Redis stream consumer group '{}' on '{}'", group, streamKey);
        } catch (RuntimeException e) {
            if (isBusyGroup(e)) {
                log.info("Redis stream consumer group '{}' already exists on '{}'", group, streamKey);
            } else {
                throw e;
            }
        }
    }

    @Scheduled(fixedDelayString = "${seckill.relay.poll-interval-ms:50}")
    public void relay() {
        SeckillProperties.Relay relay = properties.getRelay();
        if (!relay.isEnabled()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now < nextAttemptAt.get()) {
            return;
        }
        String streamKey = properties.getStream().getKey();
        String group = properties.getStream().getGroup();
        Consumer consumer = Consumer.from(group, relay.getConsumerName());
        boolean failed = false;
        try {
            for (int i = 0; i < relay.getMaxBatchesPerTick(); i++) {
                List<MapRecord<String, Object, Object>> records = streamOps.read(
                        consumer,
                        StreamReadOptions.empty().count(relay.getBatchSize()),
                        StreamOffset.create(streamKey, ReadOffset.from("0")));
                if (records == null || records.isEmpty()) {
                    records = streamOps.read(
                            consumer,
                            StreamReadOptions.empty().count(relay.getBatchSize()),
                            StreamOffset.create(streamKey, ReadOffset.lastConsumed()));
                }
                if (records == null || records.isEmpty()) {
                    break;
                }
                if (!processRecords(records, group)) {
                    failed = true;
                    break;
                }
            }
        } catch (RuntimeException e) {
            failed = true;
            log.warn("Relay tick failed (Redis error?): {}", e.toString());
        }
        if (failed) {
            nextAttemptAt.set(System.currentTimeMillis() + relay.getRetryBackoffMs());
        }
        refreshStreamMetrics(streamKey, group);
    }

    /**
     * Reclaims pending entries abandoned by dead relay consumers, and also drains entries that a
     * previous reclaim attempt failed to forward.
     */
    @Scheduled(fixedDelayString = "${seckill.relay.claim-interval-ms:30000}",
            initialDelayString = "${seckill.relay.claim-interval-ms:30000}")
    public void reclaimStuckEntries() {
        SeckillProperties.Relay relay = properties.getRelay();
        if (!relay.isEnabled()) {
            return;
        }
        String streamKey = properties.getStream().getKey();
        String group = properties.getStream().getGroup();
        String claimerName = relay.getClaimerConsumerName();
        try {
            Consumer claimer = Consumer.from(group, claimerName);
            List<MapRecord<String, Object, Object>> ownPending = streamOps.read(
                    claimer,
                    StreamReadOptions.empty().count(relay.getBatchSize()),
                    StreamOffset.create(streamKey, ReadOffset.from("0")));
            if (ownPending != null && !ownPending.isEmpty()) {
                if (!processRecords(ownPending, group)) {
                    return;
                }
            }
            PendingMessagesSummary summary = streamOps.pending(streamKey, group);
            if (summary == null || summary.getTotalPendingMessages() == 0) {
                return;
            }
            PendingMessages pending = streamOps.pending(streamKey, group, Range.unbounded(), 200);
            List<RecordId> claimIds = new ArrayList<>();
            for (PendingMessage message : pending) {
                boolean idleLongEnough = message.getElapsedTimeSinceLastDelivery().toMillis() >= relay.getClaimMinIdleMs();
                if (idleLongEnough && !claimerName.equals(message.getConsumerName())) {
                    claimIds.add(message.getId());
                }
            }
            if (claimIds.isEmpty()) {
                return;
            }
            List<MapRecord<String, Object, Object>> claimed = streamOps.claim(
                    streamKey, group, claimerName, Duration.ofMillis(relay.getClaimMinIdleMs()),
                    claimIds.toArray(new RecordId[0]));
            if (claimed != null && !claimed.isEmpty()) {
                log.warn("Reclaimed {} stuck stream entries from other relay consumers", claimed.size());
                processRecords(claimed, group);
            }
        } catch (RuntimeException e) {
            log.warn("Reclaim tick failed: {}", e.toString());
        }
    }

    /**
     * Forwards a batch of stream entries to Kafka, then acknowledges and deletes only entries
     * whose Kafka send succeeded. Returns false if any entry could not be forwarded.
     */
    boolean processRecords(List<MapRecord<String, Object, Object>> records, String group) {
        SeckillProperties.Relay relay = properties.getRelay();
        String streamKey = properties.getStream().getKey();
        String topic = properties.getKafka().getOrderTopic();
        String dltTopic = properties.getKafka().getDltTopic();

        List<Forwardable> forwardable = new ArrayList<>();
        List<Poison> poison = new ArrayList<>();
        for (MapRecord<String, Object, Object> record : records) {
            Map<Object, Object> value = record.getValue();
            Object rawEvent = value == null ? null : value.get(EVENT_FIELD);
            if (!(rawEvent instanceof String payload)) {
                poison.add(new Poison(record.getId(), null));
                continue;
            }
            try {
                SeckillOrderEvent event = objectMapper.readValue(payload, SeckillOrderEvent.class);
                if (event.eventId() == null || event.userId() <= 0 || event.activityId() <= 0) {
                    poison.add(new Poison(record.getId(), payload));
                } else {
                    forwardable.add(new Forwardable(record.getId(), payload, event));
                }
            } catch (JsonProcessingException e) {
                poison.add(new Poison(record.getId(), payload));
            }
        }

        List<RecordId> succeeded = new ArrayList<>();
        boolean failed = false;
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(relay.getKafkaSendTimeoutMs());

        List<CompletableFuture<SendResult<String, String>>> futures = new ArrayList<>(forwardable.size());
        for (Forwardable item : forwardable) {
            try {
                String key = item.event().activityId() + ":" + item.event().userId();
                futures.add(kafkaTemplate.send(topic, key, item.payload()));
            } catch (RuntimeException e) {
                futures.add(null);
                failed = true;
                metrics.recordRelayEvent("failed");
                log.warn("Kafka send failed synchronously for event {}: {}", item.event().eventId(), e.toString());
            }
        }
        for (int i = 0; i < futures.size(); i++) {
            Forwardable item = forwardable.get(i);
            CompletableFuture<SendResult<String, String>> future = futures.get(i);
            if (future == null) {
                continue;
            }
            long remainingMs = Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime()));
            try {
                future.get(remainingMs, TimeUnit.MILLISECONDS);
                succeeded.add(item.recordId());
                metrics.recordRelayEvent("forwarded");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failed = true;
                break;
            } catch (Exception e) {
                failed = true;
                metrics.recordRelayEvent("failed");
                log.warn("Kafka send failed for event {}: {}", item.event().eventId(), e.toString());
            }
        }

        // Invalid entries can never be processed; publish the raw payload to the DLT for inspection.
        List<RecordId> poisonDone = new ArrayList<>();
        for (Poison item : poison) {
            try {
                String key = "poison";
                CompletableFuture<SendResult<String, String>> future = kafkaTemplate.send(
                        dltTopic, key, item.payload() == null ? "<missing-event-field>" : item.payload());
                future.get(Math.max(1, relay.getKafkaSendTimeoutMs()), TimeUnit.MILLISECONDS);
                poisonDone.add(item.recordId());
                metrics.recordRelayEvent("poison_sent_to_dlt");
                log.error("Unparseable stream entry {} forwarded to DLT", item.recordId());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                failed = true;
                break;
            } catch (Exception e) {
                failed = true;
                log.error("Failed to forward poison stream entry {} to DLT", item.recordId(), e);
            }
        }

        List<RecordId> ackIds = new ArrayList<>(succeeded);
        ackIds.addAll(poisonDone);
        if (!ackIds.isEmpty()) {
            RecordId[] ids = ackIds.toArray(new RecordId[0]);
            streamOps.acknowledge(streamKey, group, ids);
            streamOps.delete(streamKey, ids);
        }
        return !failed;
    }

    private void refreshStreamMetrics(String streamKey, String group) {
        try {
            Long length = streamOps.size(streamKey);
            metrics.updateRelayStreamLength(length == null ? 0 : length);
            PendingMessagesSummary summary = streamOps.pending(streamKey, group);
            metrics.updateRelayStreamPending(summary == null ? 0 : summary.getTotalPendingMessages());
        } catch (RuntimeException e) {
            log.debug("Unable to refresh stream metrics: {}", e.toString());
        }
    }

    private static boolean isBusyGroup(Throwable error) {
        Throwable current = error;
        while (current != null) {
            String message = current.getMessage();
            if (message != null && message.contains("BUSYGROUP")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private record Forwardable(RecordId recordId, String payload, SeckillOrderEvent event) {
    }

    private record Poison(RecordId recordId, String payload) {
    }
}
