package com.rushbook.auth.service;

import java.time.Instant;

/** A refresh token as handed to the client, once. {@code toString} never prints it. */
public record IssuedRefreshToken(String value, Instant expiresAt) {

    @Override
    public String toString() {
        return "IssuedRefreshToken[value=***, expiresAt=" + expiresAt + "]";
    }
}
