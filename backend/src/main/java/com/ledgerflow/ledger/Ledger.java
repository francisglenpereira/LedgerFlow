package com.ledgerflow.ledger;

import java.util.Arrays;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The only writer of journals. Always joins the caller's transaction. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class Ledger {
    public static final UUID SANDBOX_CASH = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private final JdbcClient jdbc;

    Ledger(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public UUID account(UUID owner, String kind) {
        return jdbc.sql("SELECT id FROM ledger_account WHERE owner_id = ? AND kind = ?")
                .params(owner, kind).query(UUID.class).single();
    }

    public void openAccount(UUID owner, String kind) {
        jdbc.sql("""
                INSERT INTO ledger_account (id, owner_id, kind, classification, normal_side)
                VALUES (?, ?, ?, 'LIABILITY', 'C')""")
                .params(UUID.randomUUID(), owner, kind).update();
    }

    /** Row-locks accounts in a deterministic (id) order to prevent deadlocks and double spending. */
    public void lock(UUID... accounts) {
        Arrays.stream(accounts).sorted().forEach(id ->
                jdbc.sql("SELECT id FROM ledger_account WHERE id = ? FOR UPDATE").param(id).query(UUID.class).single());
    }

    public long balance(UUID account) {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE id = ?").param(account).query(Long.class).single();
    }

    /**
     * Posts a balanced two-line journal and its outbox event. (type, businessRef) is unique,
     * so one business operation can never move money twice.
     */
    public UUID post(String type, UUID businessRef, UUID debit, UUID credit, long amount, String eventType) {
        lock(debit, credit);
        UUID journal = UUID.randomUUID();
        jdbc.sql("INSERT INTO journal (id, type, business_ref) VALUES (?, ?, ?)")
                .params(journal, type, businessRef).update();
        entry(journal, debit, "D", amount);
        entry(journal, credit, "C", amount);
        jdbc.sql("""
                INSERT INTO outbox_event (id, journal_id, aggregate_id, type, correlation_id, payload)
                VALUES (?, ?, ?, ?, ?, jsonb_build_object('journalId', ?::text, 'amountMinor', ?::text, 'currency', 'INR'))""")
                .params(UUID.randomUUID(), journal, businessRef, eventType, businessRef, journal.toString(),
                        Long.toString(amount))
                .update();
        return journal;
    }

    private void entry(UUID journal, UUID account, String direction, long amount) {
        jdbc.sql("INSERT INTO journal_entry (journal_id, account_id, direction, amount) VALUES (?, ?, ?, ?)")
                .params(journal, account, direction, amount).update();
    }
}
