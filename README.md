# RushBook

A distributed backend for scarce inventory — event seats and flash-sale stock — built to stay correct when a million users compete for the same seat or the last few units.

> **Status:** first vertical slice done — the seat-reservation engine (`reservation-service`) runs end to end against MySQL and is proven by tests, including 200 concurrent requests for one seat. Other services follow phase by phase; see the [roadmap](docs/design-decisions.md#22-roadmap).

## Why this project

Booking systems are easy at low traffic and hard during a ticket drop or flash sale. RushBook focuses on the hard parts:

- **No overselling, no double booking** under extreme contention — Redis gates the crowd, MySQL constraints decide the winners.
- **Waiting room** that turns a burst of arrivals into a controlled admission rate.
- **Reservation expiry** racing safely with payment completion.
- **Idempotent APIs and Kafka consumers**, transactional outbox, retries and dead-letter handling.
- **Observability and load testing** — every performance claim backed by a recorded, reproducible run.

## What the first slice proves

**200 concurrent HTTP requests for the same seat → exactly one `201`, 199 × `409`, and SQL afterwards finds no double booking.**

`SeatContentionIT` starts the real service on a random port, parks 200 threads behind a `CountDownLatch` start barrier, releases them at once, and then checks the database:

| Check after every run | Expected |
|---|---|
| HTTP results | exactly `{201: 1, 409: 199}` — no `5xx` |
| Reservations for the event | 1, status `HELD` |
| The seat | `HELD`, owned by that reservation |
| Active `reservation_seats` rows | 1 |
| `ReservationHeld` outbox events | 1 |
| Idempotency rows | 1 — the 199 losers were stopped by the Redis gate (or rolled back) and left nothing behind |

The test repeats 5 times per run with a fresh event and seat each time.

**How one winner is chosen** — Redis filters, the database decides:

1. **Redis gate** (`reserve_seats.lua`, one atomic script): if any requested seat key `seat:{event:section}:seatId` exists → `409` at once, no DB write. Otherwise all seat keys are set to the new reservation id (all or none) and the request goes on.
2. **MySQL decides** with a conditional update. Redis is never trusted for correctness:

```sql
UPDATE event_seats
   SET status = 'HELD', reservation_id = ?, version = version + 1
 WHERE event_id = ? AND seat_id IN (?, ...) AND status = 'AVAILABLE';
-- affected rows must equal the number of seats, otherwise the whole transaction rolls back → 409
```

If Redis was stale (keys lost in a failover) and lets a loser through, this `UPDATE` matches fewer rows → `409`; the loser's Redis keys are removed with compare-and-delete (`release_seats.lua` deletes a key only if it still holds that reservation id) and `rushbook_db_guard_rejections_total` counts the drift. Redis unreachable → `503 INVENTORY_UNAVAILABLE` with `Retry-After`, nothing allocated (fail closed, DD-11).

InnoDB locks the row for the first writer; every other transaction waits, then re-checks `status = 'AVAILABLE'` against the committed row and matches 0 rows. Unique keys on generated columns and `CHECK` constraints back this up (one active hold per user per event, one active hold per seat, a seat is `AVAILABLE` exactly when it has no owner).

```mermaid
sequenceDiagram
    participant C as Client
    participant R as reservation-service
    participant RD as Redis
    participant DB as MySQL (rb_reservation)
    C->>R: POST /api/v1/reservations/seats (X-User-Id, Idempotency-Key)
    R->>DB: SELECT idempotency_keys (replay?)
    R->>DB: SELECT event_seats (validate selection, prices)
    R->>RD: EVAL reserve_seats.lua
    alt any seat key exists
        RD-->>R: CONFLICT [seats]
        R-->>C: 409 SEAT_UNAVAILABLE (no DB write)
    end
    RD-->>R: OK (seat keys = reservationId, TTL expires_at + 2 min)
    R->>DB: BEGIN · INSERT idempotency_keys
    R->>DB: UPDATE event_seats ... WHERE status='AVAILABLE'
    alt affected rows = seats requested
        R->>DB: INSERT reservations, reservation_seats, outbox_events · COMMIT
        R-->>C: 201 {reservationId, expiresAt, amountMinor, currency}
    else fewer rows (Redis was stale)
        R->>DB: ROLLBACK
        R->>RD: EVAL release_seats.lua (compare-and-delete own keys)
        R-->>C: 409 SEAT_UNAVAILABLE {seats: [...]}
    end
```

Also covered by integration tests (Testcontainers, real MySQL 8.4 and Redis 7.4 — no H2, no fakes):

| Behaviour | Test |
|---|---|
| Reserve 1–6 seats of one section; all-or-nothing; `409` lists only seats held by others | `ReserveSeatsIT` |
| Same `Idempotency-Key` → `200` replay with the original body (any seat order); different body → `422` | `ReserveSeatsIT` |
| User release only in `HELD`; repeat release returns `200` (idempotent by state); other users get `404` | `ReleaseReservationIT` |
| Expiry after hold + 30 s grace frees seats and emits `ReservationReleased(EXPIRED)`; two pollers racing release each hold exactly once | `ExpiryServiceIT` |
| Conditional updates in isolation (hold, release, expire, candidate query) | `SeatDaoIT`, `ReservationDaoIT`, `ExpiryDaoIT` |
| The schema itself rejects invalid states | `SchemaInvariantsIT` |
| Lua gate: all-or-none take, conflict lists taken seats, replay before conflict, `PXAT` expiry, compare-and-delete release, one cluster slot per section | `SeatGateIT` |
| Redis says taken → `409` with no DB write; Redis lost the keys → MySQL still rejects (`409`, no double booking); release frees Redis keys after commit | `RedisGateIT` |
| Redis unreachable → `503 INVENTORY_UNAVAILABLE` + `Retry-After`, nothing written (DD-11) | `RedisDownIT` |
| DB connection pool exhausted → `503 INVENTORY_UNAVAILABLE` + `Retry-After` (not `500`); works again once a connection frees | `DbPoolExhaustedIT` |
| Same user, two seats, two concurrent requests → one `201`, one `409 ACTIVE_HOLD_EXISTS`, one active hold, loser's Redis key freed | `OneActiveHoldIT` |

## Run it locally

Prerequisites: **JDK 21**, **Docker Desktop** (running).

**1. Configure and start MySQL + Redis**

```bash
cp infrastructure/docker/.env.example infrastructure/docker/.env      # then change the passwords
docker compose -f infrastructure/docker/compose.yml up -d
```

**2. Build and run all tests** (tests start their own MySQL and Redis containers; Compose is not needed for them, Docker is)

```bash
./mvnw -pl services/reservation-service -am verify          # Git Bash / macOS / Linux
.\mvnw.cmd -pl services/reservation-service -am verify      # PowerShell
```

**3. Start the service** with the `dev` profile (adds a seeded event: 1 section, 50 seats)

```bash
# Git Bash / macOS / Linux
set -a; . infrastructure/docker/.env; set +a
./mvnw -pl services/reservation-service spring-boot:run -Dspring-boot.run.profiles=dev
```

```powershell
# PowerShell
Get-Content infrastructure/docker/.env | Where-Object { $_ -match '^[A-Z_]+=' } |
  ForEach-Object { $k, $v = $_ -split '=', 2; Set-Item "env:$k" $v }
.\mvnw.cmd -pl services/reservation-service spring-boot:run "-Dspring-boot.run.profiles=dev"
```

**4. Try it** (Git Bash / macOS / Linux; the ids below are the dev seed)

```bash
EVENT=01940000-0000-7000-8000-0000000000e1
USER=0194aaaa-0000-7000-8000-000000000001

# seat map
curl -s "localhost:8084/api/v1/events/$EVENT/seats?section=A"

# hold seats A1 + A2 (5-minute hold)
curl -s -X POST localhost:8084/api/v1/reservations/seats \
  -H "X-User-Id: $USER" -H "Idempotency-Key: demo-1" -H "Content-Type: application/json" \
  -d "{\"eventId\":\"$EVENT\",\"seatIds\":[\"01940000-0000-7000-9000-000000000001\",\"01940000-0000-7000-9000-000000000002\"]}"

# the same request again → 200 with the same body (idempotent replay)
# (keys are stored: use a new Idempotency-Key, e.g. demo-2, for a new attempt)
# another user asking for A1 → 409 SEAT_UNAVAILABLE

# release (use the reservationId from the response)
curl -s -X POST localhost:8084/api/v1/reservations/<reservationId>/release -H "X-User-Id: $USER"
```

Errors are RFC 9457 Problem Details with a stable `code` (`SEAT_UNAVAILABLE`, `IDEMPOTENCY_CONFLICT`, `ACTIVE_HOLD_EXISTS`, …).

## Slice limitations (deliberate, temporary)

| Limitation | Replaced by |
|---|---|
| **No authentication**: the caller's id comes from an `X-User-Id` header | JWT from auth-service, checked at the gateway and in the service (S2) |
| **Seed data instead of event-service**: a dev-only Flyway location seeds `event_seats` (reservation-service owns that table, DD-02) | `EventPublished` + inventory snapshot from event-service (S3) |
| **Outbox rows are written but not published** | Polling publisher → Kafka (S3) |
| **Seat map still read from MySQL**: the Redis `seatmap` hash is written by the Lua scripts but not read yet; no `seatcount` / availability endpoint (needs a loader from `event_seats`, otherwise counts start at 0) | Loader + `seatcount` + `GET /events/{id}/availability` + Redis-backed seat map with 1 s cache (next slice, DD-06) |
| **No Redis warm-up or repair job**: after a Redis restart the gate is empty and MySQL rejects stale winners until holds end | Warm-up before HOT on-sales and repair pass from `event_seats` (Phase 5) |
| **Seats only**: no flash-sale quantities, checkout or payment (`PAYMENT_PENDING` exists only in tests) | S3–S5 |
| **Idempotency keys are never purged** | 24-hour retention job |
| **Concurrency test raises Tomcat `accept-count` to 500**: 200 brand-new connections at once overflow the default backlog of 100 on a single machine | Production traffic arrives through the gateway's pooled connections |
| **No metrics or load-test numbers yet** | Prometheus/Grafana and recorded JMeter runs (later phases); no performance claim is made before then |

## Documentation

- [Design decisions](docs/design-decisions.md) — scale model, architecture, data model, Kafka contracts, failure modes, guarantees, and every decision with its rejected alternatives.

## Tech stack

Java 21 · Spring Boot 3.5 · Spring Cloud Gateway · MySQL 8.4 · Redis 7.4 · Apache Kafka (KRaft) · Prometheus/Grafana · Testcontainers · JMeter · Docker Compose · Kubernetes

Implemented so far: Java 21, Spring Boot 3.5 (Spring MVC, `JdbcClient`), MySQL 8.4 with Flyway, Testcontainers, Docker Compose.
