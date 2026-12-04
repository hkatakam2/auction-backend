package com.flashdrop.api.security;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTVerifier;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.exceptions.TokenExpiredException;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.flashdrop.api.error.UnauthorizedException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Component
public class JwtService {

    public static final Duration ACCESS_TOKEN_TTL = Duration.ofMinutes(15);
    public static final long ACCESS_TOKEN_TTL_SECONDS = ACCESS_TOKEN_TTL.toSeconds();

    private static final int MIN_SECRET_BYTES = 32;

    private final Algorithm algorithm;
    private final JWTVerifier verifier;
    private final Clock clock;

    public JwtService(
            @Value("${app.auth.jwt-secret:}") String jwtSecret,
            Clock clock
    ) {
        Objects.requireNonNull(clock, "clock must not be null");
        if (jwtSecret == null || jwtSecret.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            throw new IllegalStateException("JWT_SECRET must be configured and at least 256 bits (32 bytes)");
        }
        byte[] secretBytes = jwtSecret.getBytes(StandardCharsets.UTF_8);
        this.algorithm = Algorithm.HMAC256(secretBytes);
        this.clock = clock;
        this.verifier = ((JWTVerifier.BaseVerification) JWT.require(algorithm)
                .acceptLeeway(0)
                .withClaimPresence("sub")
                .withClaimPresence("role")
                .withClaimPresence("iat")
                .withClaimPresence("exp"))
                .build(clock);
    }

    public String mintAccessToken(UUID dealerId, Role role) {
        Objects.requireNonNull(dealerId, "dealerId must not be null");
        Objects.requireNonNull(role, "role must not be null");
        Instant now = clock.instant();
        Instant exp = now.plus(ACCESS_TOKEN_TTL);
        return JWT.create()
                .withSubject(dealerId.toString())
                .withClaim("role", role.name())
                .withIssuedAt(now)
                .withExpiresAt(exp)
                .sign(algorithm);
    }

    public AuthenticatedPrincipal verifyAccessToken(String token) {
        if (token == null || token.isBlank()) {
            throw new UnauthorizedException("UNAUTHORIZED", "Missing access token");
        }
        DecodedJWT decoded;
        try {
            decoded = verifier.verify(token);
        } catch (TokenExpiredException ex) {
            throw new UnauthorizedException("TOKEN_EXPIRED", "Access token has expired");
        } catch (JWTVerificationException ex) {
            throw new UnauthorizedException("INVALID_TOKEN", "Invalid access token");
        }

        if (!"HS256".equals(decoded.getAlgorithm())) {
            throw new UnauthorizedException("INVALID_TOKEN", "Invalid token algorithm");
        }

        Instant now = clock.instant();
        Instant exp = decoded.getExpiresAtAsInstant();
        if (exp == null || !exp.isAfter(now)) {
            throw new UnauthorizedException("TOKEN_EXPIRED", "Access token has expired");
        }
        Instant iat = decoded.getIssuedAtAsInstant();
        if (iat == null || iat.isAfter(now)) {
            throw new UnauthorizedException("INVALID_TOKEN", "Invalid access token");
        }

        UUID dealerId;
        try {
            dealerId = UUID.fromString(decoded.getSubject());
        } catch (IllegalArgumentException | NullPointerException ex) {
            throw new UnauthorizedException("INVALID_TOKEN", "Invalid subject claim");
        }

        Role role = Role.fromClaim(decoded.getClaim("role").asString());
        return new AuthenticatedPrincipal(dealerId, role);
    }
}
