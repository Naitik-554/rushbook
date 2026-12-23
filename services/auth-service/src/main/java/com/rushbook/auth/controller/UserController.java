package com.rushbook.auth.controller;

import java.util.UUID;

import com.rushbook.auth.dto.UserResponse;
import com.rushbook.auth.service.AuthService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/users")
class UserController {

    private final AuthService auth;

    UserController(AuthService auth) {
        this.auth = auth;
    }

    /** The caller's own account. The id comes from the verified token's {@code sub}, never from the request. */
    @GetMapping("/me")
    UserResponse me(@AuthenticationPrincipal Jwt jwt) {
        return UserResponse.from(auth.me(UUID.fromString(jwt.getSubject())));
    }
}
