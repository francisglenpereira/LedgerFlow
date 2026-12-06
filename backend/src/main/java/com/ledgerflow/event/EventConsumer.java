package com.ledgerflow.event;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Idempotent consumer: the inbox row and its effects commit together, so redelivery has no further effect. */
@Service
public class EventConsumer {
    public static final String NAME = "settlement";
    private static final Logger log = LoggerFactory.getLogger(EventConsumer.class);

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final FaultInjector faults;
    private final MeterRegistry metrics;

    EventConsumer(JdbcClient jdbc, ObjectMapper json, FaultInjector faults, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.json = json;
        this.faults = faults;
        this.metrics = metrics;
    }

    /** @return false when the event had already been processed */
    @Transactional
    public boolean handle(String message) {
        JsonNode e;
        try {
            e = json.readTree(message);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("Malformed event");
        }
        UUID id = UUID.fromString(e.path("eventId").asText());
        UUID aggregate = UUID.fromString(e.path("aggregateId").asText());
        String type = e.path("type").asText();
        if (e.path("schemaVersion").asInt() != 1) {
            throw new IllegalArgumentException("Unsupported schema version");
        }
        if (jdbc.sql("INSERT INTO processed_event (consumer, event_id) VALUES (?, ?) ON CONFLICT DO NOTHING")
                .params(NAME, id).update() == 0) {
            metrics.counter("ledgerflow.consumer.duplicates").increment();
            return false;
        }
        Instant occurred = Instant.parse(e.path("occurredAt").asText());
        UUID correlation = UUID.fromString(e.path("correlationId").asText());
        // Identifiers only: payloads are never logged.
        try (var ignored = MDC.putCloseable("correlationId", correlation.toString())) {
            log.info("consuming event type={} eventId={} aggregateId={}", type, id, aggregate);
        }
        jdbc.sql("""
                INSERT INTO event_log (event_id, aggregate_id, type, correlation_id, occurred_at)
                VALUES (?, ?, ?, ?, ?)""")
                .params(id, aggregate, type, correlation, Timestamp.from(occurred))
                .update();
        if (type.equals("PaymentCaptured")) {
            // Amount comes from the authoritative payment row, never from the message.
            jdbc.sql("""
                    INSERT INTO settlement (payment_id, amount, status)
                    SELECT id, amount, 'PENDING' FROM payment WHERE id = ? ON CONFLICT DO NOTHING""")
                    .param(aggregate).update();
        }
        if (faults.takeConsumerFailure()) {
            throw new IllegalStateException("Injected consumer failure before commit");
        }
        metrics.timer("ledgerflow.event.delay").record(Duration.between(occurred, Instant.now()));
        return true;
    }
}
