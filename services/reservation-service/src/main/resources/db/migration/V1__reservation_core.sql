-- reservation-service schema, part 1: seat reservations (design doc §10.2, §10.3, §12.4, §13).
-- sale_stock, tickets and processed_events arrive in later migrations with the features that use them.
-- Conventions: ids are UUIDv7 in BINARY(16); money is BIGINT minor units + CHAR(3); times are UTC DATETIME(6).

-- One row per seat per event. This row IS the lock: a seat changes owner only through a
-- conditional UPDATE ... WHERE status = 'AVAILABLE' on this row (DD-03).
CREATE TABLE event_seats (
    event_id       BINARY(16)  NOT NULL,
    seat_id        BINARY(16)  NOT NULL,
    section_id     VARCHAR(32) NOT NULL,
    row_label      VARCHAR(8)  NOT NULL,
    seat_label     VARCHAR(8)  NOT NULL,
    price_minor    BIGINT      NOT NULL,
    currency       CHAR(3)     NOT NULL,   -- price snapshot from event-service (DD-02)
    status         ENUM ('AVAILABLE','HELD','SOLD') NOT NULL DEFAULT 'AVAILABLE',
    reservation_id BINARY(16)  NULL,
    version        INT         NOT NULL DEFAULT 0,
    PRIMARY KEY (event_id, seat_id),
    KEY ix_event_section (event_id, section_id),
    CONSTRAINT ck_seat_price CHECK (price_minor >= 0),
    -- a free seat has no owner, a held or sold seat always has one
    CONSTRAINT ck_seat_owner CHECK ((status = 'AVAILABLE') = (reservation_id IS NULL))
);

CREATE TABLE reservations (
    id               BINARY(16)  NOT NULL,
    user_id          BINARY(16)  NOT NULL,
    type             ENUM ('SEAT','QUANTITY') NOT NULL,
    scope_id         BINARY(16)  NOT NULL,      -- event_id for SEAT, flash_sale_id for QUANTITY
    quantity         INT         NOT NULL,
    amount_minor     BIGINT      NOT NULL,
    currency         CHAR(3)     NOT NULL,
    status           ENUM ('HELD','PAYMENT_PENDING','CONFIRMED','RELEASED') NOT NULL,
    release_reason   ENUM ('EXPIRED','PAYMENT_FAILED','USER_RELEASED','ORDER_CANCELLED','REFUNDED') NULL,
    order_id         BINARY(16)  NULL,
    expires_at       DATETIME(6) NOT NULL,
    idempotency_key  VARCHAR(64) NOT NULL,
    version          INT         NOT NULL DEFAULT 0,
    created_at       DATETIME(6) NOT NULL,
    updated_at       DATETIME(6) NOT NULL,
    -- MySQL has no partial unique index: this column is NULL when the reservation is inactive,
    -- and a UNIQUE index ignores NULLs. Result: one active hold per user per event,
    -- one purchase per user per flash sale (DD-18).
    active_scope_key VARBINARY(40) GENERATED ALWAYS AS (
        CASE
            WHEN type = 'SEAT'     AND status IN ('HELD','PAYMENT_PENDING')             THEN CONCAT(scope_id, user_id)
            WHEN type = 'QUANTITY' AND status IN ('HELD','PAYMENT_PENDING','CONFIRMED') THEN CONCAT(scope_id, user_id)
        END) STORED,
    PRIMARY KEY (id),
    UNIQUE KEY uq_active_scope (active_scope_key),
    UNIQUE KEY uq_order (order_id),
    KEY ix_expiry (status, expires_at),
    CONSTRAINT ck_res_quantity CHECK (quantity > 0),
    CONSTRAINT ck_res_amount CHECK (amount_minor >= 0),
    -- a release reason exists exactly when the reservation is released
    CONSTRAINT ck_res_release_reason CHECK ((status = 'RELEASED') = (release_reason IS NOT NULL))
);

CREATE TABLE reservation_seats (
    reservation_id  BINARY(16) NOT NULL,
    event_id        BINARY(16) NOT NULL,
    seat_id         BINARY(16) NOT NULL,
    price_minor     BIGINT     NOT NULL,
    active          BOOLEAN    NOT NULL,        -- flipped in the same tx as the parent status
    active_seat_key VARBINARY(32) GENERATED ALWAYS AS (IF(active, CONCAT(event_id, seat_id), NULL)) STORED,
    PRIMARY KEY (reservation_id, seat_id),
    UNIQUE KEY uq_active_seat (active_seat_key) -- second guard against double holds
);

-- Idempotency guarantee (DD-22, §13). The row is inserted FIRST in the business transaction:
-- a concurrent duplicate blocks on this primary key until the first transaction ends, then
-- either sees the stored response (commit) or proceeds itself (rollback).
-- Failed requests roll back, so they are never stored and a retry runs again.
CREATE TABLE idempotency_keys (
    user_id         BINARY(16)  NOT NULL,
    scope           VARCHAR(64) NOT NULL,       -- endpoint, e.g. 'POST /api/v1/reservations/seats'
    idem_key        VARCHAR(64) NOT NULL,
    fingerprint     BINARY(32)  NOT NULL,       -- SHA-256 of method + path + canonical JSON body
    response_status SMALLINT    NOT NULL,
    response_body   JSON        NOT NULL,
    resource_id     BINARY(16)  NULL,           -- e.g. the reservation id
    created_at      DATETIME(6) NOT NULL,
    expires_at      DATETIME(6) NOT NULL,       -- created_at + 24 h; purged by a later job
    PRIMARY KEY (user_id, scope, idem_key),
    KEY ix_idem_expires (expires_at)
);

-- Transactional outbox (DD-15, §12.4). Final shape: the S3 publisher reads
-- WHERE status = 'NEW' ORDER BY id; UUIDv7 ids make id order = creation order.
-- Monthly partitioning (DD-19) can later use RANGE COLUMNS(id) on UUIDv7 month boundaries,
-- so the primary key does not need to change.
CREATE TABLE outbox_events (
    id             BINARY(16)   NOT NULL,       -- = envelope eventId
    aggregate_type VARCHAR(64)  NOT NULL,       -- 'Reservation'
    aggregate_id   BINARY(16)   NOT NULL,       -- Kafka key (reservationId)
    event_type     VARCHAR(64)  NOT NULL,       -- 'ReservationHeld', 'ReservationReleased', ...
    event_version  INT          NOT NULL,
    topic          VARCHAR(128) NOT NULL,
    payload        JSON         NOT NULL,       -- full envelope, §12.3
    headers        JSON         NULL,           -- e.g. traceparent
    status         ENUM ('NEW','SENT') NOT NULL DEFAULT 'NEW',
    occurred_at    DATETIME(6)  NOT NULL,
    sent_at        DATETIME(6)  NULL,
    PRIMARY KEY (id),
    KEY ix_outbox_status_id (status, id)
);
