package com.rushbook.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import com.rushbook.auth.dao.UserDao;
import com.rushbook.auth.exception.InvalidCredentialsException;
import com.rushbook.auth.exception.InvalidRefreshTokenException;
import com.rushbook.auth.exception.PasswordTooLongException;
import com.rushbook.auth.model.Role;
import com.rushbook.auth.model.User;
import com.rushbook.data.IdGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.password.PasswordEncoder;

/** Login, refresh, logout and register rules, without a database. */
class AuthServiceTest {

    static final String DUMMY_HASH = "$2a$04$dummydummydummydummydummydummydummydummydummydummydum";
    static final Instant NOW = Instant.parse("2026-12-22T10:00:00Z");

    UserDao users;
    PasswordEncoder passwords;
    TokenIssuer tokens;
    RefreshTokenService refreshTokens;
    AuthService service;
    User alice;

    @BeforeEach
    void setUp() {
        users = mock(UserDao.class);
        passwords = mock(PasswordEncoder.class);
        tokens = mock(TokenIssuer.class);
        refreshTokens = mock(RefreshTokenService.class);
        when(passwords.encode(anyString())).thenReturn(DUMMY_HASH);   // also the constructor's dummy hash
        service = new AuthService(users, passwords, tokens, refreshTokens, new IdGenerator(), Clock.fixed(NOW, ZoneOffset.UTC));
        alice = new User(UUID.randomUUID(), "alice@example.com", "$2a$04$alicesHash", Role.USER, NOW);
    }

    @Test
    void login_correctPassword_issuesAccessTokenAndStartsRefreshFamily() {
        when(users.findByEmail("alice@example.com")).thenReturn(Optional.of(alice));
        when(passwords.matches("s3cret-pass", alice.passwordHash())).thenReturn(true);
        AccessToken access = new AccessToken("jwt", NOW.plusSeconds(900));
        IssuedRefreshToken refresh = new IssuedRefreshToken("opaque", NOW.plusSeconds(604_800));
        when(tokens.issue(alice)).thenReturn(access);
        when(refreshTokens.startFamily(alice.id())).thenReturn(refresh);

        assertThat(service.login("alice@example.com", "s3cret-pass")).isEqualTo(new TokenPair(access, refresh));
    }

    @Test
    void login_emailWithSpacesAndCapitals_isNormalizedBeforeLookup() {
        when(users.findByEmail("alice@example.com")).thenReturn(Optional.of(alice));
        when(passwords.matches("s3cret-pass", alice.passwordHash())).thenReturn(true);

        service.login("  Alice@Example.COM ", "s3cret-pass");

        verify(users).findByEmail("alice@example.com");
    }

    @Test
    void login_wrongPassword_invalidCredentialsAndNoToken() {
        when(users.findByEmail("alice@example.com")).thenReturn(Optional.of(alice));
        when(passwords.matches("wrong-pass", alice.passwordHash())).thenReturn(false);

        assertThatThrownBy(() -> service.login("alice@example.com", "wrong-pass"))
                .isInstanceOf(InvalidCredentialsException.class);
        verify(tokens, never()).issue(any());
        verify(refreshTokens, never()).startFamily(any());
    }

    /**
     * Timing: without an account there is no hash to check, and skipping BCrypt would answer ~250 ms faster,
     * which tells an attacker the email has no account. So BCrypt still runs, against a dummy hash.
     */
    @Test
    void login_unknownEmail_stillRunsBcryptAgainstDummyHashThenInvalidCredentials() {
        when(users.findByEmail("ghost@example.com")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.login("ghost@example.com", "any-password"))
                .isInstanceOf(InvalidCredentialsException.class);
        verify(passwords).matches(eq("any-password"), eq(DUMMY_HASH));
        verify(tokens, never()).issue(any());
    }

    @Test
    void login_unknownEmailEvenIfDummyHashMatched_stillRejected() {
        when(users.findByEmail("ghost@example.com")).thenReturn(Optional.empty());
        when(passwords.matches(anyString(), eq(DUMMY_HASH))).thenReturn(true);

        assertThatThrownBy(() -> service.login("ghost@example.com", "any-password"))
                .isInstanceOf(InvalidCredentialsException.class);
    }

    @Test
    void login_unknownEmailAndWrongPassword_sameMessage() {
        when(users.findByEmail("alice@example.com")).thenReturn(Optional.of(alice));
        when(users.findByEmail("ghost@example.com")).thenReturn(Optional.empty());

        Throwable wrongPassword = catchThrowable(() -> service.login("alice@example.com", "wrong-pass"));
        Throwable unknownEmail = catchThrowable(() -> service.login("ghost@example.com", "wrong-pass"));

        assertThat(wrongPassword).hasMessage(unknownEmail.getMessage());
    }

    @Test
    void login_passwordOver72Bytes_invalidCredentialsWithoutBcrypt() {
        String tooLong = "\u00e9".repeat(37);   // 37 chars, 74 bytes in UTF-8

        assertThatThrownBy(() -> service.login("alice@example.com", tooLong))
                .isInstanceOf(InvalidCredentialsException.class);
        verify(passwords, never()).matches(anyString(), anyString());
    }

    @Test
    void register_newEmail_storesNormalizedEmailBcryptHashAndUserRole() {
        when(passwords.encode("s3cret-pass")).thenReturn("$2a$04$newHash");

        User created = service.register(" Bob@Example.com", "s3cret-pass");

        ArgumentCaptor<User> saved = ArgumentCaptor.forClass(User.class);
        verify(users).insert(saved.capture());
        assertThat(saved.getValue()).isEqualTo(created);
        assertThat(created.email()).isEqualTo("bob@example.com");
        assertThat(created.passwordHash()).isEqualTo("$2a$04$newHash");
        assertThat(created.role()).isEqualTo(Role.USER);
        assertThat(created.createdAt()).isEqualTo(NOW);
    }

    @Test
    void register_passwordOver72Bytes_rejectedBeforeHashing() {
        String tooLong = "\u00e9".repeat(37);

        assertThatThrownBy(() -> service.register("bob@example.com", tooLong))
                .isInstanceOf(PasswordTooLongException.class);
        verify(passwords, never()).encode(tooLong);
        verify(users, never()).insert(any());
    }

    @Test
    void refresh_validToken_issuesAccessTokenWithTheUsersCurrentRole() {
        User promoted = new User(alice.id(), alice.email(), alice.passwordHash(), Role.ADMIN, NOW);
        IssuedRefreshToken next = new IssuedRefreshToken("next", NOW.plusSeconds(604_800));
        AccessToken access = new AccessToken("jwt", NOW.plusSeconds(900));
        when(refreshTokens.rotate("old")).thenReturn(new RefreshTokenService.Rotation(alice.id(), next));
        when(users.findById(alice.id())).thenReturn(Optional.of(promoted));
        when(tokens.issue(promoted)).thenReturn(access);

        assertThat(service.refresh("old")).isEqualTo(new TokenPair(access, next));
    }

    @Test
    void refresh_userNoLongerExists_invalidRefreshToken() {
        IssuedRefreshToken next = new IssuedRefreshToken("next", NOW.plusSeconds(604_800));
        when(refreshTokens.rotate("old")).thenReturn(new RefreshTokenService.Rotation(alice.id(), next));
        when(users.findById(alice.id())).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.refresh("old")).isInstanceOf(InvalidRefreshTokenException.class);
        verify(tokens, never()).issue(any());
    }

    @Test
    void logout_revokesTheTokensFamily() {
        service.logout("opaque");

        verify(refreshTokens).revoke("opaque");
    }

    private static Throwable catchThrowable(Runnable call) {
        return org.assertj.core.api.Assertions.catchThrowable(call::run);
    }
}
