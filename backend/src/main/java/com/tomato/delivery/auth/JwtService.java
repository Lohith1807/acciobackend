package com.tomato.delivery.auth;

import com.tomato.delivery.config.AppProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.UUID;

@Service
public final class JwtService {

    private static final String KNOWN_DEV_PLACEHOLDER = "local-dev-only-hmac-sha256-jwt-secret-key-256bits";

    private final SecretKey signingKey;
    private final long expirationSeconds;

    public JwtService(AppProperties properties) {
        this(properties, null);
    }

    @Autowired
    public JwtService(AppProperties properties, Environment environment) {
        String secret = properties.jwt() != null ? properties.jwt().secret() : null;
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("JWT secret (app.jwt.secret / JWT_SECRET) must not be blank");
        }
        if (environment != null && Arrays.asList(environment.getActiveProfiles()).contains("prod")
                && KNOWN_DEV_PLACEHOLDER.equals(secret)) {
            throw new IllegalStateException("Default development JWT secret must not be used with prod profile");
        }
        this.signingKey = deriveKey(secret);
        this.expirationSeconds = Math.max(60L, properties.jwt().expirationSeconds());
    }

    public String issueToken(UUID userId, UUID actorId, String email, Role role) {
        Instant now = Instant.now();
        Instant exp = now.plusSeconds(expirationSeconds);
        return Jwts.builder()
                .subject(userId.toString())
                .claim("actorId", actorId.toString())
                .claim("email", email)
                .claim("role", role.name())
                .issuedAt(Date.from(now))
                .expiration(Date.from(exp))
                .signWith(signingKey)
                .compact();
    }

    public AuthenticatedPrincipal parseAndValidate(String token) {
        Claims claims = Jwts.parser()
                .verifyWith(signingKey)
                .build()
                .parseSignedClaims(token)
                .getPayload();

        UUID userId = UUID.fromString(claims.getSubject());
        UUID actorId = UUID.fromString(claims.get("actorId", String.class));
        String email = claims.get("email", String.class);
        Role role = Role.valueOf(claims.get("role", String.class));
        return new AuthenticatedPrincipal(userId, actorId, email, role);
    }

    private static SecretKey deriveKey(String secret) {
        byte[] raw = secret.getBytes(StandardCharsets.UTF_8);
        if (raw.length < 32) {
            try {
                raw = MessageDigest.getInstance("SHA-256").digest(raw);
            } catch (NoSuchAlgorithmException e) {
                throw new JwtException("Unable to initialize JWT signing key", e);
            }
        }
        return Keys.hmacShaKeyFor(raw);
    }
}
