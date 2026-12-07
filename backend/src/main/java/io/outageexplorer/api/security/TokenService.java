package io.outageexplorer.api.security;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import io.outageexplorer.api.AppProperties;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.stereotype.Component;

/**
 * Issues and verifies the bearer tokens: JWTs signed with HMAC-SHA256 by this service.
 * Simplified on purpose (the brief allows it): one symmetric key, no refresh tokens, no
 * revocation. A token carries the user's name and role and is valid until it expires.
 */
@Component
public class TokenService {

    public static final String ROLE_CLAIM = "role";
    private static final String ISSUER = "outage-explorer";
    private static final Logger log = LoggerFactory.getLogger(TokenService.class);

    public record IssuedToken(String value, Instant expiresAt) {}

    private final JwtEncoder encoder;
    private final JwtDecoder decoder;
    private final AppProperties properties;
    private final Clock clock = Clock.systemUTC();

    public TokenService(AppProperties properties) {
        this.properties = properties;
        byte[] secret;
        String configured = properties.auth().tokenSecret();
        if (configured == null || configured.isBlank()) {
            secret = new byte[32];
            new SecureRandom().nextBytes(secret);
            log.warn("AUTH_TOKEN_SECRET is not set: using a random key, so tokens stop working when the process restarts");
        } else {
            secret = configured.getBytes(StandardCharsets.UTF_8);
            if (secret.length < 32) {
                throw new IllegalStateException("AUTH_TOKEN_SECRET must be at least 32 bytes for HS256");
            }
        }
        SecretKey key = new SecretKeySpec(secret, "HmacSHA256");
        this.encoder = new NimbusJwtEncoder(new ImmutableSecret<>(key));
        this.decoder = NimbusJwtDecoder.withSecretKey(key).macAlgorithm(MacAlgorithm.HS256).build();
    }

    public IssuedToken issue(AppUser user) {
        Instant now = clock.instant();
        Instant expiresAt = now.plus(properties.auth().tokenTtl());
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(ISSUER)
                .subject(user.username())
                .claim(ROLE_CLAIM, user.role().name())
                .issuedAt(now)
                .expiresAt(expiresAt)
                .build();
        JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
        return new IssuedToken(encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue(), expiresAt);
    }

    /** Used by Spring Security to verify the signature and expiry of every incoming token. */
    public JwtDecoder decoder() {
        return decoder;
    }
}
