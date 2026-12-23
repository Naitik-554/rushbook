package com.rushbook.auth.dto;

import com.rushbook.auth.service.TokenPair;

/** OAuth2-style token response. {@code expiresIn} and {@code refreshExpiresIn} in seconds. */
public record TokenResponse(String accessToken, String tokenType, long expiresIn,
                            String refreshToken, long refreshExpiresIn) {

    public static TokenResponse bearer(TokenPair pair, long accessSeconds, long refreshSeconds) {
        return new TokenResponse(pair.access().value(), "Bearer", accessSeconds, pair.refresh().value(),
                refreshSeconds);
    }

    @Override
    public String toString() {
        return "TokenResponse[accessToken=***, expiresIn=" + expiresIn + ", refreshToken=***, refreshExpiresIn="
                + refreshExpiresIn + "]";
    }
}
