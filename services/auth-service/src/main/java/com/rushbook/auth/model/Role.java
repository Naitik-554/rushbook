package com.rushbook.auth.model;

/** RBAC roles (§14.2). Carried in the access token as {@code "roles": ["USER"]}. */
public enum Role {
    USER,
    ADMIN
}
