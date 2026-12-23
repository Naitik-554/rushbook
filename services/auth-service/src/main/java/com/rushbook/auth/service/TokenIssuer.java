package com.rushbook.auth.service;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.nimbusds.jose.jwk.RSAKey;
import com.rushbook.auth.config.AuthProperties;
import com.rushbook.auth.model.User;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

/** Signs RS256 access tokens (DD-24, §14.2). */
@Service
public class TokenIssuer {

    public static final String ROLES_CLAIM = "roles";

    private final JwtEncoder encoder;
    private final RSAKey signingKey;
    private final AuthProperties properties;
    private final Clock clock;

    public TokenIssuer(JwtEncoder encoder, RSAKey signingKey, AuthProperties properties, Clock clock) {
        this.encoder = encoder;
        this.signingKey = signingKey;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Signs a 15-minute RS256 access token for {@code user}.
     *
     * <p>The payload holds only what a verifier needs: who (sub = user id), what they may do (roles), who made
     * it (iss), who it is for (aud), when it is valid (iat / nbf / exp) and a unique id (jti). No email, no
     * hash: a JWT is signed, not encrypted, so anyone holding it can read every claim.
     */
    public AccessToken issue(User user) {
        // One clock read, so iat, nbf and exp agree exactly.
        Instant now = clock.instant();
        Instant expiresAt = now.plus(properties.jwt().accessTokenTtl());

        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(properties.jwt().issuer())                   // iss: "rushbook-auth"
                .audience(List.of(properties.jwt().audience()))      // aud: ["rushbook-api"]
                .subject(user.id().toString())                       // sub: stable user id (emails can change)
                .issuedAt(now)                                       // iat
                .notBefore(now)                                      // nbf
                .expiresAt(expiresAt)                                // exp: now + 15 min
                .id(UUID.randomUUID().toString())                    // jti: unique per token
                .claim(ROLES_CLAIM, List.of(user.role().name()))     // roles: ["USER"] / ["ADMIN"]
                .build();

        // kid names the key, so a verifier picks the right one from JWKS (matters during key rotation).
        JwsHeader header = JwsHeader.with(SignatureAlgorithm.RS256)
                .keyId(signingKey.getKeyID())
                .build();

        // Signs header.payload with the PRIVATE key inside the encoder; returns "xxx.yyy.zzz".
        String token = encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
        return new AccessToken(token, expiresAt);
    }
}
