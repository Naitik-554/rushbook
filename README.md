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

### auth-service (S2.3, S2.3b)

Register, log in, get a signed access token, prove who you are. RS256 JWT (15 min) signed with a private key only auth-service holds; any service verifies it with the public key from `GET /.well-known/jwks.json`, without calling auth-service.

| Behaviour | Test |
|---|---|
| Register → `201`, email normalized to lower case, password stored as BCrypt; duplicate → `409 EMAIL_ALREADY_REGISTERED`; bad input or password over 72 UTF-8 bytes → `400` | `AuthApiIT`, `AuthServiceTest` |
| Login → `200` with an RS256 token (`sub` = user id, `roles`, `iss`, `aud`, `exp`, `jti`, header `kid`), `Cache-Control: no-store` | `AuthApiIT`, `TokenIssuerTest` |
| Unknown email and wrong password give the same `401 INVALID_CREDENTIALS`; BCrypt runs once on both paths (dummy hash), so timing does not reveal which emails exist | `AuthServiceTest` |
| `GET /users/me`: no token, tampered, expired, signed by another key, wrong `iss` or `aud` → `401` (Problem Details + `WWW-Authenticate`); user deleted → `404` | `AuthApiIT` |
| JWKS has the public key only (no `d`, `p`, `q`) and its `kid` matches the token header | `AuthApiIT` |
| 10 concurrent registrations of one email → one `201`, nine `409`, one row (unique key decides) | `RegisterRaceIT` |
| Schema rejects upper-case emails and unknown roles | `SchemaInvariantsIT` |
| Signing key: PKCS#8 PEM only, ≥ 2048 bits, no PEM in error messages; no key and no `allow-ephemeral-key` → startup fails | `JwtKeyConfigTest` |
| Login also returns an opaque refresh token (7 days); only its SHA-256 is stored | `RefreshApiIT`, `OpaqueTokensTest` |
| Refresh → new pair, old token used up; chain of rotations stays one family with one live token; new access token carries the current role | `RefreshApiIT` |
| Reused (already rotated) token → `401 INVALID_REFRESH_TOKEN`, whole family revoked (theft scenario), other logins unaffected, reuse counted | `RefreshApiIT` |
| Expired → `401`, family kept; unknown → `401`; blank → `400`; user deleted → `401` | `RefreshApiIT` |
| Logout revokes the family through any of its tokens; repeated or unknown token still `204` | `RefreshApiIT` |
| 10 parallel refreshes of one token → one `200`, nine `401`, family revoked, no deadlock | `RefreshRaceIT` |
| Schema: one live token per family, status `CHECK`, tokens deleted with their user | `SchemaInvariantsIT` |

## Run it locally

Prerequisites: **JDK 21**, **Docker Desktop** (running).

**1. Configure and start MySQL + Redis**

```bash
cp infrastructure/docker/.env.example infrastructure/docker/.env      # then change the passwords
docker compose -f infrastructure/docker/compose.yml up -d
```

**2. Build and run all tests** (tests start their own MySQL and Redis containers; Compose is not needed for them, Docker is)

```bash
./mvnw verify                                               # everything; Git Bash / macOS / Linux
.\mvnw.cmd verify                                           # PowerShell
./mvnw -pl services/reservation-service -am verify          # one service and the libs it uses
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

**5. auth-service** (port 8081)

MySQL creates the `rb_auth` schema and user on first start (`mysql/init/02-auth.sh`). If your MySQL volume existed before auth-service, add `RB_AUTH_DB_USER` / `RB_AUTH_DB_PASSWORD` to `.env` and run the script once by hand:

```bash
docker compose -f infrastructure/docker/compose.yml up -d        # recreates mysql with the new variables (data kept)
docker compose -f infrastructure/docker/compose.yml exec mysql bash /docker-entrypoint-initdb.d/02-auth.sh
```

Signing key: the `dev` profile generates a throwaway key at startup (tokens die with the process). For a stable key, generate a PKCS#8 PEM and pass it as `RB_AUTH_JWT_PRIVATE_KEY` (never commit it):

```bash
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out auth-private.pem
export RB_AUTH_JWT_PRIVATE_KEY="$(cat auth-private.pem)"
```

```bash
./mvnw -pl services/auth-service spring-boot:run -Dspring-boot.run.profiles=dev   # env loaded as in step 3

curl -s -X POST localhost:8081/api/v1/auth/register -H "Content-Type: application/json" \
  -d '{"email":"demo@example.com","password":"correct-horse-battery"}'
LOGIN=$(curl -s -X POST localhost:8081/api/v1/auth/login -H "Content-Type: application/json" \
  -d '{"email":"demo@example.com","password":"correct-horse-battery"}')
TOKEN=$(echo "$LOGIN" | sed 's/.*"accessToken":"\([^"]*\)".*/\1/')
REFRESH=$(echo "$LOGIN" | sed 's/.*"refreshToken":"\([^"]*\)".*/\1/')
curl -s localhost:8081/api/v1/users/me -H "Authorization: Bearer $TOKEN"
curl -s localhost:8081/.well-known/jwks.json

# new pair; the old refresh token is now used up (presenting it again revokes the whole session)
curl -s -X POST localhost:8081/api/v1/auth/refresh -H "Content-Type: application/json" -d "{\"refreshToken\":\"$REFRESH\"}"
# logout (use the newest refresh token) → 204
curl -s -o /dev/null -w "%{http_code}\n" -X POST localhost:8081/api/v1/auth/logout \
  -H "Content-Type: application/json" -d "{\"refreshToken\":\"<newest refreshToken>\"}"
```

## Slice limitations (deliberate, temporary)

| Limitation | Replaced by |
|---|---|
| **No authentication**: the caller's id comes from an `X-User-Id` header | auth-service issues JWTs now (S2.3); the gateway and reservation-service start checking them in S2.4 |
| **Seed data instead of event-service**: a dev-only Flyway location seeds `event_seats` (reservation-service owns that table, DD-02) | `EventPublished` + inventory snapshot from event-service (S3) |
| **Outbox rows are written but not published** | Polling publisher → Kafka (S3) |
| **Seat map still read from MySQL**: the Redis `seatmap` hash is written by the Lua scripts but not read yet; no `seatcount` / availability endpoint (needs a loader from `event_seats`, otherwise counts start at 0) | Loader + `seatcount` + `GET /events/{id}/availability` + Redis-backed seat map with 1 s cache (next slice, DD-06) |
| **No Redis warm-up or repair job**: after a Redis restart the gate is empty and MySQL rejects stale winners until holds end | Warm-up before HOT on-sales and repair pass from `event_seats` (Phase 5) |
| **Seats only**: no flash-sale quantities, checkout or payment (`PAYMENT_PENDING` exists only in tests) | S3–S5 |
| **No rate limit on login / refresh yet** | 5/min per IP+email at the gateway (S2.4) |
| **Strict refresh reuse rule**: two parallel refreshes with one token (e.g. two browser tabs) count as reuse and end the session; access tokens stay valid until they expire after logout | Client serializes refreshes; optional short grace window later |
| **Used and revoked refresh tokens are never purged** | Cleanup job for rows past `expires_at` |
| **Idempotency keys are never purged** | 24-hour retention job |
| **Concurrency test raises Tomcat `accept-count` to 500**: 200 brand-new connections at once overflow the default backlog of 100 on a single machine | Production traffic arrives through the gateway's pooled connections |
| **No metrics or load-test numbers yet** | Prometheus/Grafana and recorded JMeter runs (later phases); no performance claim is made before then |

## Documentation

- [Design decisions](docs/design-decisions.md) — scale model, architecture, data model, Kafka contracts, failure modes, guarantees, and every decision with its rejected alternatives.

## Tech stack

Java 21 · Spring Boot 3.5 · Spring Cloud Gateway · MySQL 8.4 · Redis 7.4 · Apache Kafka (KRaft) · Prometheus/Grafana · Testcontainers · JMeter · Docker Compose · Kubernetes

Implemented so far: Java 21, Spring Boot 3.5 (Spring MVC, `JdbcClient`), MySQL 8.4 with Flyway, Testcontainers, Docker Compose.
