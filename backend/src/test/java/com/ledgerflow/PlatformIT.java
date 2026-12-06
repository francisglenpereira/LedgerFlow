package com.ledgerflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.ledgerflow.event.EventConsumer;
import com.ledgerflow.event.OutboxPublisher;
import com.ledgerflow.processor.Webhooks;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability(tracing = false)
@org.springframework.test.annotation.DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PlatformIT {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        Infra.register(r);
    }

    @Autowired TestRestTemplate http;
    @Autowired Webhooks webhooks;
    @Autowired EventConsumer consumer;
    @Autowired OutboxPublisher publisher;
    @Autowired JdbcTemplate jdbc;

    String admin;

    @BeforeEach
    void login() {
        http.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
        admin = call(HttpMethod.POST, "/api/auth/login",
                Map.of("username", "admin", "password", "test-only-admin-pass"), null).getBody().get("token").asText();
    }

    /** Every LedgerProof scenario must pass end to end against real PostgreSQL and Kafka. */
    @ParameterizedTest
    @ValueSource(strings = {"duplicate-payment", "concurrent-insufficient-funds", "duplicate-refund",
            "processor-timeout", "duplicate-webhook", "publisher-interruption", "consumer-retry", "out-of-order",
            "reconciliation-mismatch", "ledger-tampering"})
    void labScenario(String scenario) {
        JsonNode report = call(HttpMethod.POST, "/api/lab/scenarios/" + scenario + "/run", null, admin).getBody();
        assertThat(report.path("status").asText()).as(report.toPrettyString()).isEqualTo("PASS");
        JsonNode evidence = call(HttpMethod.GET, "/api/lab/runs/" + report.get("runId").asText(), null, admin).getBody();
        assertThat(evidence.get("checksumMatches").asBoolean()).isTrue();
    }

    @Test
    void webhookRejectsBadSignatureAndStaleTimestampAndDeduplicates() {
        UUID payment = settledPayment();
        String body = "{\"eventId\":\"" + UUID.randomUUID() + "\",\"paymentId\":\"" + payment
                + "\",\"status\":\"DECLINED\",\"amountMinor\":\"200\"}";
        long now = Instant.now().getEpochSecond();
        assertThat(webhook(now, "00".repeat(32), body).getStatusCode().value()).isEqualTo(401);
        assertThat(webhook(now - 3600, webhooks.sign(now - 3600, body), body).getStatusCode().value()).isEqualTo(401);
        assertThat(webhook(now, webhooks.sign(now, body), body + " ").getStatusCode().value()).isEqualTo(401);
        // Authentic but contradicts the terminal state: recorded and rejected, state unchanged.
        assertThat(webhook(now, webhooks.sign(now, body), body).getBody().get("outcome").asText()).isEqualTo("REJECTED");
        assertThat(webhook(now, webhooks.sign(now, body), body).getBody().get("outcome").asText()).isEqualTo("DUPLICATE");
        assertThat(jdbc.queryForObject("SELECT status FROM settlement WHERE payment_id = ?", String.class, payment))
                .isEqualTo("SETTLED");
    }

    @Test
    void redeliveredAndReplayedEventsHaveNoSecondEffect() {
        UUID payment = settledPayment();
        UUID event = jdbc.queryForObject(
                "SELECT id FROM outbox_event WHERE aggregate_id = ? AND type = 'PaymentCaptured'", UUID.class, payment);
        String message = "{\"eventId\":\"" + event + "\",\"aggregateId\":\"" + payment
                + "\",\"type\":\"PaymentCaptured\",\"schemaVersion\":1,\"correlationId\":\"" + payment
                + "\",\"occurredAt\":\"2026-01-01T00:00:00Z\",\"payload\":{}}";
        assertThat(consumer.handle(message)).isFalse();
        call(HttpMethod.POST, "/api/events/" + event + "/replay", null, admin);
        await(() -> count("SELECT count(*) FROM outbox_event WHERE id = ? AND published_at IS NOT NULL", event) == 1);
        assertThat(count("SELECT count(*) FROM settlement WHERE payment_id = ?", payment)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM processor_record WHERE payment_id = ?", payment)).isEqualTo(1);
    }

    /** A real broker outage: the container is paused, not an application flag. */
    @Test
    void eventsSurviveRealBrokerOutage() {
        var docker = Infra.KAFKA.getDockerClient();
        UUID payment;
        docker.pauseContainerCmd(Infra.KAFKA.getContainerId()).exec();
        try {
            payment = capturedPayment();
            await(() -> jdbc.queryForObject("SELECT count(*) FROM outbox_event WHERE last_error IS NOT NULL",
                    Long.class) > 0);
            assertThat(count("SELECT count(*) FROM outbox_event WHERE aggregate_id = ? AND published_at IS NULL",
                    payment)).isEqualTo(2);
        } finally {
            docker.unpauseContainerCmd(Infra.KAFKA.getContainerId()).exec();
        }
        await(() -> count("SELECT count(*) FROM settlement WHERE payment_id = ? AND status = 'SETTLED'", payment) == 1);
        assertThat(count("SELECT count(*) FROM event_log WHERE aggregate_id = ?", payment)).isEqualTo(2);
    }

    @Test
    void poisonMessageGoesToDeadLetter() throws Exception {
        try (var producer = new org.apache.kafka.clients.producer.KafkaProducer<String, String>(Map.of(
                "bootstrap.servers", Infra.KAFKA.getBootstrapServers(),
                "key.serializer", "org.apache.kafka.common.serialization.StringSerializer",
                "value.serializer", "org.apache.kafka.common.serialization.StringSerializer"))) {
            producer.send(new org.apache.kafka.clients.producer.ProducerRecord<>("ledgerflow.events", "x", "not json")).get();
        }
        await(() -> jdbc.queryForObject("SELECT count(*) FROM dead_letter WHERE payload = 'not json'", Long.class) == 1);
    }

    @Test
    void operationsReadApisAndMetrics() {
        UUID payment = settledPayment();
        for (String path : new String[] {"/api/me", "/api/directory", "/api/dashboard", "/api/journals", "/api/events",
                "/api/processor", "/api/reconciliation/discrepancies", "/api/verification", "/api/lab/scenarios",
                "/api/lab/runs", "/api/timeline/" + payment}) {
            assertThat(call(HttpMethod.GET, path, null, admin).getStatusCode().value()).as(path).isEqualTo(200);
        }
        assertThat(call(HttpMethod.POST, "/api/reconciliation/runs", null, admin).getStatusCode().value()).isEqualTo(200);
        assertThat(http.getForObject("/actuator/prometheus", String.class)).contains("ledgerflow_outbox_published");
        assertThat(call(HttpMethod.GET, "/api/journals", null, null).getStatusCode().value()).isEqualTo(401);
    }

    private UUID capturedPayment() {
        String run = UUID.randomUUID().toString().substring(0, 8);
        User customer = user("c-" + run, "CUSTOMER");
        User shop = user("m-" + run, "MERCHANT");
        send("/api/wallets/" + customer.id + "/fund", admin, Map.of("amountMinor", 1000));
        UUID payment = UUID.fromString(send("/api/payments", customer.token,
                Map.of("merchantId", shop.id, "amountMinor", 200, "currency", "INR")).get("id").asText());
        send("/api/payments/" + payment + "/authorize", customer.token, null);
        send("/api/payments/" + payment + "/capture", shop.token, null);
        return payment;
    }

    private UUID settledPayment() {
        UUID payment = capturedPayment();
        await(() -> count("SELECT count(*) FROM settlement WHERE payment_id = ? AND status = 'SETTLED'", payment) == 1);
        return payment;
    }

    private record User(String id, String token) {}

    private User user(String name, String role) {
        send("/api/admin/users", admin, Map.of("username", name, "password", "test-only-user-pass", "role", role));
        JsonNode login = send("/api/auth/login", null, Map.of("username", name, "password", "test-only-user-pass"));
        return new User(login.get("userId").asText(), login.get("token").asText());
    }

    private long count(String sql, UUID id) {
        return jdbc.queryForObject(sql, Long.class, id);
    }

    private static void await(java.util.function.BooleanSupplier done) {
        Instant deadline = Instant.now().plusSeconds(60);
        while (!done.getAsBoolean()) {
            assertThat(Instant.now()).as("timed out").isBefore(deadline);
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private JsonNode send(String path, String token, Object body) {
        var response = call(HttpMethod.POST, path, body, token);
        assertThat(response.getStatusCode().is2xxSuccessful()).as(path + " " + response).isTrue();
        return response.getBody();
    }

    private ResponseEntity<JsonNode> webhook(long ts, String signature, String body) {
        HttpHeaders h = new HttpHeaders();
        h.set("X-Timestamp", Long.toString(ts));
        h.set("X-Signature", signature);
        h.set("Content-Type", "application/json");
        return http.exchange("/api/webhooks/processor", HttpMethod.POST, new HttpEntity<>(body, h), JsonNode.class);
    }

    private ResponseEntity<JsonNode> call(HttpMethod method, String path, Object body, String token) {
        HttpHeaders h = new HttpHeaders();
        if (token != null) h.setBearerAuth(token);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        return http.exchange(path, method, new HttpEntity<>(body, h), JsonNode.class);
    }
}
