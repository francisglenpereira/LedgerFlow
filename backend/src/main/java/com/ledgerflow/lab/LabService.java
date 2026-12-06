package com.ledgerflow.lab;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerflow.common.ApiException;
import com.ledgerflow.common.Idempotency;
import com.ledgerflow.event.FaultInjector;
import com.ledgerflow.identity.Users;
import com.ledgerflow.query.Timeline;
import com.ledgerflow.reconciliation.Reconciliation;
import com.ledgerflow.verify.IntegrityVerifier;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public final class LabService {
    private final JdbcClient jdbc;
    private final Users users;
    private final ObjectMapper json;
    private final Environment env;
    private final LabScenarios scenarios;
    private final Timeline timeline;
    private final IntegrityVerifier verifier;
    private final Reconciliation reconciliation;
    private final FaultInjector faults;
    private final boolean enabled;
    private final boolean events;
    private final String commit;
    private final ReentrantLock oneAtATime = new ReentrantLock();

    LabService(JdbcClient jdbc, Users users, ObjectMapper json, Environment env, LabScenarios scenarios,
            Timeline timeline, IntegrityVerifier verifier, Reconciliation reconciliation, FaultInjector faults,
            @Value("${ledgerflow.lab.enabled}") boolean enabled,
            @Value("${ledgerflow.events.enabled}") boolean events,
            @Value("${ledgerflow.lab.git-commit}") String commit) {
        this.jdbc = jdbc;
        this.users = users;
        this.json = json;
        this.env = env;
        this.scenarios = scenarios;
        this.timeline = timeline;
        this.verifier = verifier;
        this.reconciliation = reconciliation;
        this.faults = faults;
        this.enabled = enabled;
        this.events = events;
        this.commit = commit;
        // Fail closed: fault injection only ever runs against a database named as disposable.
        if (enabled && !jdbc.sql("SELECT current_database()").query(String.class).single().endsWith("_lab")) {
            throw new IllegalStateException("LedgerProof requires a disposable database whose name ends in _lab");
        }
    }

    public Map<String, Object> catalogue() {
        return Map.of("enabled", enabled, "events", events, "scenarios", scenarios.all().stream()
                .map(s -> Map.of("id", s.id(), "title", s.title(), "faultType", s.faultType(), "injects", s.injects(),
                        "needsEvents", s.needsEvents())).toList());
    }

    public Map<String, Object> run(String scenarioId) {
        if (!enabled) {
            throw new ApiException(HttpStatus.FORBIDDEN,
                    "LedgerProof is disabled here. Start lab mode (disposable database): .\\run.ps1 -Mode lab");
        }
        var scenario = scenarios.all().stream().filter(s -> s.id().equals(scenarioId)).findFirst()
                .orElseThrow(ApiException::notFound);
        if (!oneAtATime.tryLock()) {
            throw ApiException.conflict("Another experiment is running");
        }
        try {
            return execute(scenario);
        } finally {
            faults.reset();
            oneAtATime.unlock();
        }
    }

    private Map<String, Object> execute(LabScenarios.Scenario scenario) {
        LabRun run = new LabRun(json, "http://127.0.0.1:" + env.getProperty("local.server.port"));
        faults.reset();
        fixture(run);
        Map<String, Object> before = balances(run);
        run.parameters.put("openingBalanceMinor", "1000");
        if (scenario.needsEvents() && !events) {
            run.incomplete = true;
            run.step("Kafka is disabled; scenario not executed");
        } else {
            try {
                scenario.body().accept(run);
            } catch (RuntimeException e) {
                run.expect("scenario completed without error", "no error",
                        e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        faults.reset();
        if (events) {
            run.await("outbox drained for this run", () -> run.payments.stream().allMatch(p -> jdbc.sql(
                    "SELECT count(*) FROM outbox_event WHERE aggregate_id = ? AND published_at IS NULL")
                    .param(p).query(Long.class).single() == 0));
        }
        var verification = verifier.verify();
        run.expect("independent integrity verification", "PASS", verification.status());
        var findings = reconciliation.run(null).stream()
                .filter(f -> run.payments.stream().anyMatch(p -> p.toString().equals(f.subjectId()))).toList();

        String status = run.expectations.stream().anyMatch(x -> !x.passed()) ? "FAIL"
                : run.incomplete ? "INCOMPLETE" : "PASS";
        Instant finished = Instant.now();
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("runId", run.id);
        report.put("scenario", scenario.id());
        report.put("title", scenario.title());
        report.put("faultType", scenario.faultType());
        report.put("faultInjected", scenario.injects());
        report.put("status", status);
        report.put("startedAt", run.started.toString());
        report.put("finishedAt", finished.toString());
        report.put("durationMs", Duration.between(run.started, finished).toMillis());
        report.put("parameters", run.parameters);
        report.put("expectations", run.expectations);
        report.put("steps", run.steps);
        report.put("before", before);
        report.put("after", balances(run));
        report.put("payments", run.payments);
        report.put("timelines", run.payments.stream()
                .collect(Collectors.toMap(UUID::toString, timeline::of, (a, b) -> a, LinkedHashMap::new)));
        report.put("verification", verification);
        report.put("reconciliationFindings", findings);
        report.put("environment", Map.of("applicationVersion", "0.2.0", "gitCommit", commit,
                "java", System.getProperty("java.version"), "os", System.getProperty("os.name"),
                "kafkaEnabled", events));
        report.put("limitations", List.of(
                "Demonstrates the listed invariants for this run only; it is not a proof of correctness.",
                "Amounts are fixed; identifiers and thread scheduling differ between runs.",
                "Faults marked SIMULATED_* are in-process hooks or simulator behaviour, not infrastructure outages.",
                "Checksums detect accidental change; a database owner could rewrite the whole chain."));
        store(run.id, scenario.id(), status, report);
        return report;
    }

    private void fixture(LabRun run) {
        run.customer = user(run, "CUSTOMER", "cust");
        run.other = user(run, "CUSTOMER", "other");
        run.merchant = user(run, "MERCHANT", "shop");
        run.operator = user(run, "OPERATIONS", "ops");
        run.ok(run.post("/api/wallets/" + run.customer.id() + "/fund", run.operator, LabRun.key(),
                Map.of("amountMinor", 1000)));
        run.step("fixture: customer funded with 1000 paise of synthetic money");
    }

    private LabRun.User user(LabRun run, String role, String label) {
        String name = "lab-" + run.id.toString().substring(0, 8) + "-" + label;
        String password = UUID.randomUUID().toString();
        UUID id = users.create(name, password, role);
        var token = run.ok(run.post("/api/auth/login", null, null, Map.of("username", name, "password", password)))
                .path("token").asText();
        return new LabRun.User(id, token);
    }

    private Map<String, Object> balances(LabRun run) {
        return Map.of(
                "customerAvailableMinor", balance(run.customer.id(), "CUSTOMER_AVAILABLE"),
                "customerHeldMinor", balance(run.customer.id(), "CUSTOMER_HELD"),
                "otherAvailableMinor", balance(run.other.id(), "CUSTOMER_AVAILABLE"),
                "merchantPayableMinor", balance(run.merchant.id(), "MERCHANT_PAYABLE"));
    }

    private String balance(UUID owner, String kind) {
        return Long.toString(scenarios.balance(owner, kind));
    }

    private synchronized void store(UUID id, String scenario, String status, Map<String, Object> report) {
        try {
            String text = json.writeValueAsString(report);
            String previous = jdbc.sql("SELECT checksum FROM lab_run ORDER BY seq DESC LIMIT 1")
                    .query(String.class).optional().orElse(null);
            jdbc.sql("""
                    INSERT INTO lab_run (id, scenario, status, report, previous_checksum, checksum)
                    VALUES (?, ?, ?, ?, ?, ?)""")
                    .params(id, scenario, status, text, previous, checksum(previous, text)).update();
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String checksum(String previous, String report) {
        return Idempotency.sha256((previous == null ? "" : previous) + "\n" + report);
    }

    public List<Map<String, Object>> runs() {
        return jdbc.sql("""
                SELECT id::text, scenario, status, checksum, created_at::text AS "createdAt"
                FROM lab_run ORDER BY seq DESC LIMIT 100""").query().listOfRows();
    }

    public Map<String, Object> evidence(UUID id) {
        return jdbc.sql("SELECT report, previous_checksum, checksum FROM lab_run WHERE id = ?").param(id)
                .query((rs, n) -> {
                    try {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("report", json.readTree(rs.getString(1)));
                        m.put("reportText", rs.getString(1));
                        m.put("previousChecksum", rs.getString(2));
                        m.put("checksum", rs.getString(3));
                        m.put("checksumMatches", checksum(rs.getString(2), rs.getString(1)).equals(rs.getString(3)));
                        return m;
                    } catch (JsonProcessingException e) {
                        throw new IllegalStateException(e);
                    }
                }).optional().orElseThrow(ApiException::notFound);
    }
}
