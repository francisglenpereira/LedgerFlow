package com.ledgerflow.common;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Accepts a UUID X-Correlation-Id (anything else is replaced) and exposes it to logs and outbox events. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class Correlation extends OncePerRequestFilter {
    private static final String KEY = "correlationId";

    public static UUID currentOr(UUID fallback) {
        String id = MDC.get(KEY);
        return id == null ? fallback : UUID.fromString(id);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        UUID id;
        try {
            id = UUID.fromString(String.valueOf(request.getHeader("X-Correlation-Id")));
        } catch (IllegalArgumentException e) {
            id = UUID.randomUUID();
        }
        MDC.put(KEY, id.toString());
        response.setHeader("X-Correlation-Id", id.toString());
        try {
            chain.doFilter(request, response);
        } finally {
            MDC.remove(KEY);
        }
    }
}
