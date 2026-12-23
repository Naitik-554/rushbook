package com.rushbook.auth.config;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Base64;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The RS256 signing key (DD-24). Private half signs access tokens; public half is published at
 * {@code /.well-known/jwks.json} so the gateway and every service verify tokens locally.
 *
 * <p>Production: the PEM comes from the environment / a Kubernetes Secret, shared by every instance.
 * Dev/test: with {@code allow-ephemeral-key=true} and no PEM, a throwaway key is generated at startup.
 * Neither key material nor the PEM is ever logged.
 *
 * <p>{@code kid} is the RFC 7638 thumbprint of the public key: stable for the same key, different for a new
 * one, so a future key rotation can publish old and new keys side by side and verifiers pick by {@code kid}.
 */
@Configuration(proxyBeanMethods = false)
public class JwtKeyConfig {

    private static final Logger log = LoggerFactory.getLogger(JwtKeyConfig.class);

    @Bean
    RSAKey signingKey(AuthProperties properties) {
        AuthProperties.Jwt jwt = properties.jwt();
        if (jwt.privateKeyPem() != null && !jwt.privateKeyPem().isBlank()) {
            return fromPem(jwt.privateKeyPem());
        }
        if (!jwt.allowEphemeralKey()) {
            throw new IllegalStateException("No JWT signing key: set RB_AUTH_JWT_PRIVATE_KEY (PKCS#8 PEM), "
                    + "or rushbook.auth.jwt.allow-ephemeral-key=true for local development only");
        }
        log.warn("Using an ephemeral JWT signing key: tokens stop verifying when this instance restarts");
        return generate();
    }

    /** Parses a PKCS#8 "BEGIN PRIVATE KEY" PEM and derives the public key from its CRT parameters. */
    public static RSAKey fromPem(String pem) {
        try {
            String base64 = pem.replace("-----BEGIN PRIVATE KEY-----", "")
                    .replace("-----END PRIVATE KEY-----", "")
                    .replaceAll("\\s", "");
            byte[] der = Base64.getDecoder().decode(base64.getBytes(StandardCharsets.US_ASCII));
            KeyFactory rsa = KeyFactory.getInstance("RSA");
            RSAPrivateCrtKey privateKey = (RSAPrivateCrtKey) rsa.generatePrivate(new PKCS8EncodedKeySpec(der));
            RSAPublicKey publicKey = (RSAPublicKey) rsa.generatePublic(
                    new RSAPublicKeySpec(privateKey.getModulus(), privateKey.getPublicExponent()));
            return build(publicKey, privateKey);
        } catch (GeneralSecurityException | IllegalArgumentException | ClassCastException e) {
            // Never include the PEM in the message.
            throw new IllegalStateException("RB_AUTH_JWT_PRIVATE_KEY is not a valid PKCS#8 RSA private key PEM", e);
        }
    }

    public static RSAKey generate() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair pair = generator.generateKeyPair();
            return build((RSAPublicKey) pair.getPublic(), (RSAPrivateCrtKey) pair.getPrivate());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot generate an RSA key", e);
        }
    }

    private static RSAKey build(RSAPublicKey publicKey, RSAPrivateCrtKey privateKey) {
        if (publicKey.getModulus().bitLength() < 2048) {
            throw new IllegalStateException("JWT signing key must be at least 2048 bits");
        }
        try {
            return new RSAKey.Builder(publicKey)
                    .privateKey(privateKey)
                    .keyUse(KeyUse.SIGNATURE)
                    .algorithm(JWSAlgorithm.RS256)
                    .keyIDFromThumbprint()
                    .build();
        } catch (JOSEException e) {
            throw new IllegalStateException("Cannot compute the key id", e);
        }
    }
}
