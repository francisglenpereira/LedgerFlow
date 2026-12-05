package com.ledgerflow.wallet;

import static com.ledgerflow.common.Money.str;

import com.ledgerflow.common.ApiException;
import com.ledgerflow.common.Idempotency;
import com.ledgerflow.common.Money;
import com.ledgerflow.identity.Caller;
import com.ledgerflow.ledger.Ledger;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/wallets")
class WalletController {
    private final JdbcClient jdbc;
    private final Ledger ledger;
    private final Idempotency idempotency;

    WalletController(JdbcClient jdbc, Ledger ledger, Idempotency idempotency) {
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.idempotency = idempotency;
    }

    record Fund(@NotNull @Min(1) @Max(Money.MAX) Long amountMinor) {}

    record Transfer(@NotNull UUID toCustomerId, @NotNull @Min(1) @Max(Money.MAX) Long amountMinor) {}

    record Receipt(UUID operationId, UUID journalId) {}

    record Wallet(String currency, String availableMinor, String heldMinor, String totalMinor) {}

    @PostMapping("/{customerId}/fund")
    @PreAuthorize("hasAnyRole('ADMIN','OPERATIONS')")
    public Receipt fund(@PathVariable UUID customerId, @Valid @RequestBody Fund body,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, Authentication auth) {
        Caller caller = Caller.of(auth);
        return idempotency.execute(caller.id(), "FUND:" + customerId, key, body, Receipt.class, () -> {
            requireActiveCustomer(customerId);
            UUID op = UUID.randomUUID();
            UUID journal = ledger.post("FUND", op, Ledger.SANDBOX_CASH,
                    ledger.account(customerId, "CUSTOMER_AVAILABLE"), body.amountMinor(), "WalletFunded");
            jdbc.sql("INSERT INTO audit_event (actor_id, action, target_id) VALUES (?, 'SANDBOX_FUNDING', ?)")
                    .params(caller.id(), customerId).update();
            return new Receipt(op, journal);
        });
    }

    @PostMapping("/transfers")
    @PreAuthorize("hasRole('CUSTOMER')")
    public Receipt transfer(@Valid @RequestBody Transfer body,
            @RequestHeader(value = "Idempotency-Key", required = false) String key, Authentication auth) {
        Caller caller = Caller.of(auth);
        return idempotency.execute(caller.id(), "TRANSFER", key, body, Receipt.class, () -> {
            if (body.toCustomerId().equals(caller.id())) {
                throw ApiException.unprocessable("Cannot transfer to yourself");
            }
            requireActiveCustomer(body.toCustomerId());
            UUID from = ledger.account(caller.id(), "CUSTOMER_AVAILABLE");
            UUID to = ledger.account(body.toCustomerId(), "CUSTOMER_AVAILABLE");
            ledger.lock(from, to);
            if (ledger.balance(from) < body.amountMinor()) {
                throw ApiException.unprocessable("INSUFFICIENT_FUNDS");
            }
            UUID op = UUID.randomUUID();
            return new Receipt(op, ledger.post("TRANSFER", op, from, to, body.amountMinor(), "WalletTransferCompleted"));
        });
    }

    @GetMapping("/{customerId}")
    public Wallet wallet(@PathVariable UUID customerId, Authentication auth) {
        requireReadable(customerId, Caller.of(auth));
        return jdbc.sql("""
                SELECT a.balance, h.balance FROM ledger_account a
                JOIN ledger_account h ON h.owner_id = a.owner_id AND h.kind = 'CUSTOMER_HELD'
                WHERE a.owner_id = ? AND a.kind = 'CUSTOMER_AVAILABLE'""")
                .param(customerId)
                .query((rs, n) -> new Wallet("INR", str(rs.getLong(1)), str(rs.getLong(2)),
                        str(Math.addExact(rs.getLong(1), rs.getLong(2)))))
                .optional().orElseThrow(ApiException::notFound);
    }

    @GetMapping("/{customerId}/history")
    public List<Map<String, Object>> history(@PathVariable UUID customerId, Authentication auth,
            @RequestParam(defaultValue = "50") int limit, @RequestParam(defaultValue = "0") int offset) {
        requireReadable(customerId, Caller.of(auth));
        return jdbc.sql("""
                SELECT j.id AS "journalId", j.type, j.posted_at::text AS "postedAt", a.kind AS account,
                       e.direction, e.amount::text AS "amountMinor"
                FROM journal_entry e JOIN journal j ON j.id = e.journal_id
                JOIN ledger_account a ON a.id = e.account_id
                WHERE a.owner_id = ? ORDER BY e.id DESC LIMIT ? OFFSET ?""")
                .params(customerId, Math.clamp(limit, 1, 200), Math.max(offset, 0))
                .query().listOfRows();
    }

    private void requireReadable(UUID customerId, Caller caller) {
        if (!caller.readsAll() && !caller.id().equals(customerId)) {
            throw ApiException.notFound();
        }
    }

    private void requireActiveCustomer(UUID id) {
        jdbc.sql("SELECT id FROM app_user WHERE id = ? AND role = 'CUSTOMER' AND status = 'ACTIVE'")
                .param(id).query(UUID.class).optional()
                .orElseThrow(() -> ApiException.unprocessable("Not an active customer"));
    }
}
