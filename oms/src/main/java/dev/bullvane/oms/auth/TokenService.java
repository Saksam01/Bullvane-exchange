package dev.bullvane.oms.auth;

import dev.bullvane.oms.common.ApiException;
import dev.bullvane.oms.config.BullvaneProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HexFormat;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Short-lived RS256 access tokens and rotating refresh tokens.
 *
 * <p>Refresh tokens are random, stored only as a SHA-256 hash, and single use: refreshing revokes
 * the old one and issues a new one. Presenting a token that was already used means it was stolen
 * (or the client is broken), so every refresh token of that user is revoked.
 */
@Service
public class TokenService {

    public record Tokens(String accessToken, String refreshToken, long expiresInSeconds) {
    }

    private final JwtEncoder encoder;
    private final JdbcClient db;
    private final BullvaneProperties.Jwt cfg;
    private final SecureRandom random = new SecureRandom();

    public TokenService(JwtEncoder encoder, JdbcClient db, BullvaneProperties props) {
        this.encoder = encoder;
        this.db = db;
        this.cfg = props.jwt();
    }

    @Transactional
    public Tokens issue(long userId, String email, String role) {
        Instant now = Instant.now();
        long ttl = cfg.accessTokenMinutes() * 60L;
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(cfg.issuer())
                .subject(Long.toString(userId))
                .issuedAt(now)
                .expiresAt(now.plusSeconds(ttl))
                .claim("email", email)
                .claim("scope", role)
                .build();
        String access = encoder.encode(JwtEncoderParameters.from(
                JwsHeader.with(SignatureAlgorithm.RS256).build(), claims)).getTokenValue();

        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String refresh = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        db.sql("INSERT INTO refresh_tokens (user_id, token_hash, expires_at) VALUES (?, ?, ?)")
                .params(userId, sha256(refresh), Timestamp.from(now.plus(cfg.refreshTokenDays(), ChronoUnit.DAYS)))
                .update();
        return new Tokens(access, refresh, ttl);
    }

    /** Exchanges a refresh token for a new pair. Returns the user id it belonged to. */
    @Transactional(noRollbackFor = ApiException.class)
    public long consume(String refreshToken) {
        var row = db.sql("SELECT id, user_id, expires_at, revoked_at FROM refresh_tokens WHERE token_hash = ? FOR UPDATE")
                .param(sha256(refreshToken))
                .query((rs, n) -> new Object[]{rs.getLong(1), rs.getLong(2), rs.getTimestamp(3), rs.getTimestamp(4)})
                .optional()
                .orElseThrow(TokenService::invalid);
        long id = (long) row[0];
        long userId = (long) row[1];
        if (row[3] != null) {
            revokeAll(userId);                       // reuse of a rotated token: assume theft
            throw invalid();
        }
        if (((Timestamp) row[2]).toInstant().isBefore(Instant.now())) {
            throw invalid();
        }
        db.sql("UPDATE refresh_tokens SET revoked_at = now() WHERE id = ?").param(id).update();
        return userId;
    }

    @Transactional
    public void revoke(String refreshToken) {
        db.sql("UPDATE refresh_tokens SET revoked_at = now() WHERE token_hash = ? AND revoked_at IS NULL")
                .param(sha256(refreshToken)).update();
    }

    private void revokeAll(long userId) {
        db.sql("UPDATE refresh_tokens SET revoked_at = now() WHERE user_id = ? AND revoked_at IS NULL").param(userId).update();
    }

    private static ApiException invalid() {
        return new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_REFRESH_TOKEN", "Refresh token is invalid, expired or already used");
    }

    static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
