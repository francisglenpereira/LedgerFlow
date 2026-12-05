package com.ledgerflow.reconciliation;

import com.ledgerflow.verify.IntegrityVerifier;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Compares ledger, payment state, processor statement and event records. Read-only with respect to financial
 * data: it only records discrepancies. Corrections go through the normal journal-posting operations.
 */
@Service
public class Reconciliation {

    public record Finding(String type, String severity, String subjectId, String evidence, String nextAction) {}

    private record Rule(String type, String severity, String nextAction, String sql) {}

    /** Each query returns (subject_id, evidence). :grace is in seconds. */
    private static final List<Rule> RULES = List.of(
            new Rule("CAPTURE_WITHOUT_SETTLEMENT", "HIGH", "Check outbox and consumer; replay the PaymentCaptured event.", """
                    SELECT p.id::text, 'captured, no settlement record' FROM payment p
                    JOIN journal j ON j.type = 'CAPTURE' AND j.business_ref = p.id
                    WHERE j.posted_at < now() - make_interval(secs => :grace)
                      AND NOT EXISTS (SELECT 1 FROM settlement s WHERE s.payment_id = p.id)"""),
            new Rule("SETTLEMENT_PENDING", "MEDIUM", "Wait for or re-request the processor callback.", """
                    SELECT payment_id::text, 'status ' || status || ', attempts ' || attempts FROM settlement
                    WHERE status IN ('PENDING','ACCEPTED') AND created_at < now() - make_interval(secs => :grace)"""),
            new Rule("SETTLEMENT_FAILED", "HIGH", "Merchant issues a refund (a balanced compensating journal).", """
                    SELECT s.payment_id::text, 'processor outcome ' || s.status FROM settlement s
                    JOIN payment p ON p.id = s.payment_id
                    WHERE s.status IN ('DECLINED','FAILED') AND p.status <> 'REFUNDED'"""),
            new Rule("UNKNOWN_PROCESSOR_TRANSACTION", "CRITICAL", "Escalate: processor reports money we never captured.", """
                    SELECT r.payment_id::text, 'processor record without captured payment' FROM processor_record r
                    WHERE NOT EXISTS (SELECT 1 FROM journal j WHERE j.type = 'CAPTURE' AND j.business_ref = r.payment_id)"""),
            new Rule("DUPLICATE_PROCESSOR_TRANSACTION", "CRITICAL", "Dispute the duplicate with the processor.", """
                    SELECT payment_id::text, count(*) || ' processor records' FROM processor_record
                    GROUP BY payment_id HAVING count(*) > 1"""),
            new Rule("AMOUNT_MISMATCH", "CRITICAL", "Investigate statement; adjust only via an authorized journal.", """
                    SELECT p.id::text, 'ledger ' || p.amount || ' vs processor ' || r.amount
                    FROM payment p JOIN processor_record r ON r.payment_id = p.id WHERE r.amount <> p.amount"""),
            new Rule("MISSING_AT_PROCESSOR", "CRITICAL", "Request the processor's record; do not pay out.", """
                    SELECT s.payment_id::text, 'internally SETTLED, absent from statement' FROM settlement s
                    WHERE s.status = 'SETTLED' AND NOT EXISTS
                      (SELECT 1 FROM processor_record r WHERE r.payment_id = s.payment_id)"""),
            new Rule("STATUS_MISMATCH", "HIGH", "Compare callbacks with the statement and request redelivery.", """
                    SELECT s.payment_id::text, 'internal ' || s.status || ' vs processor ' || r.status
                    FROM settlement s JOIN processor_record r ON r.payment_id = s.payment_id
                    WHERE s.status <> r.status AND s.created_at < now() - make_interval(secs => :grace)"""),
            new Rule("FAILED_CALLBACK", "HIGH", "Fix the receiver and redeliver the callback.", """
                    SELECT payment_id::text, status || ' callback undelivered: ' || coalesce(last_error, 'pending')
                    FROM processor_callback
                    WHERE delivered_at IS NULL AND (dead OR deliver_at < now() - make_interval(secs => :grace))"""),
            new Rule("UNEXPECTED_TRANSITION", "HIGH", "Review the rejected callback.", """
                    SELECT event_id::text, 'payment ' || payment_id || ': ' || detail FROM webhook_event
                    WHERE outcome = 'REJECTED'"""),
            new Rule("EVENT_NOT_PUBLISHED", "MEDIUM", "Check the broker; replay dead events.", """
                    SELECT id::text, type || ' unpublished after ' || attempts || ' attempts' FROM outbox_event
                    WHERE published_at IS NULL
                      AND (dead_at IS NOT NULL OR occurred_at < now() - make_interval(secs => :grace))"""),
            new Rule("EVENT_NOT_CONSUMED", "MEDIUM", "Check consumer and dead letters; replay the event.", """
                    SELECT o.id::text, o.type || ' published but not consumed' FROM outbox_event o
                    WHERE o.published_at < now() - make_interval(secs => :grace)
                      AND NOT EXISTS (SELECT 1 FROM event_log l WHERE l.event_id = o.id)"""));

    private final JdbcClient jdbc;
    private final IntegrityVerifier verifier;
    private final Duration grace;

    Reconciliation(JdbcClient jdbc, IntegrityVerifier verifier, MeterRegistry metrics,
            @Value("${ledgerflow.reconciliation.grace}") Duration grace) {
        this.jdbc = jdbc;
        this.verifier = verifier;
        this.grace = grace;
        Gauge.builder("ledgerflow.discrepancies.open",
                () -> jdbc.sql("SELECT count(*) FROM discrepancy WHERE status <> 'RESOLVED'").query(Long.class).single())
                .register(metrics);
    }

    /** @param graceOverride null uses the configured settling window */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public List<Finding> run(Duration graceOverride) {
        double seconds = (graceOverride == null ? grace : graceOverride).toMillis() / 1000.0;
        List<Finding> found = new ArrayList<>();
        for (Rule rule : RULES) {
            var statement = jdbc.sql(rule.sql);
            if (rule.sql.contains(":grace")) {
                statement = statement.param("grace", seconds);
            }
            found.addAll(statement.query((rs, n) ->
                    new Finding(rule.type, rule.severity, rs.getString(1), rs.getString(2), rule.nextAction)).list());
        }
        verifier.verify().checks().stream().filter(c -> c.violations() > 0).forEach(c -> found.add(new Finding(
                "LEDGER_INTEGRITY", "CRITICAL", c.name(), c.violations() + " violations: " + c.sample(),
                "Stop payouts and investigate. Never edit the journal.")));
        for (Finding f : found) {
            jdbc.sql("""
                    INSERT INTO discrepancy (id, type, severity, subject_id, evidence, next_action)
                    VALUES (?, ?, ?, ?, ?, ?)
                    ON CONFLICT (type, subject_id) WHERE status <> 'RESOLVED'
                    DO UPDATE SET evidence = excluded.evidence, last_seen = now()""")
                    .params(UUID.randomUUID(), f.type, f.severity, f.subjectId, f.evidence, f.nextAction).update();
        }
        // Anything not seen in this run is no longer observable.
        jdbc.sql("""
                UPDATE discrepancy SET status = 'RESOLVED', resolved_at = now()
                WHERE status <> 'RESOLVED' AND last_seen < now()""").update();
        return found;
    }
}
