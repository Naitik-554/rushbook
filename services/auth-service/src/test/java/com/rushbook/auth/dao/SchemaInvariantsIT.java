package com.rushbook.auth.dao;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.SecureRandom;
import java.util.UUID;

import com.rushbook.data.JdbcTypes;
import com.rushbook.auth.support.MySqlTestcontainer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;

/** rb_auth.users and refresh_tokens reject invalid rows on their own, whatever the code does. */
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(MySqlTestcontainer.class)
class SchemaInvariantsIT {

    static final String HASH = "$2a$04$abcdefghijklmnopqrstuuJ0Fz9hYp4B2yGQ2x7xvJ0Zx0yq1bW6a";

    @Autowired
    JdbcClient jdbc;

    @Test
    void users_duplicateEmail_rejectedByUniqueKey() {
        insert("dup@example.com", "USER");
        assertThatThrownBy(() -> insert("dup@example.com", "USER")).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void users_upperCaseEmail_rejectedByCheck() {
        assertThatThrownBy(() -> insert("Mixed@Example.com", "USER"))
                .isInstanceOf(DataAccessException.class)   // MySQL error 3819: Spring leaves CHECK uncategorized
                .hasMessageContaining("ck_users_email_lower");
    }

    @Test
    void users_unknownRole_rejectedByCheck() {
        assertThatThrownBy(() -> insert("root@example.com", "ROOT"))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("ck_users_role");
    }

    @Test
    void users_emailsDifferingOnlyByAccent_areDifferentAccounts() {
        insert("rene@example.com", "USER");
        // utf8mb4_bin: the default accent-insensitive collation would call these equal
        assertThatCode(() -> insert("ren\u00e9@example.com", "USER")).doesNotThrowAnyException();
    }

    @Test
    void refreshTokens_unknownStatus_rejectedByCheck() {
        UUID user = insert("rt-status-" + UUID.randomUUID() + "@example.com", "USER");
        assertThatThrownBy(() -> insertRefresh(user, UUID.randomUUID(), "STOLEN"))
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("ck_refresh_status");
    }

    @Test
    void refreshTokens_twoActiveInOneFamily_rejectedButUsedOnesAllowed() {
        UUID user = insert("rt-family-" + UUID.randomUUID() + "@example.com", "USER");
        UUID family = UUID.randomUUID();
        insertRefresh(user, family, "ROTATED");
        insertRefresh(user, family, "ROTATED");
        insertRefresh(user, family, "ACTIVE");

        assertThatThrownBy(() -> insertRefresh(user, family, "ACTIVE")).isInstanceOf(DuplicateKeyException.class);
    }

    @Test
    void refreshTokens_userDeleted_tokensDeletedToo() {
        UUID user = insert("rt-cascade-" + UUID.randomUUID() + "@example.com", "USER");
        insertRefresh(user, UUID.randomUUID(), "ACTIVE");

        jdbc.sql("DELETE FROM users WHERE id = :id").param("id", JdbcTypes.toBytes(user)).update();

        assertThat(jdbc.sql("SELECT COUNT(*) FROM refresh_tokens WHERE user_id = :id")
                .param("id", JdbcTypes.toBytes(user)).query(Integer.class).single()).isZero();
    }

    private void insertRefresh(UUID user, UUID family, String status) {
        jdbc.sql("""
                        INSERT INTO refresh_tokens (id, family_id, user_id, token_hash, status, expires_at,
                                                    created_at, updated_at)
                        VALUES (:id, :family, :user, :hash, :status, UTC_TIMESTAMP(6) + INTERVAL 7 DAY,
                                UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))""")
                .param("id", JdbcTypes.toBytes(UUID.randomUUID()))
                .param("family", JdbcTypes.toBytes(family))
                .param("user", JdbcTypes.toBytes(user))
                .param("hash", randomHash())
                .param("status", status)
                .update();
    }

    private static byte[] randomHash() {
        byte[] hash = new byte[32];
        new SecureRandom().nextBytes(hash);
        return hash;
    }

    private UUID insert(String email, String role) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                        INSERT INTO users (id, email, password_hash, role, created_at, updated_at)
                        VALUES (:id, :email, :hash, :role, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))""")
                .param("id", JdbcTypes.toBytes(id))
                .param("email", email)
                .param("hash", HASH)
                .param("role", role)
                .update();
        return id;
    }
}
