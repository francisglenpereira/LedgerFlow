package com.ledgerflow.payment;

import static com.ledgerflow.common.Money.str;

import com.ledgerflow.common.ApiException;
import com.ledgerflow.common.Correlation;
import com.ledgerflow.identity.Caller;
import com.ledgerflow.ledger.Ledger;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Every mutation locks the payment row first, then ledger accounts in id order. */
@Service
@Transactional
public class PaymentService {

    public record Payment(UUID id, UUID customerId, UUID merchantId, String amountMinor, String refundedMinor,
                          String currency, String status, String failureReason, String expiresAt) {}

    public record Refund(UUID id, UUID paymentId, String amountMinor, String reason, String status) {}

    private record Row(UUID id, UUID customer, UUID merchant, long amount, long refunded, String status,
                       String failure, Instant expires) {
        Payment view() {
            return new Payment(id, customer, merchant, str(amount), str(refunded), "INR", status, failure,
                    expires.toString());
        }
    }

    private final JdbcClient jdbc;
    private final Ledger ledger;
    private final Duration ttl;
    private final MeterRegistry metrics;

    PaymentService(JdbcClient jdbc, Ledger ledger, MeterRegistry metrics,
            @Value("${ledgerflow.authorization-ttl}") Duration ttl) {
        this.metrics = metrics;
        this.jdbc = jdbc;
        this.ledger = ledger;
        this.ttl = ttl;
    }

    public Payment create(Caller customer, UUID merchant, long amount) {
        jdbc.sql("SELECT id FROM app_user WHERE id = ? AND role = 'MERCHANT' AND status = 'ACTIVE'")
                .param(merchant).query(UUID.class).optional()
                .orElseThrow(() -> ApiException.unprocessable("Not an active merchant"));
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO payment (id, customer_id, merchant_id, amount, status, expires_at)
                VALUES (?, ?, ?, ?, 'CREATED', ?)""")
                .params(id, customer.id(), merchant, amount, Timestamp.from(Instant.now().plus(ttl))).update();
        return find(id, false).view();
    }

    /** Insufficient funds is a definitive, committed DECLINED outcome. */
    public Payment authorize(Caller caller, UUID id) {
        Row p = find(id, true);
        requireParty(caller.id().equals(p.customer));
        require(p, "CREATED");
        requireUnexpired(p);
        UUID available = ledger.account(p.customer, "CUSTOMER_AVAILABLE");
        UUID held = ledger.account(p.customer, "CUSTOMER_HELD");
        ledger.lock(available, held);
        if (ledger.balance(available) < p.amount) {
            setStatus(id, "DECLINED", "INSUFFICIENT_FUNDS");
            event(id, "PaymentDeclined");
        } else {
            ledger.post("AUTH", id, available, held, p.amount, "PaymentAuthorized");
            setStatus(id, "AUTHORIZED", null);
        }
        return find(id, false).view();
    }

    public Payment capture(Caller caller, UUID id) {
        Row p = find(id, true);
        requireParty(caller.id().equals(p.merchant));
        require(p, "AUTHORIZED");
        requireUnexpired(p);
        ledger.post("CAPTURE", id, ledger.account(p.customer, "CUSTOMER_HELD"),
                ledger.account(p.merchant, "MERCHANT_PAYABLE"), p.amount, "PaymentCaptured");
        setStatus(id, "CAPTURED", null);
        return find(id, false).view();
    }

    public Payment cancel(Caller caller, UUID id) {
        Row p = find(id, true);
        requireParty(caller.id().equals(p.customer) || caller.id().equals(p.merchant));
        require(p, "CREATED", "AUTHORIZED");
        release(p, "CANCELLED", "PaymentCancelled");
        return find(id, false).view();
    }

    /** Refunds come only from the merchant's ledger balance; money is never created to cover one. */
    public Refund refund(Caller caller, UUID id, long amount, String reason) {
        Row p = find(id, true);
        requireParty(caller.id().equals(p.merchant));
        require(p, "CAPTURED", "PARTIALLY_REFUNDED");
        if (amount > p.amount - p.refunded) {
            throw ApiException.unprocessable("REFUND_EXCEEDS_CAPTURED_AMOUNT");
        }
        UUID payable = ledger.account(p.merchant, "MERCHANT_PAYABLE");
        UUID available = ledger.account(p.customer, "CUSTOMER_AVAILABLE");
        ledger.lock(payable, available);
        if (ledger.balance(payable) < amount) {
            throw ApiException.unprocessable("MERCHANT_INSUFFICIENT_FUNDS");
        }
        UUID refundId = UUID.randomUUID();
        jdbc.sql("INSERT INTO refund (id, payment_id, amount, reason, status) VALUES (?, ?, ?, ?, 'COMPLETED')")
                .params(refundId, id, amount, reason).update();
        ledger.post("REFUND", refundId, payable, available, amount, "RefundCompleted");
        long total = Math.addExact(p.refunded, amount);
        jdbc.sql("UPDATE payment SET refunded_amount = ?, status = ? WHERE id = ?")
                .params(total, total == p.amount ? "REFUNDED" : "PARTIALLY_REFUNDED", id).update();
        return new Refund(refundId, id, str(amount), reason, "COMPLETED");
    }

    @Scheduled(fixedDelayString = "${ledgerflow.expiry-sweep}")
    public void expireDue() {
        jdbc.sql("""
                SELECT * FROM payment WHERE status IN ('CREATED','AUTHORIZED') AND expires_at <= now()
                ORDER BY expires_at LIMIT 100 FOR UPDATE SKIP LOCKED""")
                .query(PaymentService::map).list()
                .forEach(p -> release(p, "EXPIRED", "PaymentExpired"));
    }

    @Transactional(readOnly = true)
    public Payment get(Caller caller, UUID id) {
        Row p = find(id, false);
        requireParty(caller.readsAll() || caller.id().equals(p.customer) || caller.id().equals(p.merchant));
        return p.view();
    }

    @Transactional(readOnly = true)
    public List<Payment> list(Caller caller, String status, int limit, int offset) {
        return jdbc.sql("""
                SELECT * FROM payment
                WHERE (:all OR customer_id = :me OR merchant_id = :me)
                  AND (CAST(:status AS text) IS NULL OR status = :status)
                ORDER BY created_at DESC, id LIMIT :limit OFFSET :offset""")
                .param("all", caller.readsAll()).param("me", caller.id()).param("status", status)
                .param("limit", Math.clamp(limit, 1, 200)).param("offset", Math.max(offset, 0))
                .query(PaymentService::map).list().stream().map(Row::view).toList();
    }

    private void release(Row p, String status, String eventType) {
        if (p.status.equals("AUTHORIZED")) {
            ledger.post("RELEASE", p.id, ledger.account(p.customer, "CUSTOMER_HELD"),
                    ledger.account(p.customer, "CUSTOMER_AVAILABLE"), p.amount, eventType);
        } else {
            event(p.id, eventType);
        }
        setStatus(p.id, status, null);
    }

    /** For state changes that move no money. */
    private void event(UUID payment, String type) {
        jdbc.sql("""
                INSERT INTO outbox_event (id, aggregate_id, type, correlation_id, payload)
                VALUES (?, ?, ?, ?, '{}'::jsonb)""")
                .params(UUID.randomUUID(), payment, type, Correlation.currentOr(payment)).update();
    }

    private Row find(UUID id, boolean lock) {
        return jdbc.sql("SELECT * FROM payment WHERE id = ?" + (lock ? " FOR UPDATE" : ""))
                .param(id).query(PaymentService::map).optional().orElseThrow(ApiException::notFound);
    }

    private static Row map(ResultSet rs, int n) throws SQLException {
        return new Row(rs.getObject("id", UUID.class), rs.getObject("customer_id", UUID.class),
                rs.getObject("merchant_id", UUID.class), rs.getLong("amount"), rs.getLong("refunded_amount"),
                rs.getString("status"), rs.getString("failure_reason"), rs.getTimestamp("expires_at").toInstant());
    }

    private void setStatus(UUID id, String status, String failure) {
        jdbc.sql("UPDATE payment SET status = ?, failure_reason = ? WHERE id = ?").params(status, failure, id).update();
        // Count only outcomes that actually commit.
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                metrics.counter("ledgerflow.payments", "status", status).increment();
            }
        });
    }

    /** Non-owners get 404 so payment ids cannot be probed. */
    private static void requireParty(boolean allowed) {
        if (!allowed) {
            throw ApiException.notFound();
        }
    }

    private static void require(Row p, String... allowed) {
        if (!List.of(allowed).contains(p.status)) {
            throw ApiException.conflict("Operation not allowed in state " + p.status);
        }
    }

    private static void requireUnexpired(Row p) {
        if (!p.expires.isAfter(Instant.now())) {
            throw ApiException.conflict("Payment has expired");
        }
    }
}
