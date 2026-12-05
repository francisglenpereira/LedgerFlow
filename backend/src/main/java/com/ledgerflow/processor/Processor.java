package com.ledgerflow.processor;

import java.time.Duration;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * SIMULATED payment processor. No real provider and no real money. It touches only processor_* tables;
 * its answers reach the platform solely through the submit result and signed callbacks.
 * Idempotent by payment id, and its writes commit independently of the caller (like a remote system).
 */
@Service
public class Processor {

    public enum Behaviour {
        SUCCESS, DECLINE, TIMEOUT_THEN_SUCCESS, DELAYED, DUPLICATE_CALLBACK, OUT_OF_ORDER, TEMPORARY_FAILURE,
        TERMINAL_FAILURE, NO_CALLBACK
    }

    public enum Result { ACCEPTED, TIMEOUT, TEMPORARY_FAILURE, TERMINAL_FAILURE }

    private final JdbcClient jdbc;
    private final Duration delay;

    Processor(JdbcClient jdbc, @Value("${ledgerflow.processor.delay}") Duration delay) {
        this.jdbc = jdbc;
        this.delay = delay;
    }

    @Transactional
    public void plan(UUID payment, Behaviour behaviour) {
        jdbc.sql("""
                INSERT INTO processor_plan (payment_id, behaviour) VALUES (?, ?)
                ON CONFLICT (payment_id) DO UPDATE SET behaviour = excluded.behaviour, calls = 0""")
                .params(payment, behaviour.name()).update();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Result submit(UUID payment, long amount) {
        jdbc.sql("INSERT INTO processor_plan (payment_id, behaviour) VALUES (?, 'SUCCESS') ON CONFLICT DO NOTHING")
                .param(payment).update();
        var plan = jdbc.sql("UPDATE processor_plan SET calls = calls + 1 WHERE payment_id = ? RETURNING behaviour, calls")
                .param(payment)
                .query((rs, n) -> new Object[] {Behaviour.valueOf(rs.getString(1)), rs.getInt(2)}).single();
        Behaviour behaviour = (Behaviour) plan[0];
        int call = (int) plan[1];
        if (behaviour == Behaviour.TERMINAL_FAILURE) {
            return Result.TERMINAL_FAILURE;
        }
        if (behaviour == Behaviour.TEMPORARY_FAILURE && call <= 2) {
            return Result.TEMPORARY_FAILURE;
        }
        boolean known = jdbc.sql("SELECT exists(SELECT 1 FROM processor_record WHERE payment_id = ?)")
                .param(payment).query(Boolean.class).single();
        if (known) {
            return Result.ACCEPTED;
        }
        String outcome = behaviour == Behaviour.DECLINE ? "DECLINED" : "SETTLED";
        jdbc.sql("INSERT INTO processor_record (payment_id, amount, status) VALUES (?, ?, ?)")
                .params(payment, amount, outcome).update();
        if (behaviour != Behaviour.NO_CALLBACK) {
            // A timed-out request's callbacks come late, so the caller's retry happens first.
            long base = behaviour == Behaviour.DELAYED ? delay.toMillis() * 5
                    : behaviour == Behaviour.TIMEOUT_THEN_SUCCESS ? delay.toMillis() * 4 : 0;
            UUID accepted = UUID.randomUUID();
            UUID done = UUID.randomUUID();
            boolean reversed = behaviour == Behaviour.OUT_OF_ORDER;
            callback(accepted, payment, "ACCEPTED", amount, base + (reversed ? delay.toMillis() : 0));
            callback(done, payment, outcome, amount, base + (reversed ? 0 : delay.toMillis()));
            if (behaviour == Behaviour.DUPLICATE_CALLBACK) {
                callback(done, payment, outcome, amount, base + delay.toMillis() * 2);
            }
        }
        // The processor did the work but the response is lost.
        return behaviour == Behaviour.TIMEOUT_THEN_SUCCESS && call == 1 ? Result.TIMEOUT : Result.ACCEPTED;
    }

    private void callback(UUID eventId, UUID payment, String status, long amount, long afterMillis) {
        jdbc.sql("""
                INSERT INTO processor_callback (event_id, payment_id, status, amount, deliver_at)
                VALUES (?, ?, ?, ?, now() + make_interval(secs => ?))""")
                .params(eventId, payment, status, amount, afterMillis / 1000.0).update();
    }
}
