package com.ledgerflow.common;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs a financial mutation at most once per (caller, operation, key).
 * The key row, the money movement, the outbox row and the stored response commit in one transaction.
 * A concurrent request with the same key blocks on the unique index until the first one finishes.
 * Failed operations roll back entirely, so their key stays usable. Records are never expired.
 */
@Component
public class Idempotency {
    private static final int MAX_ATTEMPTS = 3;

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate tx;

    Idempotency(JdbcClient jdbc, ObjectMapper json, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.json = json;
        this.tx = new TransactionTemplate(manager);
    }

    public <T> T execute(UUID caller, String operation, String key, Object request, Class<T> type, Supplier<T> action) {
        if (key == null || key.isBlank() || key.length() > 128) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Idempotency-Key header (1-128 chars) is required");
        }
        String fingerprint = sha256(write(request));
        for (int attempt = 1; ; attempt++) {
            try {
                return tx.execute(status -> once(caller, operation, key, fingerprint, type, action));
            } catch (ConcurrencyFailureException e) {
                if (attempt == MAX_ATTEMPTS) {
                    throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Busy, retry with the same Idempotency-Key");
                }
            }
        }
    }

    private <T> T once(UUID caller, String operation, String key, String fingerprint, Class<T> type, Supplier<T> action) {
        int inserted = jdbc.sql("""
                INSERT INTO idempotency_record (caller_id, operation, idem_key, fingerprint)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING""")
                .params(caller, operation, key, fingerprint).update();
        if (inserted == 0) {
            var stored = jdbc.sql("""
                    SELECT fingerprint, response FROM idempotency_record
                    WHERE caller_id = ? AND operation = ? AND idem_key = ?""")
                    .params(caller, operation, key)
                    .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).single();
            if (!stored[0].equals(fingerprint)) {
                throw ApiException.conflict("Idempotency-Key was already used with different parameters");
            }
            try {
                return json.readValue(stored[1], type);
            } catch (JsonProcessingException e) {
                throw new IllegalStateException(e);
            }
        }
        T result = action.get();
        jdbc.sql("UPDATE idempotency_record SET response = ? WHERE caller_id = ? AND operation = ? AND idem_key = ?")
                .params(write(result), caller, operation, key).update();
        return result;
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
