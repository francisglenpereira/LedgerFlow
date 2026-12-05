package com.ledgerflow.lab;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

/** State and HTTP client for one experiment. Requests go through the real API: auth, idempotency, database. */
class LabRun {
    record Response(int status, JsonNode body) {}

    record User(UUID id, String token) {}

    record Expectation(String check, String expected, String observed, boolean passed) {}

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper json;
    private final String base;

    final UUID id = UUID.randomUUID();
    final Instant started = Instant.now();
    final List<Expectation> expectations = new ArrayList<>();
    final List<String> steps = new ArrayList<>();
    final Set<UUID> payments = new LinkedHashSet<>();
    final Map<String, Object> parameters = new LinkedHashMap<>();
    boolean incomplete;
    User customer;
    User other;
    User merchant;
    User operator;

    LabRun(ObjectMapper json, String base) {
        this.json = json;
        this.base = base;
    }

    void step(String text) {
        steps.add(Instant.now() + "  " + text);
    }

    void expect(String check, Object expected, Object observed) {
        expectations.add(new Expectation(check, String.valueOf(expected), String.valueOf(observed),
                String.valueOf(expected).equals(String.valueOf(observed))));
    }

    /** Bounded wait for asynchronous work. A timeout marks the run INCOMPLETE, never successful. */
    void await(String what, BooleanSupplier done) {
        Instant deadline = Instant.now().plusSeconds(30);
        while (!done.getAsBoolean()) {
            if (Instant.now().isAfter(deadline)) {
                incomplete = true;
                step("TIMED OUT waiting for " + what);
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        step("observed: " + what);
    }

    Response post(String path, User user, String key, Object body) {
        try {
            var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : json.writeValueAsString(body)));
            if (user != null) {
                request.header("Authorization", "Bearer " + user.token());
            }
            if (key != null) {
                request.header("Idempotency-Key", key);
            }
            var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            return new Response(response.statusCode(),
                    json.readTree(response.body().isBlank() ? "{}" : response.body()));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    JsonNode ok(Response r) {
        if (r.status() >= 300) {
            throw new IllegalStateException("Lab call failed: " + r.status() + " " + r.body().path("detail"));
        }
        return r.body();
    }

    List<Response> parallel(int n, Callable<Response> task) {
        try (var pool = Executors.newFixedThreadPool(n)) {
            return pool.invokeAll(IntStream.range(0, n).mapToObj(i -> task).toList()).stream().map(f -> {
                try {
                    return f.get();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }).toList();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static String key() {
        return UUID.randomUUID().toString();
    }

    UUID newPayment(long amount) {
        UUID payment = UUID.fromString(ok(post("/api/payments", customer, key(),
                Map.of("merchantId", merchant.id(), "amountMinor", amount, "currency", "INR"))).path("id").asText());
        payments.add(payment);
        step("created payment " + payment + " amount " + amount);
        return payment;
    }

    void authorize(UUID payment) {
        ok(post("/api/payments/" + payment + "/authorize", customer, key(), null));
        step("authorized " + payment);
    }

    void capture(UUID payment) {
        ok(post("/api/payments/" + payment + "/capture", merchant, key(), null));
        step("captured " + payment);
    }

    Response refund(UUID payment, long amount, String key) {
        return post("/api/payments/" + payment + "/refunds", merchant, key,
                Map.of("amountMinor", amount, "reason", "lab"));
    }
}
