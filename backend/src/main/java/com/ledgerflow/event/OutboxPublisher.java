package com.ledgerflow.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * At-least-once publication. Rows are claimed with a lease (SKIP LOCKED), sent, and marked published only
 * after the broker acknowledges. A crash between those steps republishes; consumers deduplicate.
 * Keyed by aggregate id; a retried event can be overtaken by a later one, so consumers must not assume order.
 */
@Component
@ConditionalOnProperty(name = "ledgerflow.events.enabled", havingValue = "true")
public class OutboxPublisher {

    private record Claimed(UUID id, UUID aggregate, String type, int version, UUID correlation, String payload,
                           Instant occurred, int attempts) {}

    private final JdbcClient jdbc;
    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper json;
    private final FaultInjector faults;
    private final MeterRegistry metrics;
    private final String topic;
    private final int maxAttempts;
    private final Duration maxBackoff;

    OutboxPublisher(JdbcClient jdbc, KafkaTemplate<String, String> kafka, ObjectMapper json, FaultInjector faults,
            MeterRegistry metrics, @Value("${ledgerflow.events.topic}") String topic,
            @Value("${ledgerflow.events.max-attempts}") int maxAttempts,
            @Value("${ledgerflow.events.max-backoff}") Duration maxBackoff) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.json = json;
        this.faults = faults;
        this.metrics = metrics;
        this.topic = topic;
        this.maxAttempts = maxAttempts;
        this.maxBackoff = maxBackoff;
    }

    @Scheduled(fixedDelayString = "${ledgerflow.events.poll}")
    public void publishDue() {
        // Keep draining while batches come back full, so throughput is not capped by the poll interval.
        while (!faults.publisherPaused() && publishBatch()) {
            // next batch
        }
    }

    /** @return true when a full batch was published and more may be waiting */
    private boolean publishBatch() {
        var batch = jdbc.sql("""
                UPDATE outbox_event SET claimed_until = now() + interval '30 seconds', attempts = attempts + 1
                WHERE id IN (SELECT id FROM outbox_event
                             WHERE published_at IS NULL AND dead_at IS NULL AND next_attempt_at <= now()
                               AND (claimed_until IS NULL OR claimed_until < now())
                             ORDER BY next_attempt_at, occurred_at LIMIT 100 FOR UPDATE SKIP LOCKED)
                RETURNING *""")
                .query((rs, n) -> new Claimed(rs.getObject("id", UUID.class), rs.getObject("aggregate_id", UUID.class),
                        rs.getString("type"), rs.getInt("schema_version"), rs.getObject("correlation_id", UUID.class),
                        rs.getString("payload"), rs.getTimestamp("occurred_at").toInstant(), rs.getInt("attempts")))
                .list();
        var ordered = batch.stream().sorted(Comparator.comparing(Claimed::occurred)).toList();
        for (int i = 0; i < ordered.size(); i++) {
            Claimed e = ordered.get(i);
            try {
                kafka.send(topic, e.aggregate.toString(), envelope(e)).get(6, TimeUnit.SECONDS);
                if (faults.takeCrashAfterSend()) {
                    // Simulated process death: claimed rows stay unpublished until their lease (shortened here)
                    // expires, exactly as another instance would recover them.
                    ordered.subList(i, ordered.size()).forEach(c -> jdbc
                            .sql("UPDATE outbox_event SET claimed_until = now() + interval '1 second' WHERE id = ?")
                            .param(c.id).update());
                    return false;
                }
                jdbc.sql("""
                        UPDATE outbox_event SET published_at = clock_timestamp(), claimed_until = NULL,
                          last_error = NULL WHERE id = ?""").param(e.id).update();
                metrics.counter("ledgerflow.outbox.published").increment();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Exception ex) {
                failed(e, ex);
                // The broker is likely down: hand back the unsent rows without charging them an attempt.
                ordered.subList(i + 1, ordered.size()).forEach(this::release);
                return false;
            }
        }
        return batch.size() == 100;
    }

    private void release(Claimed e) {
        jdbc.sql("UPDATE outbox_event SET claimed_until = NULL, attempts = ? WHERE id = ?")
                .params(e.attempts - 1, e.id).update();
    }

    private void failed(Claimed e, Exception ex) {
        long backoff = Math.min(maxBackoff.toSeconds(), 1L << Math.min(e.attempts, 20));
        boolean dead = e.attempts >= maxAttempts;
        jdbc.sql("""
                UPDATE outbox_event SET claimed_until = NULL, next_attempt_at = now() + make_interval(secs => ?),
                  last_error = ?, dead_at = CASE WHEN ? THEN now() END WHERE id = ?""")
                .params((double) backoff, ex.getClass().getSimpleName(), dead, e.id).update();
        metrics.counter("ledgerflow.outbox.retries").increment();
        if (dead) {
            jdbc.sql("INSERT INTO dead_letter (source, event_id, error) VALUES ('PUBLISHER', ?, ?)")
                    .params(e.id, ex.getClass().getSimpleName()).update();
            metrics.counter("ledgerflow.dead.letters").increment();
        }
    }

    private String envelope(Claimed e) throws com.fasterxml.jackson.core.JsonProcessingException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("eventId", e.id);
        m.put("aggregateId", e.aggregate);
        m.put("type", e.type);
        m.put("schemaVersion", e.version);
        m.put("correlationId", e.correlation);
        m.put("occurredAt", e.occurred.toString());
        m.put("payload", json.readTree(e.payload));
        return json.writeValueAsString(m);
    }
}
