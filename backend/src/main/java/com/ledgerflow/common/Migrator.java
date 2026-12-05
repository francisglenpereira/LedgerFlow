package com.ledgerflow.common;

import java.sql.DriverManager;
import java.sql.SQLException;
import org.flywaydb.core.Flyway;

/** Runs as the schema owner in its own process, so the serving process never needs owner credentials. */
public final class Migrator {
    private Migrator() {}

    public static void migrate(String url, String owner, String ownerPassword, String appPassword) {
        if (appPassword == null || appPassword.length() < 12) {
            throw new IllegalStateException("LEDGERFLOW_APP_DB_PASSWORD must be at least 12 characters");
        }
        Flyway.configure().dataSource(url, owner, ownerPassword).load().migrate();
        try (var c = DriverManager.getConnection(url, owner, ownerPassword);
                var quote = c.prepareStatement("SELECT format('ALTER ROLE ledgerflow_app LOGIN PASSWORD %L', ?::text)")) {
            quote.setString(1, appPassword);
            try (var rs = quote.executeQuery(); var alter = c.createStatement()) {
                rs.next();
                alter.execute(rs.getString(1));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not set runtime role password", e);
        }
    }
}
