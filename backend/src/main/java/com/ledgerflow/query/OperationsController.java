package com.ledgerflow.query;

import com.ledgerflow.common.ApiException;
import com.ledgerflow.identity.Caller;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class OperationsController {
    private static final String STAFF = "hasAnyRole('ADMIN','OPERATIONS','AUDITOR')";

    private final JdbcClient jdbc;
    private final Timeline timeline;

    OperationsController(JdbcClient jdbc, Timeline timeline, MeterRegistry metrics) {
        Gauge.builder("ledgerflow.outbox.backlog", () -> jdbc
                .sql("SELECT count(*) FROM outbox_event WHERE published_at IS NULL AND dead_at IS NULL")
                .query(Long.class).single()).register(metrics);
        this.jdbc = jdbc;
        this.timeline = timeline;
    }

    @GetMapping("/me")
    public Map<String, Object> me(Authentication auth) {
        return jdbc.sql("SELECT id::text, username, role FROM app_user WHERE id = ?")
                .param(Caller.of(auth).id()).query().singleRow();
    }

    /** Synthetic directory: active merchants and customers by id and username only. */
    @GetMapping("/directory")
    public List<Map<String, Object>> directory() {
        return jdbc.sql("""
                SELECT id::text, username, role FROM app_user
                WHERE role IN ('CUSTOMER','MERCHANT') AND status = 'ACTIVE' ORDER BY username LIMIT 200""")
                .query().listOfRows();
    }

    @GetMapping("/dashboard")
    public Map<String, Object> dashboard(Authentication auth) {
        Caller c = Caller.of(auth);
        var payments = jdbc.sql("""
                SELECT status, count(*) AS count, coalesce(sum(amount), 0)::text AS "amountMinor" FROM payment
                WHERE (:all OR customer_id = :me OR merchant_id = :me) GROUP BY status ORDER BY status""")
                .param("all", c.readsAll()).param("me", c.id()).query().listOfRows();
        var balances = jdbc.sql("""
                SELECT kind, balance::text AS "balanceMinor" FROM ledger_account WHERE owner_id = ? ORDER BY kind""")
                .param(c.id()).query().listOfRows();
        if (!c.readsAll()) {
            return Map.of("payments", payments, "balances", balances);
        }
        var system = jdbc.sql("""
                SELECT (SELECT count(*) FROM journal) AS journals,
                  (SELECT count(*) FROM outbox_event WHERE published_at IS NULL AND dead_at IS NULL) AS "outboxBacklog",
                  (SELECT count(*) FROM dead_letter) AS "deadLetters",
                  (SELECT count(*) FROM discrepancy WHERE status <> 'RESOLVED') AS "openDiscrepancies"
                """)
                .query().singleRow();
        return Map.of("payments", payments, "balances", balances, "system", system);
    }

    @GetMapping("/journals")
    @PreAuthorize(STAFF)
    public List<Map<String, Object>> journals(@RequestParam(defaultValue = "100") int limit) {
        return jdbc.sql("""
                SELECT j.id::text AS "journalId", j.type, j.business_ref::text AS "businessRef",
                  j.posted_at::text AS "postedAt", a.kind AS account, u.username AS owner, e.direction,
                  e.amount::text AS "amountMinor"
                FROM (SELECT * FROM journal ORDER BY posted_at DESC LIMIT ?) j
                JOIN journal_entry e ON e.journal_id = j.id JOIN ledger_account a ON a.id = e.account_id
                LEFT JOIN app_user u ON u.id = a.owner_id ORDER BY j.posted_at DESC, e.id""")
                .param(Math.clamp(limit, 1, 500)).query().listOfRows();
    }

    @GetMapping("/events")
    @PreAuthorize(STAFF)
    public Map<String, Object> events() {
        return Map.of(
                "outbox", jdbc.sql("""
                        SELECT o.id::text, o.type, o.aggregate_id::text AS "aggregateId",
                          o.correlation_id::text AS "correlationId", o.attempts, o.occurred_at::text AS "occurredAt",
                          CASE WHEN o.dead_at IS NOT NULL THEN 'DEAD' WHEN o.published_at IS NULL THEN 'PENDING'
                               WHEN l.event_id IS NULL THEN 'PUBLISHED' ELSE 'CONSUMED' END AS status,
                          o.last_error AS "lastError"
                        FROM outbox_event o LEFT JOIN event_log l ON l.event_id = o.id
                        ORDER BY o.occurred_at DESC LIMIT 100""").query().listOfRows(),
                "deadLetters", jdbc.sql("""
                        SELECT id, source, event_id::text AS "eventId", error, at::text AS at
                        FROM dead_letter ORDER BY id DESC LIMIT 100""").query().listOfRows());
    }

    /** Re-queues an outbox event. Consumers that already processed it ignore the redelivery. */
    @PostMapping("/events/{id}/replay")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATIONS')")
    @Transactional
    public void replay(@PathVariable UUID id, Authentication auth) {
        if (jdbc.sql("""
                UPDATE outbox_event SET published_at = NULL, dead_at = NULL, claimed_until = NULL, attempts = 0,
                  next_attempt_at = now() WHERE id = ?""").param(id).update() == 0) {
            throw ApiException.notFound();
        }
        jdbc.sql("INSERT INTO audit_event (actor_id, action, target_id) VALUES (?, 'EVENT_REPLAY', ?)")
                .params(Caller.of(auth).id(), id).update();
    }

    @GetMapping("/timeline/{id}")
    @PreAuthorize(STAFF)
    public List<Map<String, Object>> timeline(@PathVariable UUID id) {
        return timeline.of(id);
    }
}
