package com.rushbook.auth.controller;

import java.net.URI;

import com.rushbook.auth.config.AuthProperties;
import com.rushbook.auth.dto.LoginRequest;
import com.rushbook.auth.dto.RegisterRequest;
import com.rushbook.auth.dto.TokenResponse;
import com.rushbook.auth.dto.UserResponse;
import com.rushbook.auth.model.User;
import com.rushbook.auth.service.AccessToken;
import com.rushbook.auth.service.AuthService;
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

    AuthController(AuthService auth, AuthProperties properties) {
        this.auth = auth;
        this.accessTokenSeconds = properties.jwt().accessTokenTtl().toSeconds();
    }

    @PostMapping("/register")
    ResponseEntity<UserResponse> register(@Valid @RequestBody RegisterRequest request) {
        User user = auth.register(request.email(), request.password());
        return ResponseEntity.created(URI.create("/api/v1/users/me")).body(UserResponse.from(user));
    }

    /** {@code Cache-Control: no-store}: no proxy or browser may keep a token response (RFC 6749 §5.1). */
    @PostMapping("/login")
    ResponseEntity<TokenResponse> login(@Valid @RequestBody LoginRequest request) {
        AccessToken token = auth.login(request.email(), request.password());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(TokenResponse.bearer(token.value(), accessTokenSeconds));
    }
}
