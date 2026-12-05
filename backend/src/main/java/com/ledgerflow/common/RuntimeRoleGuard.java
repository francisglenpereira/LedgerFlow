package com.ledgerflow.common;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Refuses to serve traffic with a database login that could bypass the ledger's protections. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class RuntimeRoleGuard implements ApplicationRunner {
    private final JdbcClient jdbc;

    RuntimeRoleGuard(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void run(ApplicationArguments args) {
        boolean unsafe = jdbc.sql("""
                SELECT r.rolsuper OR EXISTS (SELECT 1 FROM pg_tables WHERE tablename = 'journal_entry'
                  AND pg_has_role(current_user, tableowner, 'MEMBER'))
                FROM pg_roles r WHERE r.rolname = current_user""").query(Boolean.class).single();
        if (unsafe) {
            throw new IllegalStateException("The runtime database user must not be a superuser or the schema owner");
        }
    }
}
