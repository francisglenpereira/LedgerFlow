package com.ledgerflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Connects exactly as the application does and proves the forbidden statements are refused by PostgreSQL. */
class RuntimeRoleIT {

    private static void run(String sql) throws SQLException {
        try (var c = DriverManager.getConnection(Infra.DB.getJdbcUrl(), "ledgerflow_app", Infra.APP_PASSWORD);
                var s = c.createStatement()) {
            s.execute(sql);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "UPDATE journal_entry SET amount = amount + 1",
        "DELETE FROM journal_entry",
        "TRUNCATE journal CASCADE",
        "UPDATE journal SET type = 'FUND'",
        "INSERT INTO journal (id, type, business_ref) VALUES (gen_random_uuid(), 'FUND', gen_random_uuid())",
        "INSERT INTO journal_entry (journal_id, account_id, direction, amount) VALUES (gen_random_uuid(), gen_random_uuid(), 'D', 1)",
        "UPDATE ledger_account SET balance = 1000000",
        "INSERT INTO ledger_account (id, kind, classification, normal_side, balance) VALUES (gen_random_uuid(), 'CUSTOMER_AVAILABLE', 'LIABILITY', 'C', 500)",
        "DELETE FROM ledger_account",
        "ALTER TABLE journal_entry DISABLE TRIGGER ALL",
        "ALTER TABLE journal ADD COLUMN x int",
        "DROP TABLE journal_entry CASCADE",
        "DROP TRIGGER entry_immutable ON journal_entry",
        "CREATE OR REPLACE FUNCTION reject_mutation() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RETURN NEW; END $$",
        "CREATE TABLE evil (x int)",
        "CREATE TEMP TABLE journal (x int)",
        "SET session_replication_role = replica",
        "SET ROLE ledgerflow_reader",
        "UPDATE payment SET amount = 1",
        "DELETE FROM payment",
        "UPDATE refund SET amount = 1",
        "DELETE FROM payment_transition",
        "DELETE FROM audit_event",
        "UPDATE outbox_event SET payload = '{}'",
        "DELETE FROM outbox_event",
        "DELETE FROM idempotency_record",
        "DELETE FROM lab_run",
        "SELECT * FROM flyway_schema_history"
    })
    void forbidden(String sql) {
        assertThatThrownBy(() -> run(sql)).isInstanceOf(SQLException.class).satisfies(e ->
                assertThat(((SQLException) e).getSQLState()).as(e.getMessage())
                        // insufficient privilege, or (SET ROLE to a role that is not granted) the same class
                        .isIn("42501", "42704"));
    }

    @Test
    void postingFunctionRejectsArbitraryMovements() {
        assertThatThrownBy(() -> run("""
                SELECT post_journal('CAPTURE', gen_random_uuid(), '00000000-0000-0000-0000-000000000001',
                  '00000000-0000-0000-0000-000000000001', 100, 'x', gen_random_uuid())"""))
                .hasMessageContaining("posting rejected");
    }

    /** A compromised application must not be able to move held money while the payment says otherwise. */
    @Test
    void paymentJournalCannotCommitWithoutTheMatchingPaymentState() throws SQLException {
        var owner = Infra.owner();
        UUID customer = UUID.randomUUID();
        UUID merchant = UUID.randomUUID();
        UUID available = UUID.randomUUID();
        UUID held = UUID.randomUUID();
        UUID payable = UUID.randomUUID();
        UUID payment = UUID.randomUUID();
        for (UUID user : new UUID[] {customer, merchant}) {
            owner.update("INSERT INTO app_user (id, username, password_hash, role) VALUES (?, ?, 'x', ?)",
                    user, "role-it-" + user, user.equals(customer) ? "CUSTOMER" : "MERCHANT");
        }
        String account = "INSERT INTO ledger_account (id, owner_id, kind, classification, normal_side) "
                + "VALUES (?, ?, ?, 'LIABILITY', 'C')";
        owner.update(account, available, customer, "CUSTOMER_AVAILABLE");
        owner.update(account, held, customer, "CUSTOMER_HELD");
        owner.update(account, payable, merchant, "MERCHANT_PAYABLE");
        run(post("FUND", UUID.randomUUID(), UUID.fromString("00000000-0000-0000-0000-000000000001"), available));
        owner.update("INSERT INTO payment (id, customer_id, merchant_id, amount, status, expires_at) "
                + "VALUES (?, ?, ?, 100, 'CREATED', now() + interval '1 hour')", payment, customer, merchant);

        String authorize = post("AUTH", payment, available, held);
        assertThatThrownBy(() -> run(authorize)).hasMessageContaining("inconsistent with its postings");
        run(authorize + "; UPDATE payment SET status = 'AUTHORIZED' WHERE id = '" + payment + "'");

        for (String unrecorded : new String[] {
                post("CAPTURE", payment, held, payable), post("RELEASE", payment, held, available)}) {
            assertThatThrownBy(() -> run(unrecorded)).hasMessageContaining("inconsistent with its postings");
        }
        run(post("CAPTURE", payment, held, payable) + "; UPDATE payment SET status = 'CAPTURED' WHERE id = '"
                + payment + "'");
        assertThat(owner.queryForObject("SELECT balance FROM ledger_account WHERE id = ?", Long.class, payable))
                .isEqualTo(100);
    }

    private static String post(String type, UUID ref, UUID debit, UUID credit) {
        return "SELECT post_journal('%s', '%s', '%s', '%s', 100, 'x', gen_random_uuid())"
                .formatted(type, ref, debit, credit);
    }

    @Test
    void runtimeRoleIsNotPrivileged() throws SQLException {
        try (var c = DriverManager.getConnection(Infra.DB.getJdbcUrl(), "ledgerflow_app", Infra.APP_PASSWORD);
                var rs = c.createStatement().executeQuery(
                        "SELECT rolsuper OR rolcreatedb OR rolcreaterole OR rolbypassrls FROM pg_roles WHERE rolname = current_user")) {
            rs.next();
            assertThat(rs.getBoolean(1)).isFalse();
        }
    }
}
