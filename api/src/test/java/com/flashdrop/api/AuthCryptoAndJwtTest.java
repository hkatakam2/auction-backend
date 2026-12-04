package com.flashdrop.api;

import com.auth0.jwt.JWT;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.flashdrop.api.error.UnauthorizedException;
import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.security.JwtService;
import com.flashdrop.api.security.PasswordHasher;
import com.flashdrop.api.security.RefreshTokenCodec;
import com.flashdrop.api.security.Role;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AuthCryptoAndJwtTest {

    private static final String VALID_SECRET = "0123456789abcdef0123456789abcdef";

    @Test
    void passwordHasherGeneratesSaltedBcryptHashesAndRejectsInvalidInputs() {
        PasswordHasher hasher = new PasswordHasher();

        String hash1 = hasher.hash("super-secret-password");
        String hash2 = hasher.hash("super-secret-password");

        assertThat(hash1).startsWith("$2").isNotEqualTo(hash2);
        assertThat(hasher.verify("super-secret-password", hash1)).isTrue();
        assertThat(hasher.verify("wrong-password", hash1)).isFalse();
        assertThat(hasher.verify("super-secret-password", "")).isFalse();
        assertThat(hasher.verify("super-secret-password", "not-a-bcrypt-hash")).isFalse();
        assertThat(hasher.verify("", hash1)).isFalse();
        assertThat(hasher.verify(null, hash1)).isFalse();
    }

    @Test
    void jwtServiceEnforcesMinimum256BitSecret() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T12:00:00Z"));

        assertThatThrownBy(() -> new JwtService(null, clock))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new JwtService("", clock))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new JwtService("too-short-31-bytes-secret-12345", clock))
                .isInstanceOf(IllegalStateException.class);

        JwtService service = new JwtService(VALID_SECRET, clock);
        assertThat(service).isNotNull();
    }

    @Test
    void jwtServiceMintsAndVerifiesClaimsAndRespectsInjectedClockDeterministically() {
        Instant initial = Instant.parse("2026-12-01T12:00:00Z");
        MutableClock clock = new MutableClock(initial);
        JwtService jwtService = new JwtService(VALID_SECRET, clock);

        UUID dealerId = UUID.randomUUID();
        String token = jwtService.mintAccessToken(dealerId, Role.DEALER);

        DecodedJWT decoded = JWT.decode(token);
        assertThat(decoded.getAlgorithm()).isEqualTo("HS256");
        assertThat(decoded.getSubject()).isEqualTo(dealerId.toString());
        assertThat(decoded.getClaim("role").asString()).isEqualTo("DEALER");
        assertThat(decoded.getIssuedAtAsInstant()).isEqualTo(initial);
        assertThat(decoded.getExpiresAtAsInstant()).isEqualTo(initial.plus(Duration.ofMinutes(15)));

        AuthenticatedPrincipal principal = jwtService.verifyAccessToken(token);
        assertThat(principal.dealerId()).isEqualTo(dealerId);
        assertThat(principal.role()).isEqualTo(Role.DEALER);

        // Valid 1 second before expiration (14m59s)
        clock.advance(Duration.ofMinutes(15).minusSeconds(1));
        assertThat(jwtService.verifyAccessToken(token).dealerId()).isEqualTo(dealerId);

        // Expired at exact expiration boundary (15m00s)
        clock.advance(Duration.ofSeconds(1));
        assertThatThrownBy(() -> jwtService.verifyAccessToken(token))
                .isInstanceOf(UnauthorizedException.class)
                .hasFieldOrPropertyWithValue("code", "TOKEN_EXPIRED");

        // Expired past expiration (15m01s)
        clock.advance(Duration.ofSeconds(1));
        assertThatThrownBy(() -> jwtService.verifyAccessToken(token))
                .isInstanceOf(UnauthorizedException.class)
                .hasFieldOrPropertyWithValue("code", "TOKEN_EXPIRED");
    }

    @Test
    void jwtServiceRejectsTamperedTokensAndAlgNone() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-01T12:00:00Z"));
        JwtService jwtService = new JwtService(VALID_SECRET, clock);
        String validToken = jwtService.mintAccessToken(UUID.randomUUID(), Role.ADMIN);

        String[] parts = validToken.split("\\.");
        assertThat(parts).hasSize(3);
        String tamperedSig = parts[0] + "." + parts[1] + "." + parts[2].substring(0, parts[2].length() - 2) + "AA";
        assertThatThrownBy(() -> jwtService.verifyAccessToken(tamperedSig))
                .isInstanceOf(UnauthorizedException.class)
                .hasFieldOrPropertyWithValue("code", "INVALID_TOKEN");

        String noneHeader = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String algNoneToken = noneHeader + "." + parts[1] + ".";
        assertThatThrownBy(() -> jwtService.verifyAccessToken(algNoneToken))
                .isInstanceOf(UnauthorizedException.class)
                .hasFieldOrPropertyWithValue("code", "INVALID_TOKEN");
    }

    @Test
    void refreshTokenCodecProduces256BitOpaqueTokensAndLowercaseHexSha256() {
        RefreshTokenCodec codec = new RefreshTokenCodec();
        String raw1 = codec.generateRawToken();
        String raw2 = codec.generateRawToken();

        assertThat(raw1).isNotEqualTo(raw2);
        assertThat(Base64.getUrlDecoder().decode(raw1)).hasSize(32);

        String hash = codec.sha256Hex(raw1);
        assertThat(hash).matches("^[0-9a-f]{64}$");
        assertThat(codec.sha256Hex(raw1)).isEqualTo(hash);
    }
}
