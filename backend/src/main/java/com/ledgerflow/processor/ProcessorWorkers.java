package com.ledgerflow.processor;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** Submits pending settlements to the simulator and delivers its signed callbacks over loopback HTTP. */
@Component
class ProcessorWorkers {
    private final JdbcClient jdbc;
    private final Processor processor;
    private final Webhooks webhooks;
    private final ObjectMapper json;
    private final Environment env;
    private final int maxAttempts;
    private final Duration backoff;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    ProcessorWorkers(JdbcClient jdbc, Processor processor, Webhooks webhooks, ObjectMapper json, Environment env,
            @Value("${ledgerflow.processor.max-attempts}") int maxAttempts,
            @Value("${ledgerflow.processor.backoff}") Duration backoff) {
        this.jdbc = jdbc;
        this.processor = processor;
        this.webhooks = webhooks;
        this.json = json;
        this.env = env;
        this.maxAttempts = maxAttempts;
        this.backoff = backoff;
    }

    @Scheduled(fixedDelayString = "${ledgerflow.processor.poll}")
    @Transactional
    public void submitPending() {
        var due = jdbc.sql("""
                SELECT payment_id, amount, attempts FROM settlement
                WHERE NOT submitted AND status = 'PENDING' AND next_attempt_at <= now()
                ORDER BY created_at LIMIT 200 FOR UPDATE SKIP LOCKED""")
                .query((rs, n) -> new Object[] {rs.getObject(1, UUID.class), rs.getLong(2), rs.getInt(3)}).list();
        for (Object[] s : due) {
            UUID payment = (UUID) s[0];
            int attempt = (int) s[2] + 1;
            Processor.Result result = processor.submit(payment, (long) s[1]);
            boolean accepted = result == Processor.Result.ACCEPTED;
            boolean failed = result == Processor.Result.TERMINAL_FAILURE || (!accepted && attempt >= maxAttempts);
            jdbc.sql("""
                    UPDATE settlement SET submitted = ?, attempts = ?, status = CASE WHEN ? THEN 'FAILED' ELSE status END,
                      next_attempt_at = now() + make_interval(secs => ?), last_error = ?, updated_at = now()
                    WHERE payment_id = ?""")
                    .params(accepted, attempt, failed, backoff.toMillis() / 1000.0 * (1L << Math.min(attempt - 1, 6)),
                            accepted ? null : result.name(), payment)
                    .update();
        }
    }

    @Scheduled(fixedDelayString = "${ledgerflow.processor.poll}")
    public void deliverCallbacks() {
        var due = jdbc.sql("""
                SELECT id, event_id, payment_id, status, amount, attempts FROM processor_callback
                WHERE delivered_at IS NULL AND NOT dead AND deliver_at <= now() ORDER BY deliver_at, id LIMIT 200""")
                .query((rs, n) -> new Object[] {rs.getLong(1), rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class), rs.getString(4), rs.getLong(5), rs.getInt(6)})
                .list();
        for (Object[] c : due) {
            String error = send((UUID) c[1], (UUID) c[2], (String) c[3], (long) c[4]);
            int attempt = (int) c[5] + 1;
            if (error == null) {
                jdbc.sql("UPDATE processor_callback SET delivered_at = clock_timestamp(), attempts = ? WHERE id = ?")
                        .params(attempt, c[0]).update();
            } else {
                jdbc.sql("""
                        UPDATE processor_callback SET attempts = ?, last_error = ?, dead = ?,
                          deliver_at = now() + make_interval(secs => ?) WHERE id = ?""")
                        .params(attempt, error, attempt >= maxAttempts,
                                backoff.toMillis() / 1000.0 * (1L << Math.min(attempt - 1, 6)), c[0])
                        .update();
            }
        }
    }

    /** The destination is fixed to this application's own port, so there is no user-controlled URL. */
    private String send(UUID eventId, UUID payment, String status, long amount) {
        String port = env.getProperty("local.server.port");
        if (port == null) {
            return "server not ready";
        }
        try {
            String body = json.writeValueAsString(Map.of("eventId", eventId, "paymentId", payment,
                    "status", status, "amountMinor", Long.toString(amount)));
            long ts = Instant.now().getEpochSecond();
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/webhooks/processor"))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "application/json")
                    .header("X-Timestamp", Long.toString(ts))
                    .header("X-Signature", webhooks.sign(ts, body))
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            int code = http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            return code == 200 ? null : "HTTP " + code;
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        } catch (java.io.IOException e) {
            return e.getClass().getSimpleName();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "interrupted";
        }
    }
}
