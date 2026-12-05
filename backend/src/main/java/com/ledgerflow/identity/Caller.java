package com.ledgerflow.identity;

import java.util.UUID;
import org.springframework.security.core.Authentication;

public record Caller(UUID id, String role) {
    public static Caller of(Authentication auth) {
        return new Caller(UUID.fromString(auth.getName()),
                auth.getAuthorities().iterator().next().getAuthority().substring("ROLE_".length()));
    }

    /** Roles with read access to all financial records. */
    public boolean readsAll() {
        return role.equals("ADMIN") || role.equals("OPERATIONS") || role.equals("AUDITOR");
    }
}
