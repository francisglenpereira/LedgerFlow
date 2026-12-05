package com.ledgerflow.query;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Recorded rows only, ordered by their own timestamps. Ordering shows time, not proven causality. */
@Component
public class Timeline {
    private final JdbcClient jdbc;

    Timeline(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<Map<String, Object>> of(UUID id) {
        return jdbc.sql("""
                WITH refs AS (SELECT CAST(:id AS uuid) AS ref
                              UNION SELECT r.id FROM refund r WHERE r.payment_id = CAST(:id AS uuid))
                SELECT at::text AS at, stage, detail, correlation::text AS "correlationId" FROM (
                  SELECT created_at AS at, 'IDEMPOTENCY' AS stage, operation || ' key=' || idem_key AS detail,
                         NULL::uuid AS correlation FROM idempotency_record
                   WHERE operation LIKE '%:' || CAST(:id AS text) || '%' OR response LIKE '%' || CAST(:id AS text) || '%'
                  UNION ALL SELECT at, 'PAYMENT_STATE', coalesce(from_status, '-') || ' -> ' || to_status, NULL
                    FROM payment_transition WHERE payment_id = CAST(:id AS uuid)
                  UNION ALL SELECT j.posted_at, 'JOURNAL', j.type || ' ' || j.id || ' amount=' ||
                    (SELECT max(amount) FROM journal_entry e WHERE e.journal_id = j.id), NULL
                    FROM journal j JOIN refs ON refs.ref = j.business_ref
                  UNION ALL SELECT o.occurred_at, 'OUTBOX', o.type || ' ' || o.id, o.correlation_id
                    FROM outbox_event o JOIN refs ON refs.ref = o.aggregate_id
                  UNION ALL SELECT o.published_at, 'KAFKA_PUBLISHED', o.type || ' attempts=' || o.attempts, o.correlation_id
                    FROM outbox_event o JOIN refs ON refs.ref = o.aggregate_id WHERE o.published_at IS NOT NULL
                  UNION ALL SELECT l.consumed_at, 'CONSUMED', l.type, l.correlation_id
                    FROM event_log l JOIN refs ON refs.ref = l.aggregate_id
                  UNION ALL SELECT at, 'PROCESSOR', 'recorded ' || status || ' amount=' || amount, NULL
                    FROM processor_record WHERE payment_id = CAST(:id AS uuid)
                  UNION ALL SELECT delivered_at, 'CALLBACK_SENT', status || ' attempts=' || attempts, NULL
                    FROM processor_callback WHERE payment_id = CAST(:id AS uuid) AND delivered_at IS NOT NULL
                  UNION ALL SELECT received_at, 'WEBHOOK', status || ' ' || outcome || ' duplicates=' || duplicates, NULL
                    FROM webhook_event WHERE payment_id = CAST(:id AS uuid)
                  UNION ALL SELECT first_seen, 'RECONCILIATION', type || ' ' || status, NULL
                    FROM discrepancy WHERE subject_id = CAST(:id AS text)
                ) t ORDER BY t.at, stage""")
                .param("id", id).query().listOfRows();
    }
}
