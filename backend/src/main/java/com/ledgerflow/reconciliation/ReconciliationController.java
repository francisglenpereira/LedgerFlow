package com.ledgerflow.reconciliation;

import com.ledgerflow.common.ApiException;
import com.ledgerflow.identity.Caller;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/reconciliation")
class ReconciliationController {
    private final Reconciliation reconciliation;
    private final JdbcClient jdbc;

    ReconciliationController(Reconciliation reconciliation, JdbcClient jdbc) {
        this.reconciliation = reconciliation;
        this.jdbc = jdbc;
    }

    record Note(@NotBlank @Size(max = 500) String note) {}

    @PostMapping("/runs")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATIONS')")
    public List<Reconciliation.Finding> run() {
        return reconciliation.run(null);
    }

    @GetMapping("/discrepancies")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATIONS','AUDITOR')")
    public List<Map<String, Object>> list() {
        return jdbc.sql("""
                SELECT id::text, type, severity, subject_id AS "subjectId", status, evidence,
                  next_action AS "nextAction", note, first_seen::text AS "firstSeen"
                FROM discrepancy ORDER BY (status = 'RESOLVED'), first_seen DESC LIMIT 200""")
                .query().listOfRows();
    }

    /** Records that someone is handling it. Only a later run, seeing the condition gone, resolves it. */
    @PostMapping("/discrepancies/{id}/acknowledge")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATIONS')")
    @Transactional
    public void acknowledge(@PathVariable UUID id, @Valid @RequestBody Note body, Authentication auth) {
        if (jdbc.sql("UPDATE discrepancy SET status = 'ACKNOWLEDGED', note = ? WHERE id = ? AND status <> 'RESOLVED'")
                .params(body.note(), id).update() == 0) {
            throw ApiException.notFound();
        }
        jdbc.sql("INSERT INTO audit_event (actor_id, action, target_id) VALUES (?, 'DISCREPANCY_ACKNOWLEDGED', ?)")
                .params(Caller.of(auth).id(), id).update();
    }
}
