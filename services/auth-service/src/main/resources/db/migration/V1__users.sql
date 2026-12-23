-- auth-service schema rb_auth (design doc §10.1). refresh_tokens arrives with refresh rotation (S2.3b).

CREATE TABLE users (
    id            BINARY(16)   NOT NULL,                 -- UUIDv7 (DD-20)
    -- Stored trimmed + lower-case by the app. utf8mb4_bin: the schema default (0900_ai_ci) is accent-insensitive,
    -- so 'jose@x.com' and the same address with an accented e would collide on the unique key, and the
    -- lower-case CHECK would always pass.
    email         VARCHAR(254) COLLATE utf8mb4_bin NOT NULL,
    password_hash CHAR(60)     NOT NULL,                 -- BCrypt "$2a$12$..." is always 60 chars; never the password
    role          VARCHAR(16)  NOT NULL,
    created_at    DATETIME(6)  NOT NULL,                 -- UTC
    updated_at    DATETIME(6)  NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uq_users_email (email),                   -- decides concurrent sign-ups with the same email
    CONSTRAINT ck_users_role CHECK (role IN ('USER', 'ADMIN')),
    CONSTRAINT ck_users_email_lower CHECK (email = LOWER(email))
) ENGINE = InnoDB;
