package com.ledgerflow.processor;

import com.ledgerflow.common.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
class ProcessorController {
    private final Processor processor;
    private final Webhooks webhooks;
    private final JdbcClient jdbc;

    ProcessorController(Processor processor, Webhooks webhooks, JdbcClient jdbc) {
        this.processor = processor;
        this.webhooks = webhooks;
        this.jdbc = jdbc;
    }

    record Plan(@NotNull UUID paymentId, @NotNull Processor.Behaviour behaviour) {}

    /** Unauthenticated by bearer token on purpose: the HMAC signature is the authentication. */
    @PostMapping("/api/webhooks/processor")
    Map<String, String> callback(@RequestHeader(value = "X-Timestamp", required = false) String timestamp,
            @RequestHeader(value = "X-Signature", required = false) String signature, @RequestBody String body) {
        if (body.length() > 4096) {
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "Too large");
        }
        return Map.of("outcome", webhooks.receive(timestamp, signature, body));
    }

    /** Choose how the simulator will treat a payment. Set it before capture. */
    @PostMapping("/api/processor/plans")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATIONS')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void plan(@Valid @RequestBody Plan body) {
        processor.plan(body.paymentId(), body.behaviour());
    }

    @GetMapping("/api/processor")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATIONS','AUDITOR')")
    public Map<String, Object> state() {
        return Map.of(
                "behaviours", List.of(Processor.Behaviour.values()),
                "settlements", rows("""
                        SELECT payment_id::text AS "paymentId", amount::text AS "amountMinor", status, attempts,
                          last_error AS "lastError", updated_at::text AS "updatedAt"
                        FROM settlement ORDER BY created_at DESC LIMIT 100"""),
                "records", rows("""
                        SELECT payment_id::text AS "paymentId", amount::text AS "amountMinor", status, at::text AS at
                        FROM processor_record ORDER BY id DESC LIMIT 100"""),
                "callbacks", rows("""
                        SELECT payment_id::text AS "paymentId", status, attempts, delivered_at::text AS "deliveredAt",
                          last_error AS "lastError", dead FROM processor_callback ORDER BY id DESC LIMIT 100"""),
                "webhooks", rows("""
                        SELECT payment_id::text AS "paymentId", status, outcome, detail, duplicates,
                          received_at::text AS "receivedAt" FROM webhook_event ORDER BY received_at DESC LIMIT 100"""));
    }

    private List<Map<String, Object>> rows(String sql) {
        return jdbc.sql(sql).query().listOfRows();
    }
}
