package com.rushbook.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.UUID;

import com.jayway.jsonpath.JsonPath;
import com.rushbook.auth.support.MySqlTestcontainer;
import com.rushbook.auth.util.OpaqueTokens;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Refresh rotation, reuse detection and logout through HTTP, real MySQL (design doc §14.2). */
@SpringBootTest
@AutoConfigureMockMvc
@Import(MySqlTestcontainer.class)
class RefreshApiIT {

    static final String PASSWORD = "correct-horse-42";
    static final String REUSE_METRIC = "rushbook.auth.refresh.reuse";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    JwtDecoder jwtDecoder;

    @Autowired
    MeterRegistry meters;

    String email;

    @BeforeEach
    void setUp() throws Exception {
        email = "refresh-" + UUID.randomUUID() + "@example.com";
        mvc.perform(post("/api/v1/auth/register").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"))
                .andExpect(status().isCreated());
    }

    // ── login ───────────────────────────────────────────────────────────────────────

    @Test
    void login_returnsRefreshTokenWithSevenDayLifetime() throws Exception {
        login().andExpect(status().isOk())
                .andExpect(jsonPath("$.refreshToken").isString())
                .andExpect(jsonPath("$.refreshExpiresIn").value(604_800));
    }

    @Test
    void login_storesOnlyTheSha256OfTheRefreshToken() throws Exception {
        String refresh = refreshTokenFrom(login());

        List<byte[]> stored = jdbc.sql("""
                        SELECT rt.token_hash FROM refresh_tokens rt JOIN users u ON u.id = rt.user_id
                        WHERE u.email = :e""").param("e", email).query(byte[].class).list();
        assertThat(stored).hasSize(1);
        assertThat(stored.get(0)).isEqualTo(OpaqueTokens.sha256(refresh));   // 32 bytes; the 43-char token is nowhere
    }

    @Test
    void login_twice_startsTwoIndependentFamilies() throws Exception {
        refreshTokenFrom(login());
        refreshTokenFrom(login());

        assertThat(familiesOfUser()).isEqualTo(2);
    }

    // ── refresh ─────────────────────────────────────────────────────────────────────

    @Test
    void refresh_validToken_returnsNewPairAndUsesUpTheOldOne() throws Exception {
        String first = refreshTokenFrom(login());

        String body = refresh(first)
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresIn").value(900))
                .andExpect(jsonPath("$.refreshExpiresIn").value(604_800))
                .andReturn().getResponse().getContentAsString();

        String second = JsonPath.read(body, "$.refreshToken");
        String access = JsonPath.read(body, "$.accessToken");
        assertThat(second).isNotEqualTo(first);
        assertThat(statusOf(first)).isEqualTo("ROTATED");
        assertThat(statusOf(second)).isEqualTo("ACTIVE");
        assertThat(familyOf(second)).isEqualTo(familyOf(first));
        mvc.perform(get("/api/v1/users/me").header("Authorization", "Bearer " + access))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.email").value(email));
    }

    @Test
    void refresh_chainOfRotations_eachTokenWorksExactlyOnce() throws Exception {
        String token = refreshTokenFrom(login());
        for (int i = 0; i < 3; i++) {
            token = refreshTokenFrom(refresh(token).andExpect(status().isOk()));
        }

        assertThat(familiesOfUser()).isEqualTo(1);
        assertThat(jdbc.sql("""
                        SELECT COUNT(*) FROM refresh_tokens rt JOIN users u ON u.id = rt.user_id
                        WHERE u.email = :e AND rt.status = 'ACTIVE'""").param("e", email)
                .query(Integer.class).single()).isEqualTo(1);
    }

    /**
     * Theft scenario: the attacker copied token 1. The user refreshes (gets token 2), then the attacker presents
     * token 1. We cannot tell who is who, so the whole family dies, including the user's token 2.
     */
    @Test
    void refresh_reusedToken_401AndRevokesTheWholeFamily() throws Exception {
        String stolen = refreshTokenFrom(login());
        String current = refreshTokenFrom(refresh(stolen).andExpect(status().isOk()));
        double reuseBefore = reuseCount();

        refresh(stolen)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_REFRESH_TOKEN"));

        assertThat(statusOf(current)).isEqualTo("REVOKED");
        refresh(current).andExpect(status().isUnauthorized());
        assertThat(reuseCount()).isEqualTo(reuseBefore + 2);   // the stolen token, then the revoked one
    }

    @Test
    void refresh_reuseInOneFamily_leavesOtherSessionsAlone() throws Exception {
        String phone = refreshTokenFrom(login());
        String laptop = refreshTokenFrom(login());
        refresh(laptop).andExpect(status().isOk());

        refresh(laptop).andExpect(status().isUnauthorized());   // reuse on the laptop family

        refresh(phone).andExpect(status().isOk());
    }

    @Test
    void refresh_expiredToken_401WithoutRevokingTheFamily() throws Exception {
        String token = refreshTokenFrom(login());
        jdbc.sql("UPDATE refresh_tokens SET expires_at = UTC_TIMESTAMP(6) - INTERVAL 1 MINUTE WHERE token_hash = :h")
                .param("h", OpaqueTokens.sha256(token)).update();
        double reuseBefore = reuseCount();

        refresh(token)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_REFRESH_TOKEN"));

        assertThat(statusOf(token)).isEqualTo("ACTIVE");   // expired is not stolen: nothing to revoke
        assertThat(reuseCount()).isEqualTo(reuseBefore);
    }

    @Test
    void refresh_unknownToken_401() throws Exception {
        refresh(OpaqueTokens.generate())
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_REFRESH_TOKEN"));
    }

    @Test
    void refresh_blankToken_400() throws Exception {
        refresh(" ")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    @Test
    void refresh_roleChangedSinceLogin_newAccessTokenCarriesCurrentRole() throws Exception {
        String token = refreshTokenFrom(login());
        jdbc.sql("UPDATE users SET role = 'ADMIN' WHERE email = :e").param("e", email).update();

        String access = JsonPath.read(refresh(token).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.accessToken");

        assertThat(jwtDecoder.decode(access).getClaimAsStringList("roles")).containsExactly("ADMIN");
    }

    @Test
    void refresh_userDeleted_401() throws Exception {
        String token = refreshTokenFrom(login());
        jdbc.sql("DELETE FROM users WHERE email = :e").param("e", email).update();

        refresh(token).andExpect(status().isUnauthorized());
    }

    // ── logout ──────────────────────────────────────────────────────────────────────

    @Test
    void logout_thenRefresh_401() throws Exception {
        String token = refreshTokenFrom(login());

        logout(token).andExpect(status().isNoContent());

        assertThat(statusOf(token)).isEqualTo("REVOKED");
        refresh(token).andExpect(status().isUnauthorized());
    }

    @Test
    void logout_afterRotation_endsTheFamilyThroughAnyOfItsTokens() throws Exception {
        String first = refreshTokenFrom(login());
        String second = refreshTokenFrom(refresh(first).andExpect(status().isOk()));

        logout(first).andExpect(status().isNoContent());   // an old token still identifies the session

        assertThat(statusOf(second)).isEqualTo("REVOKED");
    }

    @Test
    void logout_repeatedOrUnknownToken_still204() throws Exception {
        String token = refreshTokenFrom(login());
        logout(token).andExpect(status().isNoContent());

        logout(token).andExpect(status().isNoContent());
        logout(OpaqueTokens.generate()).andExpect(status().isNoContent());
    }

    // ── helpers ─────────────────────────────────────────────────────────────────────

    private ResultActions login() throws Exception {
        return mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"" + email + "\",\"password\":\"" + PASSWORD + "\"}"));
    }

    private ResultActions refresh(String token) throws Exception {
        return mvc.perform(post("/api/v1/auth/refresh").contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"" + token + "\"}"));
    }

    private ResultActions logout(String token) throws Exception {
        return mvc.perform(post("/api/v1/auth/logout").contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"" + token + "\"}"));
    }

    private static String refreshTokenFrom(ResultActions response) throws Exception {
        return JsonPath.read(response.andExpect(status().isOk()).andReturn().getResponse().getContentAsString(),
                "$.refreshToken");
    }

    private String statusOf(String token) {
        return jdbc.sql("SELECT status FROM refresh_tokens WHERE token_hash = :h")
                .param("h", OpaqueTokens.sha256(token)).query(String.class).single();
    }

    private String familyOf(String token) {
        return jdbc.sql("SELECT HEX(family_id) FROM refresh_tokens WHERE token_hash = :h")
                .param("h", OpaqueTokens.sha256(token)).query(String.class).single();
    }

    private int familiesOfUser() {
        return jdbc.sql("""
                        SELECT COUNT(DISTINCT rt.family_id) FROM refresh_tokens rt JOIN users u ON u.id = rt.user_id
                        WHERE u.email = :e""").param("e", email).query(Integer.class).single();
    }

    private double reuseCount() {
        return meters.counter(REUSE_METRIC).count();
    }
}
