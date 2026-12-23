package com.rushbook.auth.dao;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

/** rb_auth.users rejects invalid rows on its own, whatever the code does. */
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

    private void insert(String email, String role) {
        jdbc.sql("""
                        INSERT INTO users (id, email, password_hash, role, created_at, updated_at)
                        VALUES (:id, :email, :hash, :role, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))""")
                .param("id", JdbcTypes.toBytes(UUID.randomUUID()))
                .param("email", email)
                .param("hash", HASH)
                .param("role", role)
                .update();
    }
}
