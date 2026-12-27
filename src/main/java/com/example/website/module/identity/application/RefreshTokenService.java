package com.example.website.module.identity.application;

import com.example.website.config.AppProperties;
import com.example.website.module.identity.domain.RefreshToken;
import com.example.website.module.identity.infrastructure.persistence.RefreshTokenRepository;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Base64;

@Slf4j
@Service
@RequiredArgsConstructor
public class RefreshTokenService {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final RefreshTokenRepository refreshTokenRepository;
    private final AppProperties props;

    /**
     * Issues a new opaque refresh token for the user and persists only its hash.
     *
     * @return raw token to return to the client (not stored in plain text)
     */
    @Transactional
    public String issue(Long userId) {
        String raw = generateRawToken();
        RefreshToken entity = new RefreshToken();
        entity.setUserId(userId);
        entity.setTokenHash(hash(raw));
        entity.setExpiresAt(LocalDateTime.now().plusDays(props.getJwt().getRefreshExpireDays()));
        refreshTokenRepository.save(entity);
        return raw;
    }

    /**
     * Rotates refresh: revokes the presented token and issues a replacement.
     * A token replayed shortly after it was rotated (lost response, concurrent refresh from
     * the same client) is re-issued instead of being treated as theft; only replays outside
     * that grace window revoke the affected login family.
     *
     * @return user id and raw replacement token, or null when rotation is rejected
     */
    @Transactional
    public RotationResult rotate(String rawToken) {
        if (!StringUtils.hasText(rawToken)) {
            return null;
        }
        String hash = hash(rawToken.trim());
        RefreshToken existing = refreshTokenRepository.findByTokenHashForUpdate(hash).orElse(null);
        LocalDateTime now = LocalDateTime.now();

        if (existing == null) {
            log.warn("refresh rejected reason=unknown");
            return null;
        }

        if (existing.getRevokedAt() != null) {
            if (existing.getReplacedByHash() == null) {
                log.warn("refresh rejected reason=revoked userId={} tokenId={}",
                        existing.getUserId(), existing.getId());
                return null;
            }
            Long family = resolveFamily(existing);
            if (family == null) {
                log.warn("refresh rejected reason=missing_successor userId={} tokenId={}",
                        existing.getUserId(), existing.getId());
                return null;
            }
            if (isReplayWithinGrace(existing, now)) {
                // A logout, password change or family revocation wins over grace.
                if (refreshTokenRepository.lockActiveFamily(existing.getUserId(), family, now).isEmpty()) {
                    log.warn("refresh rejected reason=inactive_family userId={} familyId={}",
                            existing.getUserId(), family);
                    return null;
                }
                log.warn("refresh replay within grace userId={} tokenId={} familyId={}",
                        existing.getUserId(), existing.getId(), family);
                return issueReplacement(existing, now);
            }
            int count = refreshTokenRepository.revokeFamily(existing.getUserId(), family, now);
            log.warn("refresh replay outside grace userId={} tokenId={} familyId={} ageSeconds={} revoked={}",
                    existing.getUserId(), existing.getId(), family,
                    Duration.between(existing.getRevokedAt(), now).getSeconds(), count);
            return null;
        }
        if (!existing.isActive(now)) {
            existing.setRevokedAt(now);
            log.warn("refresh rejected reason=expired userId={} tokenId={}", existing.getUserId(), existing.getId());
            return null;
        }
        if (existing.getFamilyId() == null) existing.setFamilyId(existing.getId());
        existing.setRevokedAt(now);
        return issueReplacement(existing, now);
    }

    // Rows rotated before this deployment have only a forward link. Follow it
    // under lock and adopt the surviving branch without touching other logins.
    private Long resolveFamily(RefreshToken original) {
        RefreshToken current = original;
        while (current.getFamilyId() == null && current.getReplacedByHash() != null) {
            RefreshToken next = refreshTokenRepository.findByTokenHashForUpdate(current.getReplacedByHash())
                    .orElse(null);
            if (next == null || !original.getUserId().equals(next.getUserId()) || next.getId() <= current.getId()) {
                return null;
            }
            current = next;
        }
        if (current.getFamilyId() == null) current.setFamilyId(current.getId());
        original.setFamilyId(current.getFamilyId());
        return current.getFamilyId();
    }

    /**
     * True when the token was revoked by a normal rotation a few minutes ago, i.e. the
     * client most likely never received (or never stored) the replacement token.
     * Tokens revoked by logout, password change or an earlier theft response keep
     * {@code replacedByHash == null} and therefore never qualify.
     */
    private boolean isReplayWithinGrace(RefreshToken token, LocalDateTime now) {
        if (token.getReplacedByHash() == null) {
            return false;
        }
        long graceMinutes = Math.max(0, props.getJwt().getReuseGraceMinutes());
        if (graceMinutes == 0) {
            return false;
        }
        return !token.getRevokedAt().plusMinutes(graceMinutes).isBefore(now);
    }

    /** Preserve the first revocation time across all grace retries. */
    private RotationResult issueReplacement(RefreshToken previous, LocalDateTime now) {
        String raw = generateRawToken();
        String replacementHash = hash(raw);
        previous.setReplacedByHash(replacementHash);
        refreshTokenRepository.save(previous);

        RefreshToken next = new RefreshToken();
        next.setUserId(previous.getUserId());
        next.setFamilyId(previous.getFamilyId());
        next.setTokenHash(replacementHash);
        next.setExpiresAt(now.plusDays(props.getJwt().getRefreshExpireDays()));
        refreshTokenRepository.save(next);
        return new RotationResult(previous.getUserId(), raw);
    }

    @Transactional
    public void revokeRaw(String rawToken) {
        if (!StringUtils.hasText(rawToken)) {
            return;
        }
        RefreshToken token = refreshTokenRepository.findByTokenHashForUpdate(hash(rawToken.trim())).orElse(null);
        if (token == null) return;
        // A lost response may have left another live replacement for this login.
        Long family = resolveFamily(token);
        if (family != null) {
            int count = refreshTokenRepository.revokeFamily(token.getUserId(), family, LocalDateTime.now());
            log.info("refresh logout userId={} familyId={} revoked={}", token.getUserId(), family, count);
        }
    }

    @Transactional
    public void revokeAllForUser(Long userId) {
        if (userId == null) {
            return;
        }
        int count = refreshTokenRepository.revokeAllActiveForUser(userId, LocalDateTime.now());
        log.warn("refresh revoke all userId={} revoked={}", userId, count);
    }

    @Scheduled(fixedDelayString = "${JWT_REFRESH_CLEANUP_INTERVAL_MS:86400000}",
            initialDelayString = "${JWT_REFRESH_CLEANUP_INITIAL_DELAY_MS:120000}")
    @Transactional
    public void removeOldTokens() {
        long retentionDays = Math.max(1, props.getJwt().getCleanupRetentionDays());
        refreshTokenRepository.deleteExpiredOrRevokedBefore(LocalDateTime.now().minusDays(retentionDays));
    }

    static String hash(String raw) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(raw.getBytes(StandardCharsets.UTF_8));
            return toHex(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder hex = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }

    private static String generateRawToken() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @Getter
    @AllArgsConstructor
    public static class RotationResult {
        private final Long userId;
        private final String refreshToken;
    }
}
