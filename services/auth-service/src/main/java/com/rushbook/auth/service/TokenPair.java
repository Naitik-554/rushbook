package com.rushbook.auth.service;

/** What login and refresh return: a short-lived JWT plus the refresh token that renews it. */
public record TokenPair(AccessToken access, IssuedRefreshToken refresh) {
}
