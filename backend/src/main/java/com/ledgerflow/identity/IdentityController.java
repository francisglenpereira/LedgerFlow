package com.ledgerflow.identity;

import com.ledgerflow.common.ApiException;
import com.ledgerflow.common.Idempotency;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthentication;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api")
class IdentityController {
    private final JdbcClient jdbc;
    private final PasswordEncoder encoder;
    private final Users users;
    private final Duration ttl;
    private final SecureRandom random = new SecureRandom();
    private final String dummyHash;

    IdentityController(JdbcClient jdbc, PasswordEncoder encoder, Users users,
            @Value("${ledgerflow.token-ttl}") Duration ttl) {
        this.jdbc = jdbc;
        this.encoder = encoder;
        this.users = users;
        this.ttl = ttl;
        this.dummyHash = encoder.encode(UUID.randomUUID().toString());
    }

    record Login(@NotBlank String username, @NotBlank @Size(max = 72) String password) {}

    record NewUser(@NotNull @Pattern(regexp = "[a-z0-9_.-]{3,40}") String username,
                   @NotNull @Size(min = 12, max = 72) String password,
                   @NotNull @Pattern(regexp = "CUSTOMER|MERCHANT|OPERATIONS|AUDITOR|ADMIN") String role) {}

    record Status(@NotNull @Pattern(regexp = "ACTIVE|SUSPENDED") String status) {}

    @PostMapping("/auth/login")
    Map<String, String> login(@Valid @RequestBody Login body) {
        var row = jdbc.sql("SELECT id, password_hash FROM app_user WHERE username = ? AND status = 'ACTIVE'")
                .param(body.username())
                .query((rs, n) -> new String[] {rs.getString(1), rs.getString(2)}).optional();
        // Always run one BCrypt comparison so response time does not reveal whether the user exists.
        boolean ok = encoder.matches(body.password(), row.map(r -> r[1]).orElse(dummyHash));
        if (row.isEmpty() || !ok) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "Bad credentials");
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        jdbc.sql("INSERT INTO access_token (token_hash, user_id, expires_at) VALUES (?, ?, ?)")
                .params(Idempotency.sha256(token), UUID.fromString(row.get()[0]),
                        Timestamp.from(Instant.now().plus(ttl)))
                .update();
        return Map.of("token", token, "userId", row.get()[0]);
    }

    @PostMapping("/auth/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(Authentication auth) {
        String token = ((BearerTokenAuthentication) auth).getToken().getTokenValue();
        jdbc.sql("DELETE FROM access_token WHERE token_hash = ?").param(Idempotency.sha256(token)).update();
    }

    @PostMapping("/admin/users")
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.CREATED)
    @Transactional
    public Map<String, UUID> create(@Valid @RequestBody NewUser body, Authentication auth) {
        UUID id = users.create(body.username(), body.password(), body.role());
        audit(auth, "USER_CREATED", id);
        return Map.of("id", id);
    }

    @PutMapping("/admin/users/{id}/status")
    @PreAuthorize("hasRole('ADMIN')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void status(@PathVariable UUID id, @Valid @RequestBody Status body, Authentication auth) {
        if (jdbc.sql("UPDATE app_user SET status = ? WHERE id = ?").params(body.status(), id).update() == 0) {
            throw ApiException.notFound();
        }
        audit(auth, "USER_" + body.status(), id);
    }

    private void audit(Authentication auth, String action, UUID target) {
        jdbc.sql("INSERT INTO audit_event (actor_id, action, target_id) VALUES (?, ?, ?)")
                .params(Caller.of(auth).id(), action, target).update();
    }
}
