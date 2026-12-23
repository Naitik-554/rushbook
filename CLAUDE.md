# RushBook

High-concurrency ticketing + flash-sale platform (District-style, 10M-user target). Java/Spring Boot microservices around one reservation engine.
**Source of truth for design:** `docs/design-decisions.md` (decision IDs `DD-xx`). Read the relevant section before changing behaviour; update the doc when a decision changes.

## Status

Done (design doc §22.1): S1 `reservation-service` (seat reserve, release, expiry, seat map), Redis seat gate (Lua, compare-and-delete), shared `libs/` (data, contracts, web-common, idempotency, outbox), S2.2 review fixes (pool exhausted → 503, one-active-hold race), S2.3 `auth-service` (register, login, RS256 access token, JWKS, refresh rotation with family revocation, logout) — 195 tests. Other modules are added phase by phase. Commands marked *(Phase 1+)* need modules that do not exist yet.

## Toolchain

- JDK **21** (enforced by maven-enforcer; build fails on other versions)
- Maven via wrapper: `./mvnw` (Git Bash) / `mvnw.cmd` (PowerShell)
- Docker Desktop for Compose and Testcontainers

## Commands

```bash
./mvnw -q validate                                   # toolchain + POM checks
./mvnw verify                                        # build + unit + integration tests
./mvnw -pl services/<svc> -am verify                 # one service and its libs
./mvnw -pl services/<svc> spring-boot:run -Dspring-boot.run.profiles=dev   # run one service (env vars from infrastructure/docker/.env)
docker compose -f infrastructure/docker/compose.yml up -d   # MySQL + Redis now; Kafka, Prometheus, Grafana (Phase 1+)
```

## Module map

| Path | Purpose | Port |
|---|---|---|
| `libs/rushbook-data` | UUIDv7 `IdGenerator`, `JdbcTypes` (`BINARY(16)`, UTC `DATETIME(6)`) | — |
| `libs/rushbook-contracts` | Kafka event records + JSON Schemas + contract tests | — |
| `libs/rushbook-web-common` | Problem Details, tracing/correlation, security config | — |
| `libs/rushbook-outbox` | Outbox table + polling publisher | — |
| `libs/rushbook-idempotency` | Idempotency-Key filter + storage | — |
| `services/api-gateway` | Spring Cloud Gateway (reactive): JWT pre-check, rate limit, routing | 8080 |
| `services/auth-service` | Users, RS256 JWT, JWKS, refresh rotation | 8081 |
| `services/event-service` | Venues, layouts, events, section pricing | 8082 |
| `services/product-service` | Products, flash-sale campaigns | 8083 |
| `services/reservation-service` | **Allocation engine**: seat + quantity strategies, expiry, seat maps | 8084 |
| `services/order-service` | Order lifecycle, status history | 8085 |
| `services/payment-service` | Payments + simulator, webhooks, refunds | 8086 |
| `services/notification-service` | Async notification simulation | 8087 |
| `services/queue-service` | Waiting room, admission tokens | 8088 |
| `infrastructure/` | docker, kubernetes, prometheus, grafana | |
| `load-tests/` | JMeter plans, invariant SQL (`verify/`) | |
| `docs/` | design doc, architecture, adr, api, performance results | |

Service package layout: `controller` · `dto` · `model` · `service` · `dao` · `exception` · `scheduler` · `config` · `util` (+ `redis`, `kafka` when used). Dependencies point one way: controller → service → dao; `model` depends on no other layer (it may throw `exception` types). Business rules live in `model` (state transitions) and `service` (use cases, `@Transactional` boundary), never in controllers or daos.

## Non-negotiable invariants

1. **Redis gates, MySQL decides.** Redis rejects losers fast; a MySQL conditional `UPDATE` / constraint accepts winners. Never make correctness depend on Redis.
2. No oversell: `sale_stock` `CHECK (reserved + sold <= total)`. No double booking: one `event_seats` row per seat + unique generated keys.
3. Every state change is a conditional update (`... WHERE status = <expected>`); events invalid for the current state are ignored and counted, not errors.
4. Confirm vs expire is decided only on the reservation row (DD-10).
5. Order tracks money, reservation tracks inventory; services never write each other's schemas.

## Conventions

- **Data:** one MySQL schema per service (`rb_<service>`), no cross-schema joins/FKs. IDs UUIDv7 as `BINARY(16)`. Money `BIGINT` minor units + `CHAR(3)` currency. Time UTC `DATETIME(6)`. Isolation `READ COMMITTED`.
- **Migrations:** Flyway, small and forward-only (MySQL DDL is not transactional). Never edit an applied migration.
- **Events:** publish only through the outbox, never `KafkaTemplate` directly from business code. Envelope per design doc §12.3. Topic per aggregate; keys reservationId/orderId. Backward-compatible changes only; breaking change = new `version`.
- **Consumers:** manual offset commit after DB commit; insert `processed_events` in the same transaction as the effect; blocking retry → `<topic>.dlt` on ordered topics.
- **HTTP:** `/api/v1` prefix. `Idempotency-Key` required on POST reservations/orders/payments/refunds. Errors are RFC 9457 Problem Details with stable `code` (design doc §14.1).
- **Redis:** every temporary key has an explicit TTL; one owning service per key family; multi-key ops only within one hash-tag slot; Lua scripts in `src/main/resources/redis/`.
- **Security:** never log passwords, tokens, secrets or payment payloads. Credentials from env vars only. Prices always from server-side snapshots.
- **Logging:** structured JSON; include `reservationId` / `orderId` / `eventId` / `saleId` where relevant.
- **Shared libs:** infrastructure only — no domain logic in `libs/`.

## Testing

- Unit tests for domain/state machines; integration tests with Testcontainers (MySQL, Redis, Kafka) — no H2 or embedded fakes.
- Concurrency tests: thread pool + `CountDownLatch` start barrier; assert invariants with SQL afterwards.
- Failure injection with Toxiproxy (Phase 5). Performance numbers only from recorded JMeter runs in `docs/performance/`.
- Test names: `methodOrBehaviour_condition_expectedResult`.

## Git

Conventional Commits (`feat(reservation): ...`). Commit only when asked. No AI attribution: never add `Co-Authored-By` Claude trailers or "Generated with Claude Code" lines to commits or PRs.