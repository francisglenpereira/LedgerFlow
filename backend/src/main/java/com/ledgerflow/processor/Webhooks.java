package com.ledgerflow.processor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerflow.common.ApiException;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Authenticated inbound processor callbacks: HMAC over "timestamp.body", time window, event-id dedupe. */
@Service
public class Webhooks {
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private final byte[] secret;
    private final Duration tolerance;
    private static final SecureRandom RANDOM = new SecureRandom();

    Webhooks(JdbcClient jdbc, ObjectMapper json, MeterRegistry metrics,
            @Value("${ledgerflow.webhook.secret}") String configured,
            @Value("${ledgerflow.webhook.tolerance}") Duration tolerance) {
        this.jdbc = jdbc;
        this.json = json;
        this.metrics = metrics;
        this.tolerance = tolerance;
        if (configured.isBlank()) {
            // Single-process sandbox: processor and receiver share an ephemeral secret.
            this.secret = new byte[32];
            RANDOM.nextBytes(this.secret);
        } else {
            this.secret = configured.getBytes(StandardCharsets.UTF_8);
        }
    }

    public String sign(long timestamp, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return APPLIED, STALE, REJECTED or DUPLICATE */
    @Transactional
    public String receive(String timestampHeader, String signature, String body) {
        long timestamp;
        try {
            timestamp = Long.parseLong(timestampHeader);
        } catch (NumberFormatException e) {
            throw unauthorized();
        }
        if (signature == null || !MessageDigest.isEqual(sign(timestamp, body).getBytes(StandardCharsets.UTF_8),
                signature.getBytes(StandardCharsets.UTF_8))) {
            throw unauthorized();
        }
        if (Duration.between(Instant.ofEpochSecond(timestamp), Instant.now()).abs().compareTo(tolerance) > 0) {
            throw unauthorized();
        }
        UUID eventId;
        UUID payment;
        String status;
        long amount;
        try {
            JsonNode n = json.readTree(body);
            eventId = UUID.fromString(n.path("eventId").asText());
            payment = UUID.fromString(n.path("paymentId").asText());
            status = n.path("status").asText();
            amount = Long.parseLong(n.path("amountMinor").asText());
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Malformed callback");
        }
        if (!status.matches("ACCEPTED|SETTLED|DECLINED")) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Unknown status");
        }
        // Lock the settlement first so concurrent callbacks for one payment are serialized.
        var current = jdbc.sql("SELECT status, amount FROM settlement WHERE payment_id = ? FOR UPDATE")
                .param(payment)
                .query((rs, n) -> new Object[] {rs.getString(1), rs.getLong(2)}).optional()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "No settlement for payment"));
        if (jdbc.sql("""
                INSERT INTO webhook_event (event_id, payment_id, status, outcome) VALUES (?, ?, ?, 'STALE')
                ON CONFLICT DO NOTHING""").params(eventId, payment, status).update() == 0) {
            jdbc.sql("UPDATE webhook_event SET duplicates = duplicates + 1 WHERE event_id = ?").param(eventId).update();
            metrics.counter("ledgerflow.webhook", "outcome", "DUPLICATE").increment();
            return "DUPLICATE";
        }
        String from = (String) current[0];
        String outcome;
        String detail = null;
        if ((long) current[1] != amount) {
            outcome = "REJECTED";
            detail = "amount mismatch";
        } else if (from.equals(status) || (status.equals("ACCEPTED") && !from.equals("PENDING"))) {
            outcome = "STALE";
        } else if (from.equals("PENDING") || from.equals("ACCEPTED")) {
            outcome = "APPLIED";
        } else {
            outcome = "REJECTED";
            detail = "illegal transition " + from + " -> " + status;
        }
        if (outcome.equals("APPLIED")) {
            jdbc.sql("UPDATE settlement SET status = ?, submitted = true, updated_at = now() WHERE payment_id = ?")
                    .params(status, payment).update();
        }
        jdbc.sql("UPDATE webhook_event SET outcome = ?, detail = ? WHERE event_id = ?")
                .params(outcome, detail, eventId).update();
        metrics.counter("ledgerflow.webhook", "outcome", outcome).increment();
        return outcome;
    }

    private static ApiException unauthorized() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "Invalid webhook signature or timestamp");
    }
}
