package com.ledgerflow.lab;

import com.ledgerflow.event.FaultInjector;
import com.ledgerflow.processor.Processor;
import com.ledgerflow.processor.Processor.Behaviour;
import com.ledgerflow.reconciliation.Reconciliation;
import com.ledgerflow.verify.IntegrityVerifier;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.stereotype.Component;

@Component
class LabScenarios {

    enum Fault { REAL_CONCURRENCY, SIMULATED_PROCESSOR, SIMULATED_APPLICATION, ISOLATED_DATABASE_TAMPERING }

    record Scenario(String id, String title, Fault faultType, String injects, boolean needsEvents,
                    Consumer<LabRun> body) {}

    private final JdbcClient jdbc;
    private final FaultInjector faults;
    private final Processor processor;
    private final Reconciliation reconciliation;
    private final IntegrityVerifier verifier;
    private final String url;
    private final String owner;
    private final String ownerPassword;

    LabScenarios(JdbcClient jdbc, FaultInjector faults, Processor processor, Reconciliation reconciliation,
            IntegrityVerifier verifier, @Value("${spring.datasource.url}") String url,
            @Value("${ledgerflow.lab.owner-user}") String owner,
            @Value("${ledgerflow.lab.owner-password}") String ownerPassword) {
        this.jdbc = jdbc;
        this.faults = faults;
        this.processor = processor;
        this.reconciliation = reconciliation;
        this.verifier = verifier;
        this.url = url;
        this.owner = owner;
        this.ownerPassword = ownerPassword;
    }

    List<Scenario> all() {
        return List.of(
                new Scenario("duplicate-payment", "Duplicate payment requests", Fault.REAL_CONCURRENCY,
                        "10 concurrent authorize and 10 concurrent capture calls reusing one Idempotency-Key.", false,
                        this::duplicatePayment),
                new Scenario("concurrent-insufficient-funds", "Concurrent transfers, insufficient funds",
                        Fault.REAL_CONCURRENCY, "Two simultaneous transfers of 700 from a wallet holding 1000.", false,
                        this::concurrentTransfers),
                new Scenario("duplicate-refund", "Duplicate and competing refunds", Fault.REAL_CONCURRENCY,
                        "8 refunds with one key, then 8 with different keys, against a 500 capture.", false,
                        this::duplicateRefund),
                new Scenario("processor-timeout", "Processor timeout then success", Fault.SIMULATED_PROCESSOR,
                        "The simulator performs the settlement but loses the first response.", true,
                        r -> settle(r, Behaviour.TIMEOUT_THEN_SUCCESS)),
                new Scenario("duplicate-webhook", "Duplicate webhook delivery", Fault.SIMULATED_PROCESSOR,
                        "The simulator delivers the final callback twice.", true,
                        r -> settle(r, Behaviour.DUPLICATE_CALLBACK)),
                new Scenario("publisher-interruption", "Outbox publisher interruption", Fault.SIMULATED_APPLICATION,
                        "Publisher paused, then a simulated crash after broker ack but before marking published. "
                                + "In-process hooks, not a broker outage.", true, this::publisherInterruption),
                new Scenario("consumer-retry", "Consumer failure and redelivery", Fault.SIMULATED_APPLICATION,
                        "The consumer throws twice before its transaction commits.", true, this::consumerRetry),
                new Scenario("out-of-order", "Out-of-order and delayed callbacks", Fault.SIMULATED_PROCESSOR,
                        "SETTLED arrives before ACCEPTED; a second payment's callbacks are delayed.", true,
                        this::outOfOrder),
                new Scenario("reconciliation-mismatch", "Processor statement mismatch", Fault.SIMULATED_PROCESSOR,
                        "The simulated processor statement amount is altered by 100 paise.", true, this::mismatch),
                new Scenario("ledger-tampering", "Ledger integrity violation (rolled back)",
                        Fault.ISOLATED_DATABASE_TAMPERING,
                        "The runtime role tries to edit the ledger; then the lab database owner corrupts a balance "
                                + "inside a transaction that is rolled back.", false, this::tamper));
    }

    private void duplicatePayment(LabRun r) {
        UUID p = r.newPayment(400);
        for (String action : List.of("authorize", "capture")) {
            String key = LabRun.key();
            var user = action.equals("authorize") ? r.customer : r.merchant;
            var responses = r.parallel(10, () -> r.post("/api/payments/" + p + "/" + action, user, key, null));
            r.expect(action + ": all duplicates succeed with the stored result", 10,
                    responses.stream().filter(x -> x.status() == 200).count());
        }
        r.expect("journals posted for payment (AUTH + CAPTURE)", 2L,
                count("SELECT count(*) FROM journal WHERE business_ref = ?", p));
        r.expect("customer available balance", 600L, balance(r.customer.id(), "CUSTOMER_AVAILABLE"));
        r.expect("merchant balance", 400L, balance(r.merchant.id(), "MERCHANT_PAYABLE"));
    }

    private void concurrentTransfers(LabRun r) {
        var responses = r.parallel(2, () -> r.post("/api/wallets/transfers", r.customer, LabRun.key(),
                Map.of("toCustomerId", r.other.id(), "amountMinor", 700)));
        r.expect("response codes", "[200, 422]", responses.stream().map(LabRun.Response::status).sorted().toList());
        r.expect("sender balance", 300L, balance(r.customer.id(), "CUSTOMER_AVAILABLE"));
        r.expect("receiver balance", 700L, balance(r.other.id(), "CUSTOMER_AVAILABLE"));
    }

    private void duplicateRefund(LabRun r) {
        UUID p = r.newPayment(500);
        r.authorize(p);
        r.capture(p);
        String key = LabRun.key();
        r.parallel(8, () -> r.refund(p, 200, key));
        r.expect("refunds after 8 identical requests", 1L, count("SELECT count(*) FROM refund WHERE payment_id = ?", p));
        r.parallel(8, () -> r.refund(p, 200, LabRun.key()));
        r.expect("refunds after 8 competing requests", 2L, count("SELECT count(*) FROM refund WHERE payment_id = ?", p));
        r.expect("merchant balance", 100L, balance(r.merchant.id(), "MERCHANT_PAYABLE"));
    }

    private void settle(LabRun r, Behaviour behaviour) {
        UUID p = captured(r, behaviour);
        r.await("settlement SETTLED", () -> "SETTLED".equals(settlement(p)) && callbacksDone(p));
        r.expect("settlement status", "SETTLED", settlement(p));
        r.expect("processor transactions", 1L, count("SELECT count(*) FROM processor_record WHERE payment_id = ?", p));
        r.expect("SETTLED callbacks applied", 1L, count(
                "SELECT count(*) FROM webhook_event WHERE payment_id = ? AND status = 'SETTLED' AND outcome = 'APPLIED'", p));
        if (behaviour == Behaviour.TIMEOUT_THEN_SUCCESS) {
            r.expect("submission was retried", true,
                    count("SELECT attempts FROM settlement WHERE payment_id = ?", p) >= 2);
        } else {
            r.expect("duplicate deliveries recognised", 1L,
                    count("SELECT sum(duplicates) FROM webhook_event WHERE payment_id = ?", p));
        }
    }

    private void publisherInterruption(LabRun r) {
        faults.pausePublisher(true);
        UUID p = r.newPayment(300);
        r.authorize(p);
        r.capture(p);
        r.expect("events held in outbox while publisher is paused", 2L, unpublished(p));
        r.expect("no settlement yet", null, settlement(p));
        faults.crashPublisherAfterSend(1);
        faults.pausePublisher(false);
        r.step("publisher resumed");
        r.await("recovery to SETTLED", () -> "SETTLED".equals(settlement(p)) && unpublished(p) == 0);
        r.expect("at least one event was sent more than once", true,
                count("SELECT max(attempts) FROM outbox_event WHERE aggregate_id = ?", p) >= 2);
        r.expect("each event processed once", 2L, count("SELECT count(*) FROM event_log WHERE aggregate_id = ?", p));
        r.expect("one settlement", 1L, count("SELECT count(*) FROM settlement WHERE payment_id = ?", p));
    }

    private void consumerRetry(LabRun r) {
        faults.failConsumer(2);
        UUID p = r.newPayment(250);
        r.authorize(p);
        r.capture(p);
        r.await("redelivery and SETTLED", () -> "SETTLED".equals(settlement(p))
                && count("SELECT count(*) FROM event_log WHERE aggregate_id = ?", p) == 2);
        r.expect("injected failures consumed", 0, faults.pendingConsumerFailures());
        r.expect("each event processed once", 2L, count("SELECT count(*) FROM event_log WHERE aggregate_id = ?", p));
        r.expect("one processor transaction", 1L,
                count("SELECT count(*) FROM processor_record WHERE payment_id = ?", p));
    }

    private void outOfOrder(LabRun r) {
        UUID p = captured(r, Behaviour.OUT_OF_ORDER);
        UUID late = captured(r, Behaviour.DELAYED);
        r.await("both settled and all callbacks delivered", () -> "SETTLED".equals(settlement(p))
                && "SETTLED".equals(settlement(late)) && callbacksDone(p) && callbacksDone(late));
        r.expect("late ACCEPTED ignored as stale", 1L, count(
                "SELECT count(*) FROM webhook_event WHERE payment_id = ? AND status = 'ACCEPTED' AND outcome = 'STALE'", p));
        r.expect("out-of-order payment final status", "SETTLED", settlement(p));
        r.expect("delayed payment final status", "SETTLED", settlement(late));
    }

    private void mismatch(LabRun r) {
        UUID p = captured(r, Behaviour.SUCCESS);
        r.await("settlement SETTLED", () -> "SETTLED".equals(settlement(p)) && callbacksDone(p));
        long journals = count("SELECT count(*) FROM journal WHERE business_ref = ?", p);
        jdbc.sql("UPDATE processor_record SET amount = amount + 100 WHERE payment_id = ?").param(p).update();
        r.step("altered simulated processor statement");
        r.expect("mismatch detected", true, found(p, "AMOUNT_MISMATCH"));
        r.expect("reconciliation posted no journal", journals,
                count("SELECT count(*) FROM journal WHERE business_ref = ?", p));
        jdbc.sql("UPDATE processor_record SET amount = amount - 100 WHERE payment_id = ?").param(p).update();
        r.step("processor issued a corrected statement");
        r.expect("mismatch cleared", false, found(p, "AMOUNT_MISMATCH"));
    }

    private void tamper(LabRun r) {
        for (String sql : List.of("UPDATE journal_entry SET amount = amount + 1",
                "UPDATE ledger_account SET balance = balance + 1", "DELETE FROM journal")) {
            String observed = "ALLOWED";
            try {
                jdbc.sql(sql).update();
            } catch (DataAccessException e) {
                observed = "REJECTED";
            }
            r.expect("runtime role: " + sql, "REJECTED", observed);
        }
        if (owner.isBlank()) {
            r.incomplete = true;
            r.step("no lab owner credentials configured; corruption demonstration skipped");
            return;
        }
        try (var c = DriverManager.getConnection(url, owner, ownerPassword)) {
            c.setAutoCommit(false);
            try {
                var own = JdbcClient.create(new SingleConnectionDataSource(c, true));
                own.sql("SET LOCAL session_replication_role = replica").update();
                own.sql("UPDATE ledger_account SET balance = balance + 100 "
                        + "WHERE owner_id = ? AND kind = 'CUSTOMER_AVAILABLE'").param(r.customer.id()).update();
                r.step("owner added 100 paise to a balance without a journal (uncommitted)");
                var report = IntegrityVerifier.run(own);
                r.expect("verifier on corrupted snapshot", "FAIL", report.status());
                r.expect("balances_match_journal violated", true, report.checks().stream()
                        .anyMatch(x -> x.name().equals("balances_match_journal") && x.violations() > 0));
            } finally {
                c.rollback();
                r.step("corruption rolled back");
            }
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        r.expect("verifier after rollback", "PASS", verifier.verify().status());
    }

    private UUID captured(LabRun r, Behaviour behaviour) {
        UUID p = r.newPayment(200);
        processor.plan(p, behaviour);
        r.step("processor behaviour " + behaviour);
        r.authorize(p);
        r.capture(p);
        return p;
    }

    private boolean found(UUID payment, String type) {
        return reconciliation.run(Duration.ZERO).stream()
                .anyMatch(f -> f.subjectId().equals(payment.toString()) && f.type().equals(type));
    }

    private String settlement(UUID p) {
        return jdbc.sql("SELECT status FROM settlement WHERE payment_id = ?").param(p).query(String.class)
                .optional().orElse(null);
    }

    private boolean callbacksDone(UUID p) {
        return count("SELECT count(*) FROM processor_callback WHERE payment_id = ? AND delivered_at IS NULL", p) == 0;
    }

    private long unpublished(UUID p) {
        return count("SELECT count(*) FROM outbox_event WHERE aggregate_id = ? AND published_at IS NULL", p);
    }

    long balance(UUID owner, String kind) {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE owner_id = ? AND kind = ?")
                .params(owner, kind).query(Long.class).single();
    }

    private long count(String sql, UUID id) {
        return jdbc.sql("SELECT coalesce((" + sql + "), 0)").param(id).query(Long.class).single();
    }
}
