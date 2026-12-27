package com.tomato.delivery.auth;

import com.tomato.delivery.config.AppProperties;
import io.jsonwebtoken.JwtException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceTest {

    private final AppProperties props = new AppProperties(
            new AppProperties.Jwt("test-secret-at-least-32-bytes-long-for-hs256", 3600),
            new AppProperties.Eval(true),
            new AppProperties.Payment("whsec_aiopen_r2_test", 300),
            new AppProperties.Dispatch(5.0, 20.0, 30, 500, 20, true, 2.5),
            new AppProperties.Rider(60, 5000),
            new AppProperties.Tracking(25.0, 300, 15000),
            new AppProperties.RateLimit(false, 100, 200, false)
    );

    @Test
    @DisplayName("Should issue and verify JWT preserving userId, actorId, email, and role")
    void issuesAndValidatesToken() {
        JwtService jwtService = new JwtService(props);
        UUID userId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();

        String token = jwtService.issueToken(userId, actorId, "rider@tomato.local", Role.RIDER);
        AuthenticatedPrincipal principal = jwtService.parseAndValidate(token);

        assertThat(principal.userId()).isEqualTo(userId);
        assertThat(principal.actorId()).isEqualTo(actorId);
        assertThat(principal.email()).isEqualTo("rider@tomato.local");
        assertThat(principal.role()).isEqualTo(Role.RIDER);
    }

    @Test
    @DisplayName("Should reject tampered JWT")
    void rejectsTamperedToken() {
        JwtService jwtService = new JwtService(props);
        String token = jwtService.issueToken(UUID.randomUUID(), UUID.randomUUID(), "a@b.com", Role.CUSTOMER);
        String tampered = token.substring(0, token.length() - 4) + "xxxx";

        assertThatThrownBy(() -> jwtService.parseAndValidate(tampered))
                .isInstanceOf(JwtException.class);
    }
}
