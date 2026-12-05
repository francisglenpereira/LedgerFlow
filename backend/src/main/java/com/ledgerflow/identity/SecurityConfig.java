package com.ledgerflow.identity;

import com.ledgerflow.common.Idempotency;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.DefaultOAuth2AuthenticatedPrincipal;
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException;
import org.springframework.security.oauth2.server.resource.introspection.OpaqueTokenIntrospector;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableMethodSecurity
class SecurityConfig {

    /** Bearer tokens only, never cookies, so there is no ambient credential for CSRF to abuse. CORS stays closed. */
    @Bean
    SecurityFilterChain chain(HttpSecurity http) throws Exception {
        return http
                .csrf(c -> c.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/api/auth/login", "/api/webhooks/processor", "/actuator/health", "/actuator/prometheus",
                                "/error").permitAll()
                        .requestMatchers("/api/**", "/actuator/**").authenticated()
                        .anyRequest().permitAll()) // the static UI; it holds no data
                .oauth2ResourceServer(o -> o.opaqueToken(t -> {}))
                .build();
    }

    @Bean
    OpaqueTokenIntrospector introspector(JdbcClient jdbc) {
        return token -> jdbc.sql("""
                SELECT u.id, u.role FROM access_token t JOIN app_user u ON u.id = t.user_id
                WHERE t.token_hash = ? AND t.expires_at > now() AND u.status = 'ACTIVE'""")
                .param(Idempotency.sha256(token))
                .query((rs, n) -> new DefaultOAuth2AuthenticatedPrincipal(
                        rs.getString(1),
                        Map.<String, Object>of("sub", rs.getString(1)),
                        List.of(new SimpleGrantedAuthority("ROLE_" + rs.getString(2)))))
                .optional()
                .orElseThrow(() -> new BadOpaqueTokenException("Invalid or expired token"));
    }

    @Bean
    PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
