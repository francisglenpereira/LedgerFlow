package com.ledgerflow.ledger;

import com.ledgerflow.common.Correlation;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** The only writer of journals. Always joins the caller's transaction. */
@Service
@Transactional(propagation = Propagation.MANDATORY)
public class Ledger {
    public static final UUID SANDBOX_CASH = UUID.fromString("00000000-0000-0000-0000-000000000001");

    private static final Logger log = LoggerFactory.getLogger(Ledger.class);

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
    public void lock(UUID first, UUID second) {
        jdbc.sql("SELECT lock_accounts(ARRAY[?::uuid, ?::uuid])").params(first, second).query((rs, n) -> 0).single();
    }

    public long balance(UUID account) {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE id = ?").param(account).query(Long.class).single();
    }

    /**
     * Posts a balanced two-line journal and its outbox event through the database function, which is the only
     * write path the runtime role has. (type, businessRef) is unique, so an operation cannot move money twice.
     */
    public UUID post(String type, UUID businessRef, UUID debit, UUID credit, long amount, String eventType) {
        UUID journal = jdbc.sql("SELECT post_journal(?, ?, ?, ?, ?, ?, ?)")
                .params(type, businessRef, debit, credit, amount, eventType, Correlation.currentOr(businessRef))
                .query(UUID.class).single();
        log.info("posting journal type={} journalId={} businessRef={}", type, journal, businessRef);
        return journal;
    }
}
