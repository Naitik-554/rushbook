package com.rushbook.auth.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.Base64;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import org.junit.jupiter.api.Test;

class JwtKeyConfigTest {

    final JwtKeyConfig config = new JwtKeyConfig();

    @Test
    void fromPem_pkcs8RsaKey_loadsPrivateAndDerivedPublicHalfWithThumbprintKid() throws Exception {
        RSAKey original = JwtKeyConfig.generate();
        String pem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(original.toPrivateKey().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";

        RSAKey loaded = JwtKeyConfig.fromPem(pem);

        assertThat(loaded.isPrivate()).isTrue();
        assertThat(loaded.getModulus()).isEqualTo(original.getModulus());
        assertThat(loaded.getKeyID()).isEqualTo(original.getKeyID());   // same key, same kid
        assertThat(loaded.getAlgorithm()).isEqualTo(JWSAlgorithm.RS256);
        assertThat(loaded.getKeyUse()).isEqualTo(KeyUse.SIGNATURE);
    }

    @Test
    void generate_twice_givesDifferentKeysAndKids() {
        RSAKey a = JwtKeyConfig.generate();
        RSAKey b = JwtKeyConfig.generate();
        assertThat(a.getKeyID()).isNotEqualTo(b.getKeyID());
        assertThat(a.getModulus().decodeToBigInteger().bitLength()).isGreaterThanOrEqualTo(2048);
    }

    @Test
    void fromPem_garbage_failsWithoutEchoingTheInput() {
        String secretLooking = "-----BEGIN PRIVATE KEY-----\nTk9UQUtFWQ==\n-----END PRIVATE KEY-----";
        assertThatThrownBy(() -> JwtKeyConfig.fromPem(secretLooking))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("Tk9UQUtFWQ");
    }

    @Test
    void fromPem_keyShorterThan2048Bits_rejected() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(1024);
        String pem = "-----BEGIN PRIVATE KEY-----\n"
                + Base64.getEncoder().encodeToString(generator.generateKeyPair().getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----";
        assertThatThrownBy(() -> JwtKeyConfig.fromPem(pem))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("2048");
    }

    @Test
    void signingKey_noPemAndEphemeralNotAllowed_failsStartup() {
        AuthProperties properties = new AuthProperties(12, Duration.ofDays(7),
                new AuthProperties.Jwt("rushbook-auth", "rushbook-api", Duration.ofMinutes(15), "  ", false));
        assertThatThrownBy(() -> config.signingKey(properties))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("RB_AUTH_JWT_PRIVATE_KEY");
    }

    @Test
    void signingKey_noPemAndEphemeralAllowed_generatesKey() {
        AuthProperties properties = new AuthProperties(12, Duration.ofDays(7),
                new AuthProperties.Jwt("rushbook-auth", "rushbook-api", Duration.ofMinutes(15), null, true));
        assertThat(config.signingKey(properties).isPrivate()).isTrue();
    }
}
