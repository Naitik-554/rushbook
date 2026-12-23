package com.rushbook.auth.config;

import java.time.Duration;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** {@code rushbook.auth.*}: validated at startup, so a bad config fails the boot, not the first login. */
@Validated
@ConfigurationProperties("rushbook.auth")
public record AuthProperties(
        @Min(4) @Max(31) int bcryptStrength,
        @NotNull Duration refreshTokenTtl,
        @NotNull @Valid Jwt jwt) {

    /**
     * @param privateKeyPem     PKCS#8 PEM of the RSA signing key; blank means "none configured"
     * @param allowEphemeralKey when no key is configured, generate one at startup (dev/test only)
     */
    public record Jwt(
            @NotBlank String issuer,
            @NotBlank String audience,
            @NotNull Duration accessTokenTtl,
            String privateKeyPem,
            boolean allowEphemeralKey) {
    }
}
