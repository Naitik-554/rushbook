package com.rushbook.auth.dao;

import static com.rushbook.data.JdbcTypes.toBytes;
import static com.rushbook.data.JdbcTypes.toInstant;
import static com.rushbook.data.JdbcTypes.toUtcDateTime;
import static com.rushbook.data.JdbcTypes.toUuid;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

import com.rushbook.auth.exception.EmailAlreadyRegisteredException;
import com.rushbook.auth.model.Role;
import com.rushbook.auth.model.User;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** rb_auth.users. Emails arrive already normalized ({@link User#normalizeEmail}). */
@Repository
public class UserDao {

    private final JdbcClient jdbc;

    public UserDao(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Inserts the user. Two sign-ups with the same email at the same moment: the unique key lets exactly
     * one insert succeed (no check-then-insert race), the other becomes 409.
     */
    public void insert(User user) {
        try {
            jdbc.sql("""
                            INSERT INTO users (id, email, password_hash, role, created_at, updated_at)
                            VALUES (:id, :email, :hash, :role, :now, :now)""")
                    .param("id", toBytes(user.id()))
                    .param("email", user.email())
                    .param("hash", user.passwordHash())
                    .param("role", user.role().name())
                    .param("now", toUtcDateTime(user.createdAt()))
                    .update();
        } catch (DuplicateKeyException e) {
            throw new EmailAlreadyRegisteredException();
        }
    }

    public Optional<User> findByEmail(String normalizedEmail) {
        return jdbc.sql("SELECT id, email, password_hash, role, created_at FROM users WHERE email = :email")
                .param("email", normalizedEmail)
                .query(UserDao::map)
                .optional();
    }

    public Optional<User> findById(UUID id) {
        return jdbc.sql("SELECT id, email, password_hash, role, created_at FROM users WHERE id = :id")
                .param("id", toBytes(id))
                .query(UserDao::map)
                .optional();
    }

    private static User map(ResultSet rs, int rowNum) throws SQLException {
        return new User(
                toUuid(rs.getBytes("id")),
                rs.getString("email"),
                rs.getString("password_hash"),
                Role.valueOf(rs.getString("role")),
                toInstant(rs.getObject("created_at", LocalDateTime.class)));
    }
}
