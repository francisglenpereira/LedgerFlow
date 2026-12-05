package com.ledgerflow.identity;

import com.ledgerflow.ledger.Ledger;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class Users implements ApplicationRunner {
    private final JdbcClient jdbc;
    private final PasswordEncoder encoder;
    private final Ledger ledger;
    private final String adminPassword;

    Users(JdbcClient jdbc, PasswordEncoder encoder, Ledger ledger,
            @Value("${ledgerflow.admin-password}") String adminPassword) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.ledger = ledger;
        this.adminPassword = adminPassword;
    }

    @Transactional
    public UUID create(String username, String password, String role) {
        UUID id = UUID.randomUUID();
        jdbc.sql("INSERT INTO app_user (id, username, password_hash, role) VALUES (?, ?, ?, ?)")
                .params(id, username, encoder.encode(password), role).update();
        if (role.equals("CUSTOMER")) {
            ledger.openAccount(id, "CUSTOMER_AVAILABLE");
            ledger.openAccount(id, "CUSTOMER_HELD");
        } else if (role.equals("MERCHANT")) {
            ledger.openAccount(id, "MERCHANT_PAYABLE");
        }
        return id;
    }

    /** Bootstraps the first administrator from the environment. */
    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        boolean exists = jdbc.sql("SELECT exists(SELECT 1 FROM app_user WHERE role = 'ADMIN')")
                .query(Boolean.class).single();
        if (!exists && !adminPassword.isBlank()) {
            if (adminPassword.length() < 12) {
                throw new IllegalStateException("LEDGERFLOW_ADMIN_PASSWORD must be at least 12 characters");
            }
            create("admin", adminPassword, "ADMIN");
        }
    }
}
