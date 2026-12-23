package com.seckill.core.metrics;

import com.seckill.core.dto.OrderCreateOutcome;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Central Micrometer metrics for the hot path and asynchronous pipeline.
 * Outcome tag values are from a small fixed set to keep Prometheus cardinality bounded.
 */
@Component
public class SeckillMetrics {

    private final MeterRegistry registry;
    private final Counter successCounter;
    private final Counter rejectedCounter;
    private final ConcurrentMap<String, Counter> counters = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, AtomicLong> stockGauges = new ConcurrentHashMap<>();

    private final AtomicLong relayStreamLength = new AtomicLong();
    private final AtomicLong relayStreamPending = new AtomicLong();
    private final AtomicLong consistencyMismatches = new AtomicLong();
    private final AtomicLong circuitOpen = new AtomicLong();

    public SeckillMetrics(MeterRegistry registry) {
        this.registry = registry;
        this.successCounter = Counter.builder("seckill.requests.success")
                .description("Successful seckill reservations")
                .register(registry);
        this.rejectedCounter = Counter.builder("seckill.requests.rejected")
                .description("Rejected seckill requests (business rejections, rate limits and errors)")
                .register(registry);

        Gauge.builder("seckill.relay.stream.length", relayStreamLength, AtomicLong::get)
                .description("Approximate length of the Redis order-event stream")
                .strongReference(true)
                .register(registry);
        Gauge.builder("seckill.relay.stream.pending", relayStreamPending, AtomicLong::get)
                .description("Pending (unacknowledged) entries in the Redis order-event stream")
                .strongReference(true)
                .register(registry);
        Gauge.builder("seckill.consistency.mismatches", consistencyMismatches, AtomicLong::get)
                .description("Number of preheated activities whose stock + active orders != initial stock")
                .strongReference(true)
                .register(registry);
        Gauge.builder("seckill.circuit.open", circuitOpen, AtomicLong::get)
                .description("1 when the Redis seckill circuit breaker is open")
                .strongReference(true)
                .register(registry);
    }

    public void recordSeckillResult(String result) {
        counter("seckill.requests", "result", result).increment();
        if ("success".equals(result)) {
            successCounter.increment();
        } else {
            rejectedCounter.increment();
        }
    }

    public void recordOrderOutcome(OrderCreateOutcome outcome) {
        counter("seckill.orders", "outcome", outcome.name().toLowerCase()).increment();
    }

    public void recordRelayEvent(String outcome) {
        counter("seckill.relay.events", "outcome", outcome).increment();
    }

    public void recordDltProcessed(String outcome) {
        counter("seckill.dlt.processed", "outcome", outcome).increment();
    }

    public void recordOrderCanceled(String trigger) {
        counter("seckill.orders.canceled", "trigger", trigger).increment();
    }

    public void recordCancelRollbackFailed() {
        counter("seckill.orders.rollback.failed", "trigger", "cancel").increment();
    }

    public void updateStockRemaining(long activityId, long remaining) {
        stockGauges.computeIfAbsent(activityId, id -> {
            AtomicLong holder = new AtomicLong();
            Gauge.builder("seckill.stock.remaining", holder, AtomicLong::get)
                    .description("Remaining Redis stock per preheated activity")
                    .tag("activityId", String.valueOf(id))
                    .strongReference(true)
                    .register(registry);
            return holder;
        }).set(remaining);
    }

    public void updateRelayStreamLength(long length) {
        relayStreamLength.set(length);
    }

    public void updateRelayStreamPending(long pending) {
        relayStreamPending.set(pending);
    }

    public void updateConsistencyMismatches(long count) {
        consistencyMismatches.set(count);
    }

    public void updateCircuitOpen(boolean open) {
        circuitOpen.set(open ? 1 : 0);
    }

    private Counter counter(String name, String... tags) {
        String key = name + "|" + String.join("|", tags);
        return counters.computeIfAbsent(key, k -> Counter.builder(name).tags(tags).register(registry));
    }
}
