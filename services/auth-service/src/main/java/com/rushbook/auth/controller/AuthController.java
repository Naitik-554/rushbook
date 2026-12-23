package com.rushbook.auth.controller;

import java.net.URI;

import com.rushbook.auth.config.AuthProperties;
import com.rushbook.auth.dto.LoginRequest;
import com.rushbook.auth.dto.RefreshTokenRequest;
import com.rushbook.auth.dto.RegisterRequest;
import com.rushbook.auth.dto.TokenResponse;
import com.rushbook.auth.dto.UserResponse;
import com.rushbook.auth.model.User;
import com.rushbook.auth.service.AuthService;
import com.rushbook.auth.service.TokenPair;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/auth")
class AuthController {

    private final AuthService auth;
    private final long accessTokenSeconds;
    private final long refreshTokenSeconds;

    AuthController(AuthService auth, AuthProperties properties) {
        this.auth = auth;
        this.accessTokenSeconds = properties.jwt().accessTokenTtl().toSeconds();
        this.refreshTokenSeconds = properties.refreshTokenTtl().toSeconds();
    }

    @PostMapping("/register")
    ResponseEntity<UserResponse> register(@Valid @RequestBody RegisterRequest request) {
        User user = auth.register(request.email(), request.password());
        return ResponseEntity.created(URI.create("/api/v1/users/me")).body(UserResponse.from(user));
    }

    /** {@code Cache-Control: no-store}: no proxy or browser may keep a token response (RFC 6749 §5.1). */
    @PostMapping("/login")
    ResponseEntity<TokenResponse> login(@Valid @RequestBody LoginRequest request) {
        return tokens(auth.login(request.email(), request.password()));
    }

    /** One refresh token buys one new pair; the old one is used up (rotation). */
    @PostMapping("/refresh")
    ResponseEntity<TokenResponse> refresh(@Valid @RequestBody RefreshTokenRequest request) {
        return tokens(auth.refresh(request.refreshToken()));
    }

    /** Always 204, known token or not: logout is idempotent and reveals nothing. */
    @PostMapping("/logout")
    ResponseEntity<Void> logout(@Valid @RequestBody RefreshTokenRequest request) {
        auth.logout(request.refreshToken());
        return ResponseEntity.noContent().build();
    }

    private ResponseEntity<TokenResponse> tokens(TokenPair pair) {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(TokenResponse.bearer(pair, accessTokenSeconds, refreshTokenSeconds));
    }
}
