package com.rushbook.auth.service;

import java.time.Instant;

/** A signed access token and when it stops being valid. {@code toString} never prints the token. */
public record AccessToken(String value, Instant expiresAt) {

    @Override
    public String toString() {
        return "AccessToken[value=***, expiresAt=" + expiresAt + "]";
    }
}
