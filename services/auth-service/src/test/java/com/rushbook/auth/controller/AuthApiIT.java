package com.rushbook.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.UUID;

import com.jayway.jsonpath.JsonPath;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.rushbook.auth.config.JwtKeyConfig;
import com.rushbook.auth.support.MySqlTestcontainer;
import com.rushbook.auth.support.TestTokens;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Register, login, /users/me and JWKS through the full Spring Security filter chain, real MySQL. */
@SpringBootTest
@AutoConfigureMockMvc
@Import(MySqlTestcontainer.class)
class AuthApiIT {

    static final String PASSWORD = "correct-horse-42";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    RSAKey signingKey;

    String email;

    @BeforeEach
    void setUp() {
        email = "user-" + UUID.randomUUID() + "@example.com";   // fresh account per test, shared DB
    }

    // ── register ────────────────────────────────────────────────────────────────────

    @Test
    void register_validRequest_returns201WithUserAndNoPasswordOrHash() throws Exception {
        register(email, PASSWORD)
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/v1/users/me"))
                .andExpect(jsonPath("$.id").isNotEmpty())
                .andExpect(jsonPath("$.email").value(email))
                .andExpect(jsonPath("$.role").value("USER"))
                .andExpect(jsonPath("$.password").doesNotExist())
                .andExpect(jsonPath("$.passwordHash").doesNotExist());
    }

    @Test
    void register_storesBcryptHashNeverThePassword() throws Exception {
        register(email, PASSWORD).andExpect(status().isCreated());

        String hash = jdbc.sql("SELECT password_hash FROM users WHERE email = :e").param("e", email)
                .query(String.class).single();
        assertThat(hash).startsWith("$2a$").hasSize(60).doesNotContain(PASSWORD);
    }

    @Test
    void register_sameEmailDifferentCase_returns409() throws Exception {
        register(email, PASSWORD).andExpect(status().isCreated());

        register(email.toUpperCase(), "another-pass-1")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("EMAIL_ALREADY_REGISTERED"));
    }

    @Test
    void register_invalidEmailAndShortPassword_returns400ListingFieldsWithoutEchoingPassword() throws Exception {
        register("not-an-email", "short")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.errors[*]").value(hasItem(startsWith("email:"))))
                .andExpect(jsonPath("$.errors[*]").value(hasItem(startsWith("password:"))))
                .andExpect(content().string(not(org.hamcrest.Matchers.containsString("\"short\""))));
    }

    @Test
    void register_passwordOver72BytesInUtf8_returns400() throws Exception {
        register(email, "\u00e9".repeat(37))   // 37 characters pass @Size, but 74 bytes exceed BCrypt's limit
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    // ── login ───────────────────────────────────────────────────────────────────────

    @Test
    void login_correctCredentials_returnsBearerTokenThatIsNotCached() throws Exception {
        String userId = registeredUserId(email);

        String token = login(email, PASSWORD)
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresIn").value(900))
                .andReturn().getResponse().getContentAsString();

        Jwt jwt = NimbusJwtDecoder.withPublicKey(signingKey.toRSAPublicKey()).build()
                .decode(JsonPath.read(token, "$.accessToken"));
        assertThat(jwt.getSubject()).isEqualTo(userId);
    }

    @Test
    void login_emailInOtherCase_succeeds() throws Exception {
        registeredUserId(email);
        login(email.toUpperCase(), PASSWORD).andExpect(status().isOk());
    }

    @Test
    void login_wrongPasswordAndUnknownEmail_identical401Bodies() throws Exception {
        registeredUserId(email);

        String wrongPassword = login(email, "wrong-password-1")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"))
                .andReturn().getResponse().getContentAsString();
        String unknownEmail = login("ghost-" + UUID.randomUUID() + "@example.com", "wrong-password-1")
                .andExpect(status().isUnauthorized())
                .andReturn().getResponse().getContentAsString();

        assertThat(withoutInstance(unknownEmail)).isEqualTo(withoutInstance(wrongPassword));
    }

    // ── /users/me (resource server: this service verifies its own tokens) ──────────

    @Test
    void me_validToken_returnsOwnAccount() throws Exception {
        String userId = registeredUserId(email);

        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + accessToken(email)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(userId))
                .andExpect(jsonPath("$.email").value(email));
    }

    @Test
    void me_noToken_returns401ProblemDetailsWithBearerChallenge() throws Exception {
        mvc.perform(get("/api/v1/users/me"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("WWW-Authenticate", startsWith("Bearer")))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void me_tamperedToken_returns401() throws Exception {
        registeredUserId(email);
        String token = accessToken(email);
        String[] parts = token.split("\\.");
        // swap the payload for another user's id: the signature no longer matches
        String forged = parts[0] + "." + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(
                ("{\"sub\":\"" + UUID.randomUUID() + "\"}").getBytes()) + "." + parts[2];

        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + forged))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void me_expiredToken_returns401() throws Exception {
        UUID userId = UUID.fromString(registeredUserId(email));
        String expired = TestTokens.sign(signingKey, TestTokens.properties("rushbook-auth", "rushbook-api"),
                Instant.now().minusSeconds(3600), userId);   // exp = 45 min ago, beyond the 60 s skew

        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + expired))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void me_tokenSignedByAnotherKey_returns401() throws Exception {
        UUID userId = UUID.fromString(registeredUserId(email));
        String foreign = TestTokens.sign(JwtKeyConfig.generate(), TestTokens.properties("rushbook-auth", "rushbook-api"),
                Instant.now(), userId);

        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + foreign))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void me_wrongIssuerOrAudience_returns401() throws Exception {
        UUID userId = UUID.fromString(registeredUserId(email));
        String wrongIssuer = TestTokens.sign(signingKey, TestTokens.properties("evil-issuer", "rushbook-api"),
                Instant.now(), userId);
        String wrongAudience = TestTokens.sign(signingKey, TestTokens.properties("rushbook-auth", "other-api"),
                Instant.now(), userId);

        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + wrongIssuer))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + wrongAudience))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void me_validTokenForDeletedUser_returns404() throws Exception {
        String foreignUser = TestTokens.sign(signingKey, TestTokens.properties("rushbook-auth", "rushbook-api"),
                Instant.now(), UUID.randomUUID());

        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + foreignUser))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("USER_NOT_FOUND"));
    }

    // ── JWKS ────────────────────────────────────────────────────────────────────────

    @Test
    void jwks_publicWithoutToken_publishesOnlyThePublicKeyUnderTheTokensKid() throws Exception {
        registeredUserId(email);
        String token = accessToken(email);

        String body = mvc.perform(get("/.well-known/jwks.json"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.keys[0].kty").value("RSA"))
                .andExpect(jsonPath("$.keys[0].alg").value("RS256"))
                .andExpect(jsonPath("$.keys[0].use").value("sig"))
                .andExpect(jsonPath("$.keys[0].d").doesNotExist())    // private exponent
                .andExpect(jsonPath("$.keys[0].p").doesNotExist())
                .andExpect(jsonPath("$.keys[0].q").doesNotExist())
                .andReturn().getResponse().getContentAsString();

        // what the gateway will do: pick the key by kid, verify locally
        RSAKey published = JWKSet.parse(body).getKeys().getFirst().toRSAKey();
        Jwt jwt = NimbusJwtDecoder.withPublicKey(published.toRSAPublicKey()).build().decode(token);
        assertThat(jwt.getHeaders().get("kid")).isEqualTo(published.getKeyID());
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────

    private ResultActions register(String email, String password) throws Exception {
        return mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"));
    }

    private ResultActions login(String email, String password) throws Exception {
        return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}"));
    }

    private String registeredUserId(String email) throws Exception {
        String body = register(email, PASSWORD).andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.id");
    }

    private String accessToken(String email) throws Exception {
        String body = login(email, PASSWORD).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.accessToken");
    }

    /** Problem Details carry the request path in "instance"; both are /login, but compare the rest anyway. */
    private static String withoutInstance(String problemJson) {
        return problemJson.replaceAll("\"instance\":\"[^\"]*\",?", "");
    }
}
