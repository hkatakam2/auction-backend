package com.flashdrop.api.service;

import com.flashdrop.api.controller.dto.AuthTokenResponse;
import com.flashdrop.api.error.UnauthorizedException;
import com.flashdrop.api.repository.Dealer;
import com.flashdrop.api.repository.DealerAuthRecord;
import com.flashdrop.api.repository.DealerRepository;
import com.flashdrop.api.repository.RefreshToken;
import com.flashdrop.api.repository.RefreshTokenRepository;
import com.flashdrop.api.security.AuthenticatedPrincipal;
import com.flashdrop.api.security.JwtService;
import com.flashdrop.api.security.PasswordHasher;
import com.flashdrop.api.security.RefreshTokenCodec;
import com.flashdrop.api.security.Role;
import com.flashdrop.api.security.TenantTransactionTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Service
public class AuthService {

    public static final Duration REFRESH_TOKEN_TTL = Duration.ofDays(7);

    private final DealerRepository dealerRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final TenantTransactionTemplate tenantTransactionTemplate;
    private final PasswordHasher passwordHasher;
    private final JwtService jwtService;
    private final RefreshTokenCodec refreshTokenCodec;
    private final Clock clock;

    public AuthService(
            DealerRepository dealerRepository,
            RefreshTokenRepository refreshTokenRepository,
            TenantTransactionTemplate tenantTransactionTemplate,
            PasswordHasher passwordHasher,
            JwtService jwtService,
            RefreshTokenCodec refreshTokenCodec,
            Clock clock
    ) {
        this.dealerRepository = dealerRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.tenantTransactionTemplate = tenantTransactionTemplate;
        this.passwordHasher = passwordHasher;
        this.jwtService = jwtService;
        this.refreshTokenCodec = refreshTokenCodec;
        this.clock = clock;
    }

    @Transactional
    public AuthTokenResponse login(String email, String password) {
        Optional<DealerAuthRecord> maybeDealer = dealerRepository.findAuthByEmail(email);
        if (maybeDealer.isEmpty()) {
            passwordHasher.dummyVerify();
            throw new UnauthorizedException("INVALID_CREDENTIALS", "Invalid email or password");
        }

        DealerAuthRecord dealer = maybeDealer.get();
        if (!passwordHasher.verify(password, dealer.passwordHash())) {
            throw new UnauthorizedException("INVALID_CREDENTIALS", "Invalid email or password");
        }

        Instant now = clock.instant();
        UUID tokenFamilyId = UUID.randomUUID();
        String rawRefreshToken = refreshTokenCodec.generateRawToken();
        String tokenHash = refreshTokenCodec.sha256Hex(rawRefreshToken);

        RefreshToken refreshToken = new RefreshToken(
                UUID.randomUUID(),
                dealer.id(),
                tokenFamilyId,
                tokenHash,
                now.plus(REFRESH_TOKEN_TTL),
                null,
                null,
                now
        );
        refreshTokenRepository.insert(refreshToken);

        Role role = Role.fromClaim(dealer.role());
        String accessToken = jwtService.mintAccessToken(dealer.id(), role);
        return new AuthTokenResponse(accessToken, rawRefreshToken, JwtService.ACCESS_TOKEN_TTL_SECONDS);
    }

    @Transactional(noRollbackFor = UnauthorizedException.class)
    public AuthTokenResponse refresh(String rawRefreshToken) {
        String tokenHash = refreshTokenCodec.sha256Hex(rawRefreshToken);
        RefreshToken existing = refreshTokenRepository.findByTokenHashForUpdate(tokenHash)
                .orElseThrow(() -> new UnauthorizedException("INVALID_REFRESH_TOKEN", "Invalid refresh token"));

        Instant now = clock.instant();
        if (existing.revokedAt() != null) {
            // Reuse of a revoked refresh token compromises the entire family -> revoke all tokens in family
            refreshTokenRepository.revokeFamily(existing.tokenFamilyId(), now);
            throw new UnauthorizedException("REFRESH_TOKEN_REUSED", "Refresh token reuse detected; token family revoked");
        }

        if (!existing.expiresAt().isAfter(now)) {
            throw new UnauthorizedException("REFRESH_TOKEN_EXPIRED", "Refresh token has expired");
        }

        Optional<Dealer> maybeDealer = tenantTransactionTemplate.executeWithPrincipal(
                new AuthenticatedPrincipal(existing.dealerId(), Role.DEALER),
                false,
                () -> dealerRepository.findById(existing.dealerId())
        );
        if (maybeDealer.isEmpty() || !"ACTIVE".equals(maybeDealer.get().status())) {
            refreshTokenRepository.revokeFamily(existing.tokenFamilyId(), now);
            throw new UnauthorizedException("ACCOUNT_INACTIVE", "Dealer account is not active");
        }
        Dealer dealer = maybeDealer.get();

        String newRawRefreshToken = refreshTokenCodec.generateRawToken();
        String newTokenHash = refreshTokenCodec.sha256Hex(newRawRefreshToken);
        RefreshToken replacement = new RefreshToken(
                UUID.randomUUID(),
                dealer.id(),
                existing.tokenFamilyId(),
                newTokenHash,
                now.plus(REFRESH_TOKEN_TTL),
                null,
                null,
                now
        );
        refreshTokenRepository.insert(replacement);
        refreshTokenRepository.markRotated(existing.id(), now, replacement.id());

        Role role = Role.fromClaim(dealer.role());
        String accessToken = jwtService.mintAccessToken(dealer.id(), role);
        return new AuthTokenResponse(accessToken, newRawRefreshToken, JwtService.ACCESS_TOKEN_TTL_SECONDS);
    }

    @Transactional
    public void logout(String rawRefreshToken) {
        String tokenHash = refreshTokenCodec.sha256Hex(rawRefreshToken);
        refreshTokenRepository.findByTokenHashForUpdate(tokenHash)
                .ifPresent(token -> refreshTokenRepository.revokeFamily(token.tokenFamilyId(), clock.instant()));
    }
}
