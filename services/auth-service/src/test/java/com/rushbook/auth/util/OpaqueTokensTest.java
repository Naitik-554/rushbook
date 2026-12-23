package com.rushbook.auth.util;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Set;

import org.junit.jupiter.api.Test;

class OpaqueTokensTest {

    @Test
    void generate_returns43UrlSafeCharactersWithoutPadding() {
        assertThat(OpaqueTokens.generate()).matches("[A-Za-z0-9_-]{43}");
    }

    @Test
    void generate_carries32RandomBytes() {
        assertThat(Base64.getUrlDecoder().decode(OpaqueTokens.generate())).hasSize(32);
    }

    @Test
    void generate_manyCalls_allDistinct() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 10_000; i++) {
            seen.add(OpaqueTokens.generate());
        }
        assertThat(seen).hasSize(10_000);
    }

    @Test
    void sha256_knownTestVector() {
        // FIPS 180-2 example: SHA-256("abc")
        assertThat(HexFormat.of().formatHex(OpaqueTokens.sha256("abc")))
                .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad");
    }

    @Test
    void sha256_isDeterministic32BytesAndDiffersPerInput() {
        String token = OpaqueTokens.generate();
        assertThat(OpaqueTokens.sha256(token)).hasSize(32).isEqualTo(OpaqueTokens.sha256(token));
        assertThat(OpaqueTokens.sha256(token)).isNotEqualTo(OpaqueTokens.sha256(token + "x"));
    }
}
