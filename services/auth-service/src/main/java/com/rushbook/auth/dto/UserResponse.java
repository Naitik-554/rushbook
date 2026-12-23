package com.rushbook.auth.dto;

import java.time.Instant;
import java.util.UUID;

import com.rushbook.auth.model.Role;
import com.rushbook.auth.model.User;

/** Public view of a user: never the password hash. */
public record UserResponse(UUID id, String email, Role role, Instant createdAt) {

    public static UserResponse from(User user) {
        return new UserResponse(user.id(), user.email(), user.role(), user.createdAt());
    }
}
