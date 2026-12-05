package com.ledgerflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "ledgerflow.admin-password=test-only-admin-pass",
        "ledgerflow.expiry-sweep=1h"
})
class LedgerFlowIT {
    private static final String PASSWORD = "test-only-user-pass";

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> db = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.ledgerflow.payment.PaymentService payments;

    record User(UUID id, String token) {}

    String admin;
    User alice, bob, shop;

    @BeforeEach
    void setUp() {
        http.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
        admin = login("admin", "test-only-admin-pass").get("token").asText();
        alice = user("CUSTOMER");
        bob = user("CUSTOMER");
        shop = user("MERCHANT");
        ok(post("/api/wallets/" + alice.id + "/fund", admin, key(), Map.of("amountMinor", 1000)));
    }

    @AfterEach
    void ledgerStaysConsistent() {
        JsonNode report = verification();
        assertThat(report.get("status").asText()).as(report.toString()).isEqualTo("PASS");
    }

    @Test
    void fullLifecycleWithPartialRefunds() {
        String id = payment(400);
        ok(post("/api/payments/" + id + "/authorize", alice.token, key(), null));
        assertWallet(alice, 600, 400);
        ok(post("/api/payments/" + id + "/capture", shop.token, key(), null));
        assertWallet(alice, 600, 0);
        ok(refund(id, 150, key()));
        ok(refund(id, 250, key()));
        assertThat(refund(id, 1, key()).getStatusCode().value()).isEqualTo(409);
        assertWallet(alice, 1000, 0);
        assertThat(get("/api/payments/" + id, alice.token).getBody().get("status").asText()).isEqualTo("REFUNDED");
    }

    @Test
    void concurrentSpendingCannotOverdraw() {
        List<Integer> codes = parallel(20, () -> post("/api/wallets/transfers", alice.token, key(),
                Map.of("toCustomerId", bob.id, "amountMinor", 300)).getStatusCode().value());
        assertThat(codes).filteredOn(c -> c == 200).hasSize(3);
        assertThat(codes).filteredOn(c -> c == 422).hasSize(17);
        assertWallet(alice, 100, 0);
        assertWallet(bob, 900, 0);
    }

    @Test
    void concurrentDuplicatesMoveMoneyOnce() {
        String key = key();
        Map<String, Object> body = Map.of("toCustomerId", bob.id, "amountMinor", 100);
        List<String> journals = parallel(16, () ->
                ok(post("/api/wallets/transfers", alice.token, key, body)).get("journalId").asText());
        assertThat(journals).containsOnly(journals.get(0));
        assertWallet(bob, 100, 0);
        assertThat(post("/api/wallets/transfers", alice.token, key,
                Map.of("toCustomerId", bob.id, "amountMinor", 101)).getStatusCode().value()).isEqualTo(409);
    }

    @Test
    void concurrentRefundsCannotOverRefund() {
        String id = payment(500);
        ok(post("/api/payments/" + id + "/authorize", alice.token, key(), null));
        ok(post("/api/payments/" + id + "/capture", shop.token, key(), null));
        List<Integer> codes = parallel(10, () -> refund(id, 200, key()).getStatusCode().value());
        assertThat(codes).filteredOn(c -> c == 201).hasSize(2);
        assertWallet(alice, 900, 0);
    }

    @Test
    void declineCancelAndExpiryReleaseCorrectly() {
        String tooBig = payment(5000);
        assertThat(ok(post("/api/payments/" + tooBig + "/authorize", alice.token, key(), null))
                .get("status").asText()).isEqualTo("DECLINED");

        String cancelled = payment(300);
        ok(post("/api/payments/" + cancelled + "/authorize", alice.token, key(), null));
        ok(post("/api/payments/" + cancelled + "/cancel", alice.token, key(), null));
        assertThat(post("/api/payments/" + cancelled + "/cancel", alice.token, key(), null)
                .getStatusCode().value()).isEqualTo(409);

        String expiring = payment(200);
        ok(post("/api/payments/" + expiring + "/authorize", alice.token, key(), null));
        jdbc.update("UPDATE payment SET expires_at = now() - interval '1 second' WHERE id = ?::uuid", expiring);
        payments.expireDue();
        payments.expireDue();
        assertWallet(alice, 1000, 0);
    }

    @Test
    void accessIsRestrictedAndInputValidated() {
        String id = payment(10);
        assertThat(get("/api/payments/" + id, bob.token).getStatusCode().value()).isEqualTo(404);
        assertThat(get("/api/wallets/" + alice.id, bob.token).getStatusCode().value()).isEqualTo(404);
        assertThat(post("/api/wallets/" + bob.id + "/fund", bob.token, key(), Map.of("amountMinor", 5))
                .getStatusCode().value()).isEqualTo(403);
        assertThat(get("/api/verification", alice.token).getStatusCode().value()).isEqualTo(403);
        assertThat(get("/api/payments/" + id, "nonsense").getStatusCode().value()).isEqualTo(401);
        assertThat(post("/api/wallets/transfers", alice.token, key(),
                Map.of("toCustomerId", bob.id, "amountMinor", 1.5)).getStatusCode().value()).isEqualTo(400);
        assertThat(post("/api/wallets/transfers", alice.token, null,
                Map.of("toCustomerId", bob.id, "amountMinor", 1)).getStatusCode().value()).isEqualTo(400);
        assertThat(get("/api/payments", shop.token).getBody()).hasSize(1);
    }

    @Test
    void databaseRejectsTamperingAndUnbalancedJournals() {
        assertThatThrownBy(() -> jdbc.update("UPDATE journal_entry SET amount = amount + 1"))
                .hasStackTraceContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("DELETE FROM journal")).hasStackTraceContaining("append-only");
        assertThatThrownBy(() -> jdbc.update("UPDATE ledger_account SET balance = balance + 1"))
                .hasStackTraceContaining("only through journal entries");
        assertThatThrownBy(() -> jdbc.execute(
                "INSERT INTO journal (id, type, business_ref) VALUES (gen_random_uuid(), 'FUND', gen_random_uuid())"))
                .hasStackTraceContaining("unbalanced journal");
    }

    /** The verifier must actually catch corruption: disable the protections, damage data, expect FAIL. */
    @Test
    void verifierDetectsCorruption() {
        UUID account = jdbc.queryForObject(
                "SELECT id FROM ledger_account WHERE owner_id = ? AND kind = 'CUSTOMER_AVAILABLE'", UUID.class, alice.id);
        corrupt("UPDATE ledger_account SET balance = balance + 7 WHERE id = '" + account + "'");
        try {
            JsonNode report = verification();
            assertThat(report.get("status").asText()).isEqualTo("FAIL");
            assertThat(report.toString()).contains(account.toString());
        } finally {
            corrupt("UPDATE ledger_account SET balance = balance - 7 WHERE id = '" + account + "'");
        }
    }

    private void corrupt(String sql) {
        // One connection: the setting is session-local and reset before the connection returns to the pool.
        jdbc.execute((java.sql.Connection c) -> {
            try (var s = c.createStatement()) {
                s.execute("SET session_replication_role = replica");
                s.execute(sql);
                s.execute("SET session_replication_role = origin");
            }
            return null;
        });
    }

    private JsonNode verification() {
        return ok(get("/api/verification", admin));
    }

    private <T> List<T> parallel(int n, Callable<T> task) {
        try (var pool = Executors.newFixedThreadPool(n)) {
            return pool.invokeAll(IntStream.range(0, n).mapToObj(i -> task).toList()).stream().map(f -> {
                try {
                    return f.get();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }).toList();
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private User user(String role) {
        String name = "u" + UUID.randomUUID().toString().substring(0, 12);
        ok(post("/api/admin/users", admin, null, Map.of("username", name, "password", PASSWORD, "role", role)));
        JsonNode login = login(name, PASSWORD);
        return new User(UUID.fromString(login.get("userId").asText()), login.get("token").asText());
    }

    private JsonNode login(String name, String password) {
        return ok(post("/api/auth/login", null, null, Map.of("username", name, "password", password)));
    }

    private String payment(long amount) {
        return ok(post("/api/payments", alice.token, key(),
                Map.of("merchantId", shop.id, "amountMinor", amount, "currency", "INR"))).get("id").asText();
    }

    private ResponseEntity<JsonNode> refund(String id, long amount, String key) {
        return post("/api/payments/" + id + "/refunds", shop.token, key, Map.of("amountMinor", amount, "reason", "test"));
    }

    private void assertWallet(User u, long available, long held) {
        JsonNode w = ok(get("/api/wallets/" + u.id, u.token));
        assertThat(w.get("availableMinor").asText()).isEqualTo(Long.toString(available));
        assertThat(w.get("heldMinor").asText()).isEqualTo(Long.toString(held));
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static JsonNode ok(ResponseEntity<JsonNode> r) {
        assertThat(r.getStatusCode().is2xxSuccessful()).as(r.toString()).isTrue();
        return r.getBody();
    }

    private ResponseEntity<JsonNode> get(String path, String token) {
        return exchange(HttpMethod.GET, path, token, null, null);
    }

    private ResponseEntity<JsonNode> post(String path, String token, String key, Object body) {
        return exchange(HttpMethod.POST, path, token, key, body);
    }

    private ResponseEntity<JsonNode> exchange(HttpMethod method, String path, String token, String key, Object body) {
        HttpHeaders h = new HttpHeaders();
        if (token != null) h.setBearerAuth(token);
        if (key != null) h.set("Idempotency-Key", key);
        return http.exchange(path, method, new HttpEntity<>(body, h), JsonNode.class);
    }
}
