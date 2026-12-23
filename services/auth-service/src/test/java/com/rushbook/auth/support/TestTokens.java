package com.rushbook.auth.support;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.rushbook.auth.config.AuthProperties;
import com.rushbook.auth.model.Role;
import com.rushbook.auth.model.User;
import com.rushbook.auth.service.TokenIssuer;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/** Builds tokens the service should REJECT: expired, signed by another key, wrong issuer or audience. */
public final class TestTokens {

    private TestTokens() {
    }

    public static AuthProperties properties(String issuer, String audience) {
        return new AuthProperties(4, Duration.ofDays(7), new AuthProperties.Jwt(issuer, audience, Duration.ofMinutes(15), null, true));
    }

    public static String sign(RSAKey key, AuthProperties properties, Instant issuedAt, UUID userId) {
        TokenIssuer issuer = new TokenIssuer(new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(key))), key,
                properties, Clock.fixed(issuedAt, ZoneOffset.UTC));
        return issuer.issue(new User(userId, "x@example.com", "$2a$04$x", Role.USER, issuedAt)).value();
    }
}
