package com.ledgerflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.ledgerflow.event.FaultInjector;
import com.ledgerflow.ledger.Ledger;
import com.ledgerflow.processor.Processor;
import com.ledgerflow.processor.Processor.Behaviour;
import com.ledgerflow.reconciliation.Reconciliation;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Atomicity, duplicate funding, processor failure outcomes and each reconciliation detection. */
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class RecoveryIT {

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        Infra.register(r);
    }

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired Ledger ledger;
    @Autowired Processor processor;
    @Autowired Reconciliation reconciliation;
    @Autowired FaultInjector faults;
    @Autowired PlatformTransactionManager transactions;

    private record User(UUID id, String token) {}

    private String admin;
    private User customer;
    private User shop;

    @BeforeEach
    void fixture() {
        http.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
        admin = ok(post("/api/auth/login", null, null,
                Map.of("username", "admin", "password", "test-only-admin-pass"))).get("token").asText();
        customer = user("CUSTOMER");
        shop = user("MERCHANT");
        ok(post("/api/wallets/" + customer.id + "/fund", admin, key(), Map.of("amountMinor", 1000)));
    }

    @AfterEach
    void resetFaults() {
        faults.reset();
    }

    @Test
    void duplicateFundingCreditsOnce() {
        String key = key();
        List<String> journals = IntStream.range(0, 12).parallel()
                .mapToObj(i -> ok(post("/api/wallets/" + customer.id + "/fund", admin, key,
                        Map.of("amountMinor", 500))).get("journalId").asText())
                .toList();
        assertThat(journals).containsOnly(journals.get(0));
        assertThat(balance(customer.id)).isEqualTo(1500);
    }

    @Test
    void rollbackLeavesNeitherJournalNorOutboxEvent() {
        UUID operation = UUID.randomUUID();
        var tx = new TransactionTemplate(transactions);
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            ledger.post("FUND", operation, Ledger.SANDBOX_CASH,
                    ledger.account(customer.id, "CUSTOMER_AVAILABLE"), 50, "WalletFunded");
            assertThat(count("SELECT count(*) FROM outbox_event WHERE aggregate_id = ?", operation)).isEqualTo(1);
            throw new IllegalStateException("crash before commit");
        })).hasMessage("crash before commit");
        assertThat(count("SELECT count(*) FROM journal WHERE business_ref = ?", operation)).isZero();
        assertThat(count("SELECT count(*) FROM outbox_event WHERE aggregate_id = ?", operation)).isZero();
        assertThat(balance(customer.id)).isEqualTo(1000);
    }

    @Test
    void expiredLeaseOfADeadPublisherIsRecovered() {
        faults.pausePublisher(true);
        UUID payment = captured(Behaviour.SUCCESS);
        // What a publisher that died after claiming leaves behind.
        Infra.owner().update(
                "UPDATE outbox_event SET claimed_until = now() + interval '2 seconds' WHERE aggregate_id = ?", payment);
        faults.pausePublisher(false);
        await(() -> "SETTLED".equals(settlement(payment)));
    }

    @Test
    void declinedSettlementIsReportedAndClearedByARefund() {
        UUID payment = captured(Behaviour.DECLINE);
        await(() -> "DECLINED".equals(settlement(payment)));
        assertThat(findings(payment)).contains("SETTLEMENT_FAILED");
        ok(post("/api/payments/" + payment + "/refunds", shop.token, key(),
                Map.of("amountMinor", 200, "reason", "settlement declined")));
        assertThat(findings(payment)).doesNotContain("SETTLEMENT_FAILED");
        assertThat(balance(customer.id)).isEqualTo(1000);
    }

    @Test
    void temporaryFailureIsRetriedAndTerminalFailureIsNot() {
        UUID temporary = captured(Behaviour.TEMPORARY_FAILURE);
        UUID terminal = captured(Behaviour.TERMINAL_FAILURE);
        await(() -> "SETTLED".equals(settlement(temporary)) && "FAILED".equals(settlement(terminal)));
        assertThat(count("SELECT attempts FROM settlement WHERE payment_id = ?", temporary)).isEqualTo(3);
        assertThat(count("SELECT attempts FROM settlement WHERE payment_id = ?", terminal)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM processor_record WHERE payment_id = ?", terminal)).isZero();
    }

    @Test
    void reconciliationDetectsPendingDuplicateMissingAndUnknownTransactions() {
        UUID silent = captured(Behaviour.NO_CALLBACK);
        await(() -> count("SELECT count(*) FROM processor_record WHERE payment_id = ?", silent) == 1);
        assertThat(findings(silent)).contains("SETTLEMENT_PENDING", "STATUS_MISMATCH");

        jdbc.update("INSERT INTO processor_record (payment_id, amount, status) VALUES (?, 200, 'SETTLED')", silent);
        assertThat(findings(silent)).contains("DUPLICATE_PROCESSOR_TRANSACTION");

        UUID unknown = UUID.randomUUID();
        jdbc.update("INSERT INTO processor_record (payment_id, amount, status) VALUES (?, 10, 'SETTLED')", unknown);
        assertThat(findings(unknown)).contains("UNKNOWN_PROCESSOR_TRANSACTION");

        UUID settled = captured(Behaviour.SUCCESS);
        await(() -> "SETTLED".equals(settlement(settled)));
        Infra.owner().update("DELETE FROM processor_record WHERE payment_id = ?", settled);
        assertThat(findings(settled)).contains("MISSING_AT_PROCESSOR");
        // Remove the synthetic corruption so other test classes see a clean statement.
        Infra.owner().update("DELETE FROM processor_record WHERE payment_id IN (?, ?)", silent, unknown);
    }

    @Test
    void reconciliationDetectsUnpublishedEvents() {
        faults.pausePublisher(true);
        UUID payment = captured(Behaviour.SUCCESS);
        UUID event = jdbc.queryForObject(
                "SELECT id FROM outbox_event WHERE aggregate_id = ? AND type = 'PaymentCaptured'", UUID.class, payment);
        assertThat(findings(event)).contains("EVENT_NOT_PUBLISHED");
        assertThat(findings(payment)).contains("CAPTURE_WITHOUT_SETTLEMENT");
        faults.pausePublisher(false);
        await(() -> "SETTLED".equals(settlement(payment)));
        assertThat(findings(event)).isEmpty();
    }

    private List<String> findings(UUID subject) {
        return reconciliation.run(Duration.ZERO).stream()
                .filter(f -> f.subjectId().equals(subject.toString())).map(Reconciliation.Finding::type).toList();
    }

    private UUID captured(Behaviour behaviour) {
        UUID payment = UUID.fromString(ok(post("/api/payments", customer.token, key(),
                Map.of("merchantId", shop.id, "amountMinor", 200, "currency", "INR"))).get("id").asText());
        processor.plan(payment, behaviour);
        ok(post("/api/payments/" + payment + "/authorize", customer.token, key(), null));
        ok(post("/api/payments/" + payment + "/capture", shop.token, key(), null));
        return payment;
    }

    private String settlement(UUID payment) {
        return jdbc.query("SELECT status FROM settlement WHERE payment_id = ?",
                (rs, n) -> rs.getString(1), payment).stream().findFirst().orElse(null);
    }

    private long balance(UUID owner) {
        return count("SELECT balance FROM ledger_account WHERE owner_id = ? AND kind = 'CUSTOMER_AVAILABLE'", owner);
    }

    private long count(String sql, UUID id) {
        return jdbc.queryForObject(sql, Long.class, id);
    }

    private static void await(BooleanSupplier done) {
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

    private User user(String role) {
        String name = "r" + UUID.randomUUID().toString().substring(0, 12);
        ok(post("/api/admin/users", admin, null,
                Map.of("username", name, "password", "test-only-user-pass", "role", role)));
        JsonNode login = ok(post("/api/auth/login", null, null,
                Map.of("username", name, "password", "test-only-user-pass")));
        return new User(UUID.fromString(login.get("userId").asText()), login.get("token").asText());
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static JsonNode ok(ResponseEntity<JsonNode> r) {
        assertThat(r.getStatusCode().is2xxSuccessful()).as(r.toString()).isTrue();
        return r.getBody();
    }

    private ResponseEntity<JsonNode> post(String path, String token, String key, Object body) {
        HttpHeaders h = new HttpHeaders();
        if (token != null) h.setBearerAuth(token);
        if (key != null) h.set("Idempotency-Key", key);
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), JsonNode.class);
    }
}
