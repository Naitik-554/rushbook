-- Refresh tokens (design doc §14.2): opaque, stored only as SHA-256, rotated on every use;
-- presenting a token that was already used revokes its whole family.

CREATE TABLE refresh_tokens (
    id               BINARY(16)  NOT NULL,           -- UUIDv7 (DD-20)
    family_id        BINARY(16)  NOT NULL,           -- one login = one family; every rotation stays in it
    user_id          BINARY(16)  NOT NULL,
    token_hash       BINARY(32)  NOT NULL,           -- SHA-256 of the token; the token itself is never stored
    status           VARCHAR(16) NOT NULL,           -- ACTIVE -> ROTATED (used once) | REVOKED (logout, reuse)
    expires_at       DATETIME(6) NOT NULL,           -- UTC
    created_at       DATETIME(6) NOT NULL,
    updated_at       DATETIME(6) NOT NULL,
    -- NULL unless ACTIVE: any number of used tokens per family, but at most one live one. Also the index
    -- that revokes a family: it holds only the live row (see RefreshTokenDao.revokeFamily).
    active_family_id BINARY(16) GENERATED ALWAYS AS (IF(status = 'ACTIVE', family_id, NULL)) STORED,
    PRIMARY KEY (id),
    UNIQUE KEY uq_refresh_token_hash (token_hash),   -- lookup by hash; a collision would be a bug, not luck
    UNIQUE KEY uq_refresh_active_family (active_family_id),
    KEY ix_refresh_user (user_id),
    -- Same schema, so a foreign key is allowed (no cross-schema FKs). Deleting a user ends their sessions.
    CONSTRAINT fk_refresh_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
    CONSTRAINT ck_refresh_status CHECK (status IN ('ACTIVE', 'ROTATED', 'REVOKED'))
) ENGINE = InnoDB;
