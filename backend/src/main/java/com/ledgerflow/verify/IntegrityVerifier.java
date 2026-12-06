package com.ledgerflow.verify;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Independent, read-only accounting checks. Deliberately plain SQL over authoritative tables and
 * shares no code with the posting path. Each query returns the ids that violate an invariant.
 */
@RestController
public class IntegrityVerifier {

    public record Check(String name, long violations, List<String> sample) {
        public Check {
            sample = List.copyOf(sample);
        }
    }

    public record Report(String status, List<Check> checks) {
        public Report {
            checks = List.copyOf(checks);
        }
    }

    private static final Map<String, String> CHECKS = new LinkedHashMap<>();

    static {
        CHECKS.put("journals_balanced", """
                SELECT j.id FROM journal j LEFT JOIN journal_entry e ON e.journal_id = j.id GROUP BY j.id
                HAVING count(e.id) < 2 OR sum(CASE e.direction WHEN 'D' THEN e.amount ELSE -e.amount END) <> 0""");
        CHECKS.put("balances_match_journal", """
                SELECT a.id FROM ledger_account a LEFT JOIN journal_entry e ON e.account_id = a.id GROUP BY a.id
                HAVING a.balance <> coalesce(sum(CASE WHEN e.direction = a.normal_side THEN e.amount ELSE -e.amount END), 0)""");
        CHECKS.put("no_negative_balances", """
                SELECT a.id FROM ledger_account a JOIN journal_entry e ON e.account_id = a.id GROUP BY a.id
                HAVING sum(CASE WHEN e.direction = a.normal_side THEN e.amount ELSE -e.amount END) < 0""");
        CHECKS.put("no_duplicate_postings", """
                SELECT business_ref FROM journal GROUP BY type, business_ref HAVING count(*) > 1""");
        CHECKS.put("refunds_within_capture", """
                SELECT p.id FROM payment p LEFT JOIN refund r ON r.payment_id = p.id GROUP BY p.id
                HAVING coalesce(sum(r.amount), 0) > p.amount OR coalesce(sum(r.amount), 0) <> p.refunded_amount""");
        CHECKS.put("refunds_posted", """
                SELECT r.id FROM refund r WHERE NOT EXISTS (
                  SELECT 1 FROM journal j JOIN journal_entry e ON e.journal_id = j.id AND e.direction = 'D'
                  WHERE j.type = 'REFUND' AND j.business_ref = r.id AND e.amount = r.amount)""");
        CHECKS.put("payment_postings_match_state", """
                WITH f AS (
                  SELECT p.id, p.status,
                    EXISTS (SELECT 1 FROM journal WHERE type = 'AUTH' AND business_ref = p.id) AS auth,
                    EXISTS (SELECT 1 FROM journal WHERE type = 'CAPTURE' AND business_ref = p.id) AS cap,
                    EXISTS (SELECT 1 FROM journal WHERE type = 'RELEASE' AND business_ref = p.id) AS rel
                  FROM payment p)
                SELECT id FROM f WHERE NOT CASE
                  WHEN status IN ('CREATED','DECLINED') THEN NOT auth AND NOT cap AND NOT rel
                  WHEN status = 'AUTHORIZED' THEN auth AND NOT cap AND NOT rel
                  WHEN status IN ('CAPTURED','PARTIALLY_REFUNDED','REFUNDED') THEN auth AND cap AND NOT rel
                  ELSE NOT cap AND auth = rel END""");
        CHECKS.put("posting_amounts_match_payment", """
                SELECT p.id FROM payment p
                JOIN journal j ON j.business_ref = p.id
                JOIN journal_entry e ON e.journal_id = j.id AND e.direction = 'D'
                WHERE e.amount <> p.amount""");
        CHECKS.put("holds_match_authorizations", """
                SELECT a.owner_id FROM ledger_account a WHERE a.kind = 'CUSTOMER_HELD' AND
                  (SELECT coalesce(sum(CASE e.direction WHEN 'C' THEN e.amount ELSE -e.amount END), 0)
                     FROM journal_entry e WHERE e.account_id = a.id)
                  <> (SELECT coalesce(sum(amount), 0) FROM payment WHERE customer_id = a.owner_id AND status = 'AUTHORIZED')""");
        CHECKS.put("money_supply_matches_funding", """
                SELECT 'SANDBOX' WHERE
                  (SELECT coalesce(sum(CASE WHEN e.direction = a.normal_side THEN e.amount ELSE -e.amount END), 0)
                     FROM journal_entry e JOIN ledger_account a ON a.id = e.account_id WHERE a.classification = 'LIABILITY')
                  <> (SELECT coalesce(sum(e.amount), 0) FROM journal_entry e JOIN journal j ON j.id = e.journal_id
                       WHERE j.type = 'FUND' AND e.direction = 'D')""");
        CHECKS.put("journals_have_outbox_event", """
                SELECT j.id FROM journal j WHERE NOT EXISTS (SELECT 1 FROM outbox_event o WHERE o.journal_id = j.id)""");
    }

    private final JdbcClient jdbc;
    private final MeterRegistry metrics;

    IntegrityVerifier(JdbcClient jdbc, MeterRegistry metrics) {
        this.jdbc = jdbc;
        this.metrics = metrics;
    }

    /** One REPEATABLE READ snapshot, so concurrent traffic cannot produce false mismatches. */
    @GetMapping("/api/verification")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATIONS','AUDITOR')")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Report report() {
        return verify();
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Report verify() {
        Report report = run(jdbc);
        if (!report.status().equals("PASS")) {
            metrics.counter("ledgerflow.verification.failures").increment();
        }
        return report;
    }

    /** Runs the checks on any connection (LedgerProof uses this inside a rolled-back transaction). */
    public static Report run(JdbcClient on) {
        List<Check> results = new ArrayList<>();
        CHECKS.forEach((name, sql) -> {
            List<String> bad = on.sql(sql).query(String.class).list();
            results.add(new Check(name, bad.size(), bad.stream().limit(10).toList()));
        });
        boolean pass = results.stream().allMatch(c -> c.violations() == 0);
        return new Report(pass ? "PASS" : "FAIL", results);
    }
}
