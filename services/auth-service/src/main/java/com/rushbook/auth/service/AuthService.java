package com.rushbook.auth.service;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.UUID;

import com.rushbook.auth.dao.UserDao;
import com.rushbook.auth.exception.InvalidCredentialsException;
import com.rushbook.auth.exception.InvalidRefreshTokenException;
import com.rushbook.auth.exception.PasswordTooLongException;
import com.rushbook.auth.exception.UserNotFoundException;
import com.rushbook.auth.model.Role;
import com.rushbook.auth.model.User;
import com.rushbook.data.IdGenerator;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/** Register, log in, refresh, log out, look up the current user. Passwords and tokens are never logged. */
@Service
public class AuthService {

    /** BCrypt reads at most 72 bytes of the password. */
    static final int BCRYPT_MAX_BYTES = 72;

    private final UserDao users;
    private final PasswordEncoder passwords;
    private final TokenIssuer tokens;
    private final RefreshTokenService refreshTokens;
    private final IdGenerator ids;
    private final Clock clock;
    /** A real BCrypt hash of a random value, with the configured cost; see {@link #login}. */
    private final String dummyHash;

    public AuthService(UserDao users, PasswordEncoder passwords, TokenIssuer tokens,
                       RefreshTokenService refreshTokens, IdGenerator ids, Clock clock) {
        this.users = users;
        this.passwords = passwords;
        this.tokens = tokens;
        this.refreshTokens = refreshTokens;
        this.ids = ids;
        this.clock = clock;
        this.dummyHash = passwords.encode(UUID.randomUUID().toString());
    }

    public User register(String email, String password) {
        if (!fitsBcrypt(password)) {
            throw new PasswordTooLongException();
        }
        User user = new User(ids.newId(), User.normalizeEmail(email), passwords.encode(password), Role.USER,
                clock.instant().truncatedTo(ChronoUnit.MICROS));   // DATETIME(6) keeps microseconds
        users.insert(user);
        return user;
    }

    /**
     * Checks the credentials and issues an access token plus the first refresh token of a new family.
     *
     * <p>Every failure is the same {@link InvalidCredentialsException}, and BCrypt runs exactly once on every
     * path that reaches the lookup, so neither the answer nor its timing reveals whether an email is registered.
     */
    public TokenPair login(String email, String password) {
        // Over 72 bytes can never match a BCrypt hash; 401, not 400: a login does not explain password rules.
        if (!fitsBcrypt(password)) {
            throw new InvalidCredentialsException();
        }

        Optional<User> user = users.findByEmail(User.normalizeEmail(email));

        // Unknown email: compare against dummyHash so this path costs the same ~250 ms as a wrong password.
        // Do NOT throw before this line, or "no account" answers measurably faster (timing attack).
        String hash = user.map(User::passwordHash).orElse(dummyHash);
        boolean matches = passwords.matches(password, hash);

        if (user.isEmpty() || !matches) {
            throw new InvalidCredentialsException();
        }
        return new TokenPair(tokens.issue(user.get()), refreshTokens.startFamily(user.get().id()));
    }

    /**
     * Exchanges a refresh token for a new pair. The user is read again, so the new access token carries the
     * CURRENT role (a demoted admin loses ADMIN at the next refresh, within 15 minutes).
     */
    public TokenPair refresh(String rawRefreshToken) {
        RefreshTokenService.Rotation rotation = refreshTokens.rotate(rawRefreshToken);
        User user = users.findById(rotation.userId()).orElseThrow(InvalidRefreshTokenException::new);
        return new TokenPair(tokens.issue(user), rotation.next());
    }

    /** Ends the session the refresh token belongs to. Access tokens already issued live until they expire. */
    public void logout(String rawRefreshToken) {
        refreshTokens.revoke(rawRefreshToken);
    }

    public User me(UUID userId) {
        return users.findById(userId).orElseThrow(UserNotFoundException::new);
    }

    private static boolean fitsBcrypt(String password) {
        return password.getBytes(StandardCharsets.UTF_8).length <= BCRYPT_MAX_BYTES;
    }
}
