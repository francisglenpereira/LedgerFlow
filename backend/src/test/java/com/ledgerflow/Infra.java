package com.ledgerflow;

import com.ledgerflow.common.Migrator;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.kafka.KafkaContainer;

/** Shared disposable PostgreSQL and Kafka. The app under test connects with the REAL restricted role. */
final class Infra {
    static final String APP_PASSWORD = "test-only-app-password";
    static final PostgreSQLContainer<?> DB =
            new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("ledgerflow_lab");
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.7.0");

    static {
        DB.start();
        KAFKA.start();
        Migrator.migrate(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword(), APP_PASSWORD);
    }

    private Infra() {}

    static void register(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", DB::getJdbcUrl);
        r.add("spring.datasource.password", () -> APP_PASSWORD);
        r.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        r.add("ledgerflow.admin-password", () -> "test-only-admin-pass");
        r.add("ledgerflow.expiry-sweep", () -> "1h");
        r.add("ledgerflow.events.poll", () -> "100ms");
        r.add("ledgerflow.events.max-backoff", () -> "2s");
        r.add("ledgerflow.processor.poll", () -> "100ms");
        r.add("ledgerflow.processor.delay", () -> "300ms");
        r.add("ledgerflow.processor.backoff", () -> "200ms");
        r.add("ledgerflow.webhook.secret", () -> "test-only-webhook-secret");
        r.add("ledgerflow.lab.enabled", () -> "true");
        r.add("ledgerflow.lab.owner-user", DB::getUsername);
        r.add("ledgerflow.lab.owner-password", DB::getPassword);
    }

    /** Owner connection, for fixtures and deliberate corruption only. */
    static JdbcTemplate owner() {
        DataSource ds = new DriverManagerDataSource(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword());
        return new JdbcTemplate(ds);
    }
}
