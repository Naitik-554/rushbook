package com.rushbook.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
import com.rushbook.auth.config.AuthProperties;
import com.rushbook.auth.config.JwtKeyConfig;
import com.rushbook.auth.model.Role;
import com.rushbook.auth.model.User;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

/** The token contract every verifier (gateway, services) relies on. */
class TokenIssuerTest {

    static final RSAKey KEY = JwtKeyConfig.generate();
    static final AuthProperties PROPS = new AuthProperties(4, Duration.ofDays(7),
            new AuthProperties.Jwt("rushbook-auth", "rushbook-api", Duration.ofMinutes(15), null, true));

    // "now" = real time truncated to seconds, so the decoder's exp check passes and iat compares exactly
    final Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    final TokenIssuer issuer = new TokenIssuer(new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(KEY))), KEY,
            PROPS, Clock.fixed(now, ZoneOffset.UTC));
    final User user = new User(UUID.randomUUID(), "a@example.com", "$2a$04$hash", Role.USER, now);

    @Test
    void issue_user_signsRs256WithKidAndStandardClaims() throws Exception {
        AccessToken token = issuer.issue(user);

        Jwt jwt = NimbusJwtDecoder.withPublicKey(KEY.toRSAPublicKey()).build().decode(token.value());
        assertThat(jwt.getHeaders()).containsEntry("alg", "RS256").containsEntry("kid", KEY.getKeyID());
        assertThat(jwt.getSubject()).isEqualTo(user.id().toString());
        assertThat(jwt.getClaimAsString("iss")).isEqualTo("rushbook-auth");   // not getIssuer(): that parses a URL
        assertThat(jwt.getAudience()).containsExactly("rushbook-api");
        assertThat(jwt.getClaimAsStringList("roles")).containsExactly("USER");
        assertThat(jwt.getIssuedAt()).isEqualTo(now);
        assertThat(jwt.getNotBefore()).isEqualTo(now);
        assertThat(jwt.getExpiresAt()).isEqualTo(now.plus(Duration.ofMinutes(15)));
        assertThat(token.expiresAt()).isEqualTo(jwt.getExpiresAt());
        assertThat(jwt.getId()).isNotBlank();
    }

    @Test
    void issue_noPersonalDataOrSecretsInClaims() throws Exception {
        Jwt jwt = NimbusJwtDecoder.withPublicKey(KEY.toRSAPublicKey()).build().decode(issuer.issue(user).value());
        assertThat(jwt.getClaims()).doesNotContainKeys("email", "password", "passwordHash");
        assertThat(jwt.getTokenValue()).doesNotContain("a@example.com");
    }

    @Test
    void issue_twice_eachTokenHasItsOwnJti() throws Exception {
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(KEY.toRSAPublicKey()).build();
        String a = decoder.decode(issuer.issue(user).value()).getId();
        String b = decoder.decode(issuer.issue(user).value()).getId();
        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void issue_verifiedWithAnotherPublicKey_isRejected() throws Exception {
        RSAKey other = JwtKeyConfig.generate();
        String token = issuer.issue(user).value();
        assertThatThrownBy(() -> NimbusJwtDecoder.withPublicKey(other.toRSAPublicKey()).build().decode(token))
                .isInstanceOf(JwtException.class);
    }

    @Test
    void issue_adminUser_carriesAdminRole() throws Exception {
        User admin = new User(UUID.randomUUID(), "root@example.com", "$2a$04$hash", Role.ADMIN, now);
        Jwt jwt = NimbusJwtDecoder.withPublicKey(KEY.toRSAPublicKey()).build().decode(issuer.issue(admin).value());
        assertThat(jwt.getClaimAsStringList("roles")).containsExactly("ADMIN");
    }
}
