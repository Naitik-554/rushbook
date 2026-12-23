# RushBook — Design Decisions v1

| | |
|---|---|
| **Status** | Accepted; implementation in progress — S1 slice (seat reservation engine) done, see §22 |
| **Date** | 2026-09-27 |
| **Scope** | Whole platform: ticketing, flash sales, checkout, payments, traffic protection, operations |
| **Target scale** | 10M registered users, District-style usage (movies, events, dining, deals) |
| **Stack** | Java 21 · Spring Boot 3.5.x · Spring Cloud 2025.0.x · Maven · MySQL 8.4 LTS · Redis 7.4 · Apache Kafka 4.x (KRaft) |

**How to read this document.** Sections 1–2 explain the context and the numbers that drive every choice. Sections 3–14 describe *what* the system does. Section 15 is the decision log — *why* each choice was made and *why the alternatives were rejected*. Section 16 onward covers guarantees, testing, roadmap and limitations. Decision IDs (`DD-xx`) are referenced throughout.

---

## Table of contents

1. [Context and goals](#1-context-and-goals)
2. [Scale model and design drivers](#2-scale-model-and-design-drivers)
3. [Core principle: Redis gates, MySQL decides](#3-core-principle-redis-gates-mysql-decides)
4. [Architecture and service ownership](#4-architecture-and-service-ownership)
5. [Reservation engine](#5-reservation-engine)
6. [Waiting room](#6-waiting-room)
7. [Checkout and payment saga](#7-checkout-and-payment-saga)
8. [State machines](#8-state-machines)
9. [Expiry and the payment race](#9-expiry-and-the-payment-race)
10. [Data model (MySQL)](#10-data-model-mysql)
11. [Redis data model](#11-redis-data-model)
12. [Kafka: topics, contracts, reliability](#12-kafka-topics-contracts-reliability)
13. [Idempotency](#13-idempotency)
14. [API, security and traffic protection](#14-api-security-and-traffic-protection)
15. [Decision log](#15-decision-log)
16. [Failure modes](#16-failure-modes)
17. [Consistency guarantees](#17-consistency-guarantees)
18. [Observability](#18-observability)
19. [Deployment and scaling](#19-deployment-and-scaling)
20. [Load testing and correctness verification](#20-load-testing-and-correctness-verification)
21. [Repository structure](#21-repository-structure)
22. [Roadmap](#22-roadmap)
23. [Known limitations and future work](#23-known-limitations-and-future-work)
24. [Glossary](#24-glossary)

---

## 1. Context and goals

RushBook is a backend platform for scarce inventory, modelled on a District-style "going out" app:

| District-style product | RushBook inventory type | Contention profile |
|---|---|---|
| Movie shows | `SEAT` | Thousands of shows, low contention per seat, high aggregate volume |
| Concert / sports drops | `SEAT` | One event, very high contention, extreme burst at on-sale time |
| Flash deals / merch drops | `QUANTITY` | One counter, very high contention, sells out in seconds |
| Dining table slots | `QUANTITY` (per time slot) | Moderate contention; fits the quantity strategy with no new code |

The system must remain **correct** (no overselling, no double booking, no charge without a ticket) under extreme concurrent demand, **recover** from partial failures, and **prove** its behaviour with metrics and reproducible load tests.

**Non-goals:** real payments, real merchant integrations, a production frontend, building edge/bot-protection infrastructure (documented, not built), and any capacity claim not backed by a measured test.

---

## 2. Scale model and design drivers

These are **planning assumptions**, not measurements. Phase 7 load tests validate or correct them.

| Scenario | Assumption | Derived load |
|---|---|---|
| Normal day | 10M registered, ~1M DAU, ~20 requests/session | ~230 req/s average, ~2k req/s evening peak |
| Hot concert drop | 2M users arrive within 10 min for a 60k-seat show | 50k–150k req/s in the first minute *without* a queue |
| Flash sale | 500k users in 10 s for 10k units | ~50k reservation attempts/s |
| DB writes during drop | Only winners write; 60k seats ≈ 25k reservations (≈2.5 seats each) | ~40 writes/s average, 1–2k/s at burst |
| Booking data growth | ~300k bookings/day | ~100M reservation rows/year |

### The drivers that follow from these numbers

1. **This is a spike-shape problem, not a data-volume problem.** Total data fits one MySQL primary with replicas. What breaks is a *single hot spot* — one event, one counter, one Redis shard — hit by a million users in the same second.
2. **Database write load is bounded by inventory, not by demand.** 60k seats can produce at most ~60k successful holds regardless of whether 100k or 10M users show up. The design therefore rejects losers *before* they reach MySQL.
3. **Losers must be rejected as early and as cheaply as possible.** Order of cheapness: client-side (queue position) → CDN (cached status) → in-process memory (sold-out flag, cached seat map) → Redis → MySQL.
4. **Arrival must be shaped, not just limited.** A million simultaneous arrivals must be converted into a controlled admission rate (the waiting room), otherwise retries amplify the spike.
5. **Correctness must never depend on the fast layer.** Redis can fail over and lose writes; MySQL constraints must hold the invariants on their own.

---

## 3. Core principle: Redis gates, MySQL decides

Every allocation passes through two layers:

| Layer | Job | Property |
|---|---|---|
| **Redis (gate)** | Absorb contention. Reject the N−1 losers in < 1 ms without touching the database. | Fast, atomic (Lua), **not trusted for correctness** |
| **MySQL (decider)** | Record the winner durably. Conditional updates, unique keys and `CHECK` constraints make an invalid state impossible to commit. | Durable, authoritative, sees only winners |

Consequences:

- If Redis is **correct**, MySQL sees roughly one write per unit of inventory.
- If Redis is **stale or lost** (failover, restart, bug), extra requests reach MySQL, and MySQL rejects them with a clean `409`. The failure mode is *wasted work or temporary undersell*, never oversell or double booking.
- A metric (`rushbook_db_guard_rejections_total`) counts how often MySQL has to reject a Redis winner. In steady state it should be ~0; a spike means Redis has drifted and triggers reconciliation.

See DD-03, DD-04, DD-11.

---

## 4. Architecture and service ownership

The architecture is shown as two views: synchronous request paths, and the asynchronous event flow over Kafka. All services also export metrics and traces to Prometheus / Grafana / Tempo (§18), which is left out of the diagrams for readability.

**View 1 — synchronous request paths**

```mermaid
flowchart TB
    client["Clients<br/>(app / web / JMeter)"]
    edge["CDN + WAF<br/>(documented, not built)"]
    gw["api-gateway :8080<br/>JWT check · rate limit · routing"]

    subgraph identity["Identity"]
        auth["auth-service :8081<br/>users · JWT · JWKS"]
    end

    subgraph catalog["Catalog"]
        evt["event-service :8082<br/>venues · layouts · events"]
        prod["product-service :8083<br/>products · flash sales"]
    end

    subgraph hot["Hot path"]
        queue["queue-service :8088<br/>waiting room"]
        res["reservation-service :8084<br/>allocation engine"]
    end

    subgraph checkout["Checkout"]
        ord["order-service :8085<br/>order lifecycle"]
        pay["payment-service :8086<br/>payments + simulator"]
    end

    subgraph stores["Data stores"]
        mysql[("MySQL · one schema per service<br/>used by every service except queue")]
        redis[("Redis · gate, seat maps, queue, rate limits<br/>used by gateway, queue, reservation")]
    end

    client --> edge --> gw
    gw --> identity
    gw --> catalog
    gw --> checkout
    gw --> hot
    ord -->|"checkout (sync)"| res
    pay -->|"order lookup (sync)"| ord
    identity --> stores
    catalog --> stores
    checkout --> stores
    hot --> stores
```

**View 2 — asynchronous event flow (Kafka, published via the outbox)**

```mermaid
flowchart LR
    subgraph producers["Producers"]
        pe["event-service"]
        pp["product-service"]
        pr["reservation-service"]
        po["order-service"]
        pm["payment-service"]
    end

    subgraph topics["Kafka topics"]
        t1[["event-catalog.events"]]
        t2[["flash-sale.events"]]
        t3[["reservation.events"]]
        t4[["order.events"]]
        t5[["payment.events"]]
    end

    subgraph consumers["Consumers"]
        cr["reservation-service"]
        co["order-service"]
        cm["payment-service"]
        cn["notification-service"]
    end

    pe --> t1
    pp --> t2
    pr --> t3
    po --> t4
    pm --> t5
    t1 --> cr
    t2 --> cr
    t3 --> co
    t4 --> cr
    t4 --> cm
    t4 --> cn
    t5 --> co
```

### Service ownership

| Service | Owns (writes) | Reads from others via | Why it is separate |
|---|---|---|---|
| **api-gateway** | Nothing (stateless) | — | Single entry, JWT pre-check, rate limiting, routing |
| **auth-service** | `users`, `refresh_tokens` | — | Security boundary; issues RS256 JWTs and publishes JWKS |
| **event-service** | `venues`, `seats` (layout), `events`, `event_section_prices` | — | Catalog; low write rate; admin-facing |
| **product-service** | `products`, `flash_sales` (campaign metadata) | — | Catalog for deals; admin-facing |
| **queue-service** | Redis queue keys only | — | Highest-traffic component during a drop; must stay up even if reservation-service is saturated |
| **reservation-service** | `event_seats`, `sale_stock`, `reservations`, `reservation_seats`, `tickets` | Catalog events (Kafka) + snapshot REST | **Owns all allocation state.** The invariant (one owner per seat, no oversell) lives next to the data that enforces it |
| **order-service** | `orders`, `order_items`, `order_status_history` | reservation-service (sync checkout) | Owns the money-side lifecycle; the saga's visible state |
| **payment-service** | `payments`, `payment_callbacks`, simulator state | order-service (sync amount lookup) | Isolates the (simulated) external provider and its failure modes |
| **notification-service** | `notifications` (delivery log) | Kafka only | Fully asynchronous; order-insensitive |

**Ownership rule:** the order tracks *money*, the reservation tracks *inventory*. Neither service writes the other's tables; they coordinate through events (DD-02, DD-09).

**Catalog → inventory handover.** When an event is published, event-service emits `EventPublished` (IDs, section prices, sale window, demand tier). A 60k-seat layout is too large for a Kafka message (1 MB default), so reservation-service fetches the seat layout via a paged internal endpoint (`GET /internal/events/{id}/inventory-snapshot`) — the *claim-check* pattern — and creates `event_seats` rows with a price snapshot. Flash sales follow the same path via `FlashSaleScheduled`.

---

## 5. Reservation engine

### 5.1 Common model

```
Reservation
  id (UUIDv7) · user_id · type = SEAT | QUANTITY
  scope_id  (event_id for SEAT, flash_sale_id for QUANTITY)
  quantity · amount_minor · currency
  status = HELD | PAYMENT_PENDING | CONFIRMED | RELEASED
  release_reason = EXPIRED | PAYMENT_FAILED | USER_RELEASED | ORDER_CANCELLED | REFUNDED
  order_id · expires_at · version · idempotency_key
```

Both strategies share the lifecycle, expiry, checkout, idempotency and events. They differ only in how the gate and the decider are implemented:

| Concern | `SeatReservationStrategy` | `QuantityReservationStrategy` |
|---|---|---|
| What is allocated | Specific seats (1–6, same section) | N units of a counter (per-user limit = 1 for now) |
| Redis gate | Multi-key Lua: `SET` all seat keys or none | Buyer claim + bucketed check-and-decrement |
| MySQL decider | `UPDATE event_seats ... WHERE status='AVAILABLE'` (affected rows must equal N) | `UPDATE sale_stock SET reserved=reserved+q WHERE total-reserved-sold >= q` + `CHECK` |
| Read model | Seat map hash per section in Redis | Bucket sum + sold-out flag |
| Release | Compare-and-delete seat keys, map back to AVAILABLE | `INCRBY` bucket, delete buyer claim, clear sold-out flag |

### 5.2 Seat reservation flow

Keys use Redis Cluster hash tags per **section** — `seat:{eventId:sectionId}:seatId` — so all seats of one section live in one slot (a multi-seat Lua script is legal) while one stadium event is spread across many slots (DD-03).

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant G as api-gateway
    participant R as reservation-service
    participant RD as Redis
    participant DB as MySQL (reservation schema)

    C->>G: POST /reservations/seats (JWT, Idempotency-Key, X-Admission-Token if HOT)
    G->>G: verify JWT, rate limit
    G->>R: forward
    R->>R: validate: 1-6 seats, one section, event on sale, admission token (HOT only)
    R->>RD: EVAL reserve_seats.lua (idem key, seat keys, seat map)
    alt idempotent replay
        RD-->>R: existing reservationId
        R-->>C: 200 original result
    else any seat taken
        RD-->>R: CONFLICT [A10]
        R-->>C: 409 SEAT_UNAVAILABLE {seats:[A10]}
    else all seats free
        RD-->>R: OK (keys set with TTL, map = HELD)
        R->>DB: BEGIN
        R->>DB: INSERT idempotency_keys
        R->>DB: UPDATE event_seats SET status='HELD' ... WHERE status='AVAILABLE'
        alt affected rows = N
            R->>DB: INSERT reservations + reservation_seats + outbox(ReservationHeld)
            R->>DB: COMMIT
            R-->>C: 201 {reservationId, expiresAt, amount}
        else DB guard rejects (Redis was stale)
            R->>DB: ROLLBACK
            R->>RD: EVAL release_seats.lua (compare-and-delete)
            R-->>C: 409 SEAT_UNAVAILABLE
        end
    end
```

`reserve_seats.lua` (contract):

1. If `idem:{e:sec}:<userId>:<key>` exists → return its reservation id (replay).
2. For every seat key: if it exists → return `CONFLICT` with the list of taken seats.
3. `SET` every seat key to `reservationId` with `PXAT expires_at + 2 min`.
4. `HSET seatmap:{e:sec}` each seat → `H`; `HINCRBY seatcount:{e:sec} available -N`.
5. `SET idem:...` → `reservationId`, 24 h TTL. Return `OK`.

`release_seats.lua` only deletes a seat key **if its value equals the releasing reservation id** (compare-and-delete), so a late compensation can never free a seat that someone else now holds.

### 5.3 Flash-sale reservation flow

A single `stock:{saleId}` key would pin an entire flash sale to one single-threaded Redis core. Stock is therefore split into **N buckets** (default 8) with separate hash tags, and each instance keeps a **local sold-out flag** (DD-04).

| Key | Hash tag | Purpose |
|---|---|---|
| `stock:{saleId:b}` | per bucket | Units remaining in bucket `b` |
| `buyer:{saleId:userId}` | per user | Per-user claim + idempotency (value: `PENDING:<idemKey>` or `<reservationId>`) |
| channel `stock-events` | — | Pub/sub: `SOLD_OUT` / `AVAILABLE` per sale |

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant R as reservation-service
    participant RD as Redis
    participant DB as MySQL

    C->>R: POST /reservations/products {saleId, qty:1}
    R->>R: local sold-out flag set? then 409 SOLD_OUT (no network call)
    R->>R: sale ACTIVE? (local cache), admission token (HOT)
    R->>RD: claim_buyer.lua on buyer:{sale:user}
    alt same idempotency key already claimed
        RD-->>R: existing reservationId
        R-->>C: 200 original result
    else different key, active or confirmed purchase
        RD-->>R: LIMIT_REACHED
        R-->>C: 409 PURCHASE_LIMIT_REACHED
    else claimed
        R->>RD: take_stock.lua on home bucket hash(user) mod N, then other buckets
        alt all buckets empty
            R->>RD: DEL buyer claim, PUBLISH SOLD_OUT
            R->>R: set local sold-out flag
            R-->>C: 409 SOLD_OUT
        else unit taken
            R->>DB: BEGIN, INSERT idempotency_keys
            R->>DB: UPDATE sale_stock SET reserved=reserved+1 WHERE total-reserved-sold >= 1
            R->>DB: INSERT reservation + outbox(ReservationHeld), COMMIT
            R->>RD: SET buyer claim = reservationId
            R-->>C: 201 {reservationId, expiresAt}
        end
    end
```

Failure branches: if the MySQL guard rejects, the claim is deleted and **stock reconciliation is triggered** — the bucket is *not* blindly incremented, because a DB rejection means Redis over-estimated stock. If MySQL is unreachable, Redis is compensated (`INCRBY` bucket, delete claim) and the client gets `503`.

**Stock reconciler.** Every 10 s during an active sale, compare `sum(buckets)` with `total − reserved − sold` from MySQL. Only a drift observed on **two consecutive checks** is corrected (in-flight reservations resolve within milliseconds, so a persistent gap is real drift, typically from a crash between the Redis decrement and the DB commit). Drift in the "Redis too low" direction causes temporary undersell only; the reconciler adds the units back.

**Hot row note.** All winners of one sale update one `sale_stock` row. At 10k units in ~10 s that is ~1k row updates/s, within MySQL's range for a single hot row. If Phase 7 measurements show this row is the bottleneck, `sale_stock` is split into N rows mirroring the Redis buckets, each with its own `CHECK`.

### 5.4 Seat map read model

Seat-map reads are the largest share of drop traffic. They never touch MySQL (DD-06).

- `seatmap:{e:sec}` — Redis hash, seat → `A` (available) / `H` (held) / `S` (sold); updated **inside the same Lua scripts** that take and release seats, so it can never disagree with the gate.
- `seatcount:{e:sec}` — per-section available counts for the event overview page.
- `GET /events/{id}/availability` (section counts) — cacheable at the CDN for 2 s.
- `GET /events/{id}/seats?section=X` — served by reservation-service from an in-process Caffeine cache (1 s) in front of `HGETALL`. Redis load is therefore *instances × sections per second*, independent of user count.
- Staleness of 1–2 s is accepted: the reservation call is authoritative and returns the exact conflicting seats.
- Rebuilt from `event_seats` on Redis loss.

---

## 6. Waiting room

Events and sales carry a `demand_tier`: `NORMAL` (movies, dining — no queue) or `HOT` (concert drops, big flash sales — queue mandatory). For `HOT` scopes, reservation endpoints require an **admission token** issued by queue-service (DD-05).

### 6.1 Design: sequence numbers, not a sorted set per poll

A sorted-set queue with `ZRANK` per status poll would turn 1M users polling every 5 s into ~200k Redis operations per second. Instead:

| Element | Implementation |
|---|---|
| Join | `POST /queue/{scope}/join` → ticket number from `INCR wrseq:{scope}`; one ticket per user (`SET NX wrticket:{scope}:<userId>`) |
| Queue ticket | Signed (ES256) token `{scope, userId, ticketNo}` returned to the client |
| Admission controller | One leader per scope (Redis lease lock). Every second: `admittedUpTo += K` (K = admission rate set by admin, capped at the last issued ticket) |
| Status | `GET /queue/{scope}/status` → `{state, admittedUpTo, ratePerSec}` — **identical for every user**, so it is CDN-cacheable for 2 s. The client computes its own position (`ticketNo − admittedUpTo`) and ETA |
| Claim | When `ticketNo ≤ admittedUpTo`: `POST /queue/{scope}/claim` with the queue ticket → verified → **admission token** (ES256, `sub=userId`, `scope`, `exp=10 min`, `jti`) |
| Enforcement | reservation-service verifies the admission token locally (public key, no Redis call): signature, expiry, `sub` equals the JWT subject, `scope` equals the requested event/sale |
| Pre-queue fairness | Users who join before on-sale time (T−30 min … T0) go into a pre-queue set; at T0 the leader **shuffles** them and assigns ticket numbers in random order. Arriving early gives a place in the lottery, not an advantage from refreshing fastest. After T0, arrival is FIFO |
| Sell-out | When inventory is exhausted, the status document flips to `SOLD_OUT` and everyone still waiting is told immediately |

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant CDN as CDN (2 s cache)
    participant Q as queue-service
    participant RD as Redis
    participant R as reservation-service

    C->>Q: POST /queue/event:42/join
    Q->>RD: SET NX wrticket, INCR wrseq
    Q-->>C: queueTicket {ticketNo: 180431}
    loop every pollAfter seconds (longer when far back)
        C->>CDN: GET /queue/event:42/status
        CDN-->>C: {admittedUpTo: 150000, rate: 3000/s}
    end
    Note over C: position = 30431, ETA about 10 s
    C->>Q: POST /queue/event:42/claim (queueTicket)
    Q-->>C: admissionToken (10 min)
    C->>R: POST /reservations/seats + X-Admission-Token
    R->>R: verify token locally
```

**Known effect:** users who leave the queue still consume admission slots, so effective admission is lower than K. The admin adjusts K manually during the event (automatic adjustment is future work). Multi-account bots are out of scope (edge bot protection, §23).

---

## 7. Checkout and payment saga

Reservation is synchronous and returns `HELD`. Everything after the order is created runs as an **order-centric choreography** over Kafka (DD-08, DD-14).

### 7.1 Happy path

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant O as order-service
    participant R as reservation-service
    participant P as payment-service
    participant S as payment simulator
    participant K as Kafka
    participant N as notification-service

    C->>O: POST /orders {reservationId} (Idempotency-Key)
    O->>R: POST /internal/reservations/{id}/checkout {orderId}
    R->>R: UPDATE reservations SET status='PAYMENT_PENDING', order_id, expires_at=now+7m WHERE status='HELD' AND user matches
    R-->>O: 200 {amount, items}
    O->>O: INSERT order PAYMENT_PENDING + outbox(OrderCreated)
    O-->>C: 201 {orderId, amount}
    C->>P: POST /payments {orderId} (Idempotency-Key)
    P->>O: GET /internal/orders/{id} (amount, status, owner)
    P->>S: create payment
    P-->>C: 201 {paymentId, providerRef}
    S->>P: webhook payment.succeeded (HMAC-signed, may repeat)
    P->>P: dedupe on provider_event_id, INITIATED to SUCCEEDED, outbox(PaymentSucceeded)
    P->>K: PaymentSucceeded
    K->>O: PaymentSucceeded
    O->>O: PAYMENT_PENDING to PAID, outbox(OrderPaid)
    K->>R: OrderPaid
    R->>R: UPDATE reservations SET status='CONFIRMED' WHERE status='PAYMENT_PENDING' AND order_id matches, seats SOLD / stock reserved to sold, issue tickets
    R->>K: ReservationConfirmed
    K->>O: ReservationConfirmed
    O->>O: PAID to CONFIRMED, outbox(OrderConfirmed)
    K->>N: OrderConfirmed
    N->>N: send confirmation
```

**Crash between checkout and order insert.** order-service generates the `orderId` (UUIDv7) *before* calling checkout. If it crashes after the reservation moved to `PAYMENT_PENDING` but before inserting the order, the client retries with the same `Idempotency-Key` and the same `orderId` is replayed; checkout is idempotent (already `PAYMENT_PENDING` with that `order_id` → `200`). If the client never retries, the reservation simply expires.

### 7.2 Failure branches

| Trigger | Flow |
|---|---|
| Payment declined | `PaymentFailed(DECLINED)` → order `CANCELLED(PAYMENT_FAILED)` → `OrderCancelled` → reservation `RELEASED(PAYMENT_FAILED)` → inventory back to Redis + MySQL |
| Payment timeout | payment-service poller finds `INITIATED` older than 60 s → queries simulator status → if unresolved: `FAILED(TIMEOUT)` → same as declined |
| Late capture (provider reports success after we timed out) | payment `FAILED(TIMEOUT)` → `REFUND_PENDING` → auto refund. Money never stays captured without an order |
| Reservation expires before payment | Expiry job → `ReservationReleased(EXPIRED)` → order `CANCELLED(EXPIRED)` |
| Payment succeeds after reservation expired | Order already `CANCELLED` receives `PaymentSucceeded` → `REFUND_PENDING` → `OrderRefundRequested` → payment refunds → `REFUNDED` |
| Paid, but confirm loses the race to expiry | reservation emits `ReservationConfirmRejected` → order `PAID → REFUND_PENDING` → refund |
| User refunds a confirmed order | order `CONFIRMED → REFUND_PENDING → REFUNDED`; reservation `CONFIRMED → RELEASED(REFUNDED)`; seat returns to sale if the event is still on sale; flash-sale units are restocked only while the sale is active |

### 7.3 Payment simulator

The simulator runs inside payment-service (`provider/sim` package) behind the same interface a real gateway adapter would implement, and is disabled in the `prod` profile.

| Endpoint | Behaviour |
|---|---|
| `POST /payments/{id}/simulate-success?delayMs=&duplicates=` | Sends the success webhook after a delay, optionally N times |
| `POST /payments/{id}/simulate-failure?reason=` | Sends a failure webhook |
| `POST /payments/{id}/simulate-timeout` | Never calls back; the timeout poller must resolve it |
| `POST /payments/{id}/simulate-late-success?afterMs=` | Calls back *after* the timeout has fired, to exercise the late-capture refund |
| `POST /payments/{id}/refund` | Refund (real endpoint; simulator confirms asynchronously) |

Webhooks are HMAC-SHA256 signed and carry a unique `provider_event_id`, which is the primary key of `payment_callbacks` — duplicates are dropped by the database.

---

## 8. State machines

Transitions are applied with conditional updates (`... WHERE status = <expected>`). An event that is not valid for the current state is **ignored, logged and counted** (`rushbook_ignored_transitions_total`), never an error — this is what makes redelivery and reordering harmless. Every order transition is recorded in `order_status_history`.

### 8.1 Reservation (owned by reservation-service)

```mermaid
stateDiagram-v2
    [*] --> HELD: reserve (Redis gate + DB guard)
    HELD --> PAYMENT_PENDING: checkout (order created)
    HELD --> RELEASED: expired / user released
    PAYMENT_PENDING --> CONFIRMED: OrderPaid and still PAYMENT_PENDING
    PAYMENT_PENDING --> RELEASED: expired / OrderCancelled
    CONFIRMED --> RELEASED: refunded
    RELEASED --> [*]
    CONFIRMED --> [*]
```

`event_seats.status` follows: `AVAILABLE → HELD` (reserve) → `SOLD` (confirm) or back to `AVAILABLE` (release). A seat does not have a `PAYMENT_PENDING` status; that is a reservation-level concept.

User release (`POST /reservations/{id}/release`) is allowed only in `HELD`. Once checkout has happened, the payment outcome or expiry decides.

### 8.2 Order (owned by order-service)

```mermaid
stateDiagram-v2
    [*] --> PAYMENT_PENDING: POST /orders (checkout succeeded)
    PAYMENT_PENDING --> PAID: PaymentSucceeded
    PAYMENT_PENDING --> CANCELLED: PaymentFailed / ReservationReleased(EXPIRED)
    PAID --> CONFIRMED: ReservationConfirmed
    PAID --> REFUND_PENDING: ReservationConfirmRejected / ReservationReleased
    CANCELLED --> REFUND_PENDING: PaymentSucceeded (late)
    CONFIRMED --> REFUND_PENDING: user refund
    REFUND_PENDING --> REFUNDED: PaymentRefunded
    CONFIRMED --> [*]
    CANCELLED --> [*]
    REFUNDED --> [*]
```

`cancel_reason`: `PAYMENT_FAILED | EXPIRED`. There is deliberately no `INVENTORY_RELEASED` order state (the spec's version): inventory release is tracked on the reservation, and the order must not wait on it to become `CANCELLED`.

### 8.3 Payment (owned by payment-service)

```mermaid
stateDiagram-v2
    [*] --> INITIATED: POST /payments
    INITIATED --> SUCCEEDED: success webhook
    INITIATED --> FAILED: failure webhook / timeout
    FAILED --> REFUND_PENDING: late success webhook (late capture)
    SUCCEEDED --> REFUND_PENDING: OrderRefundRequested
    REFUND_PENDING --> REFUNDED: refund confirmed
    SUCCEEDED --> [*]
    FAILED --> [*]
    REFUNDED --> [*]
```

---

## 9. Expiry and the payment race

### 9.1 One arbiter

The **reservation row** is the only place where "confirm" and "expire" are decided. Both paths are single conditional statements on the same row; InnoDB's row lock guarantees exactly one wins (DD-10):

```sql
-- confirm path (consumer of OrderPaid)
UPDATE reservations
   SET status = 'CONFIRMED', version = version + 1
 WHERE id = ? AND status = 'PAYMENT_PENDING' AND order_id = ?;

-- expiry path (poller); :cutoff = now - 30 s grace, computed by the service
UPDATE reservations
   SET status = 'RELEASED', release_reason = 'EXPIRED', version = version + 1
 WHERE id = ? AND status IN ('HELD', 'PAYMENT_PENDING')
   AND expires_at < :cutoff;
```

**Time source.** "Now" always comes from the service's injected UTC `java.time.Clock` and is bound as a parameter; SQL never calls `NOW()`. One clock writes `expires_at` and decides expiry, so the JVM's default time zone or a session time zone cannot shift a hold, and tests can move time without sleeping. The JDBC session is also forced to UTC as a backstop.

Affected rows = 1 → this path won and performs its side effects (inventory changes + outbox) **in the same transaction**. Affected rows = 0 → the other path already won; confirm emits `ReservationConfirmRejected`, expiry does nothing.

### 9.2 Timings

| Parameter | Value | Rationale |
|---|---|---|
| Hold (`HELD`) | 5 min | Time to review and start checkout |
| Payment window | `expires_at = now + 7 min` at checkout, applied once | Upper bound on a hold ≈ 12 min; prevents indefinite extension |
| Grace period | 30 s | Lets in-flight payment callbacks land before expiry |
| Payment timeout | 60 s (configurable) | Far inside the 7-min window, so a timed-out payment resolves before the hold expires |
| Redis seat key TTL | `expires_at + 2 min`, re-set at checkout | Keys are deleted explicitly on confirm/release; TTL is only a backstop and never shorter than the DB hold |
| Expiry poller | every 5 s, batches of 500 | Expiry lag ≤ ~5 s |
| Admission token | 10 min | Time to pick seats after leaving the queue |

### 9.3 Expiry job

```
every 5 s:
  cutoff = clock.now() - 30 s grace
  SELECT id FROM reservations                       -- candidates only: plain read, no locks
   WHERE status IN ('HELD','PAYMENT_PENDING') AND expires_at < :cutoff
   ORDER BY expires_at LIMIT 500;
  per id, one transaction:
    conditional UPDATE to RELEASED(EXPIRED)          -- §9.1; this is the arbiter
    if affected rows = 0: skip (another instance or the confirm path won)
    release inventory (event_seats -> AVAILABLE where reservation_id = ?, or sale_stock.reserved -= q)
    INSERT outbox(ReservationReleased)
  after COMMIT:
    Redis release script (compare-and-delete seats + map, or INCRBY bucket + DEL buyer claim + PUBLISH AVAILABLE)
```

**Why no `FOR UPDATE SKIP LOCKED` here.** Row locks belong to the transaction that took them. A batch `SELECT ... FOR UPDATE SKIP LOCKED` followed by one transaction per row would drop every lock when the selecting transaction ends, before the per-row work starts, so the locks would protect nothing. Locking all 500 rows in one transaction instead would hold them for the whole batch, make one bad row roll back the other 499, and block confirms on those rows. The conditional `UPDATE` already decides safely: when two poller instances pick the same id, the second waits briefly on the row lock, re-reads the committed row (InnoDB "current read"), finds it `RELEASED` and updates 0 rows. Duplicate candidates cost one cheap no-op update. (The outbox publisher, §12.4, does keep `SKIP LOCKED`: there the select, the send and the status update stay in one transaction.)

If the post-commit Redis step fails, the seat key lingers until its TTL (the seat looks held for up to 2 extra minutes — safe) and the Redis repair pass (§11) re-syncs it from MySQL.

---

## 10. Data model (MySQL)

**Conventions:** one schema per service, and each service's DB user is granted only its own schema. Data access is Spring `JdbcClient` with explicit SQL (no JPA): every guarded `UPDATE` and its affected-row check is visible in the code, and `BINARY(16)` ids need only a small conversion helper. No cross-schema foreign keys or joins. IDs are UUIDv7 stored as `BINARY(16)` (DD-20). Money is `BIGINT` in minor units plus a `CHAR(3)` currency (DD-21). All timestamps are UTC `DATETIME(6)`. Migrations use Flyway, one history per service. Each producing service has `outbox_events`; each consuming service has `processed_events`; each service with idempotent endpoints has `idempotency_keys`.

### 10.1 Schemas and tables

| Schema | Tables |
|---|---|
| `rb_auth` | `users`, `refresh_tokens` |
| `rb_event` | `venues`, `seats`, `events`, `event_section_prices`, `outbox_events` |
| `rb_product` | `products`, `flash_sales`, `outbox_events` |
| `rb_reservation` | `event_seats`, `sale_stock`, `reservations`, `reservation_seats`, `tickets`, `idempotency_keys`, `outbox_events`, `processed_events` |
| `rb_order` | `orders`, `order_items`, `order_status_history`, `idempotency_keys`, `outbox_events`, `processed_events` |
| `rb_payment` | `payments`, `payment_callbacks`, `idempotency_keys`, `outbox_events`, `processed_events` |
| `rb_notification` | `notifications`, `processed_events` |

### 10.2 Invariant-carrying DDL (reservation schema)

MySQL has no partial indexes, so "unique only while active" is expressed with a **stored generated column that is `NULL` when inactive**; a `UNIQUE` index allows any number of `NULL`s (DD-18).

```sql
CREATE TABLE event_seats (
  event_id      BINARY(16)  NOT NULL,
  seat_id       BINARY(16)  NOT NULL,
  section_id    VARCHAR(32) NOT NULL,
  row_label     VARCHAR(8)  NOT NULL,
  seat_label    VARCHAR(8)  NOT NULL,
  price_minor   BIGINT      NOT NULL,
  currency      CHAR(3)     NOT NULL,       -- price snapshot currency (DD-21)
  status        ENUM('AVAILABLE','HELD','SOLD') NOT NULL DEFAULT 'AVAILABLE',
  reservation_id BINARY(16) NULL,
  version       INT         NOT NULL DEFAULT 0,
  PRIMARY KEY (event_id, seat_id),          -- one row per seat: one holder at a time
  KEY ix_event_section (event_id, section_id),
  CONSTRAINT ck_seat_owner CHECK ((status = 'AVAILABLE') = (reservation_id IS NULL))
);

CREATE TABLE sale_stock (
  flash_sale_id  BINARY(16) PRIMARY KEY,
  product_id     BINARY(16) NOT NULL,
  total          INT        NOT NULL,
  reserved       INT        NOT NULL DEFAULT 0,
  sold           INT        NOT NULL DEFAULT 0,
  unit_price_minor BIGINT   NOT NULL,
  per_user_limit INT        NOT NULL DEFAULT 1,
  starts_at      DATETIME(6) NOT NULL,
  ends_at        DATETIME(6) NOT NULL,
  version        INT        NOT NULL DEFAULT 0,
  CONSTRAINT ck_stock CHECK (reserved >= 0 AND sold >= 0 AND reserved + sold <= total)
);

CREATE TABLE reservations (
  id              BINARY(16) PRIMARY KEY,
  user_id         BINARY(16) NOT NULL,
  type            ENUM('SEAT','QUANTITY') NOT NULL,
  scope_id        BINARY(16) NOT NULL,       -- event_id or flash_sale_id
  quantity        INT        NOT NULL,
  amount_minor    BIGINT     NOT NULL,
  currency        CHAR(3)    NOT NULL,
  status          ENUM('HELD','PAYMENT_PENDING','CONFIRMED','RELEASED') NOT NULL,
  release_reason  ENUM('EXPIRED','PAYMENT_FAILED','USER_RELEASED','ORDER_CANCELLED','REFUNDED') NULL,
  order_id        BINARY(16) NULL,
  expires_at      DATETIME(6) NOT NULL,
  idempotency_key VARCHAR(64) NOT NULL,
  version         INT        NOT NULL DEFAULT 0,
  created_at      DATETIME(6) NOT NULL,
  updated_at      DATETIME(6) NOT NULL,
  -- one active hold per user per event; one purchase per user per sale (limit = 1)
  active_scope_key VARBINARY(40) GENERATED ALWAYS AS (
    CASE
      WHEN type = 'SEAT'     AND status IN ('HELD','PAYMENT_PENDING')             THEN CONCAT(scope_id, user_id)
      WHEN type = 'QUANTITY' AND status IN ('HELD','PAYMENT_PENDING','CONFIRMED') THEN CONCAT(scope_id, user_id)
    END) STORED,
  UNIQUE KEY uq_active_scope (active_scope_key),
  UNIQUE KEY uq_order (order_id),
  KEY ix_expiry (status, expires_at),
  CONSTRAINT ck_res_release_reason CHECK ((status = 'RELEASED') = (release_reason IS NOT NULL))
);

CREATE TABLE reservation_seats (
  reservation_id BINARY(16) NOT NULL,
  event_id       BINARY(16) NOT NULL,
  seat_id        BINARY(16) NOT NULL,
  price_minor    BIGINT     NOT NULL,
  active         BOOLEAN    NOT NULL,        -- flipped in the same tx as the parent status
  active_seat_key VARBINARY(32) GENERATED ALWAYS AS
    (IF(active, CONCAT(event_id, seat_id), NULL)) STORED,
  PRIMARY KEY (reservation_id, seat_id),
  UNIQUE KEY uq_active_seat (active_seat_key)   -- second guard against double holds
);

CREATE TABLE tickets (
  id             BINARY(16) PRIMARY KEY,
  reservation_id BINARY(16) NOT NULL,
  event_id       BINARY(16) NOT NULL,
  seat_id        BINARY(16) NOT NULL,
  user_id        BINARY(16) NOT NULL,
  code           VARCHAR(32) NOT NULL UNIQUE,
  status         ENUM('VALID','VOIDED') NOT NULL,
  live_key VARBINARY(32) GENERATED ALWAYS AS
    (IF(status = 'VALID', CONCAT(event_id, seat_id), NULL)) STORED,
  UNIQUE KEY uq_live_ticket (live_key)       -- a refunded seat can be resold
);
```

Defence in depth for "one owner per seat": (1) Redis gate, (2) `event_seats` single row with conditional update, (3) `uq_active_seat`, (4) `uq_live_ticket`. Defence for "no oversell": (1) Redis buckets, (2) guarded `UPDATE`, (3) `ck_stock`.

### 10.3 Other key constraints

| Table | Constraint | Protects |
|---|---|---|
| `orders` | `UNIQUE (reservation_id)` | One order per reservation, even with different idempotency keys |
| `payments` | `UNIQUE (order_id)`, `UNIQUE (provider_ref)` | One payment per order |
| `payment_callbacks` | `PRIMARY KEY (provider_event_id)` | Duplicate webhooks have one effect |
| `idempotency_keys` | `UNIQUE (user_id, scope, idem_key)` | Duplicate API requests |
| `processed_events` | `PRIMARY KEY (consumer, event_id)` | Duplicate Kafka deliveries |
| `outbox_events` | `PRIMARY KEY (id)`, `KEY (status, created_at)` | Ordered polling |

### 10.4 Growth and retention (DD-19)

- **Read replicas** serve browse and history queries (events list, "my orders").
- **Partitioning caveat:** in MySQL every unique key of a partitioned table must include the partitioning column, which would break the invariant keys above. So:
  - append-only tables (`outbox_events`, `order_status_history`, `notifications`) are **range-partitioned by month** and aged out with `DROP PARTITION`;
  - transactional tables (`reservations`, `orders`, `payments`) are **archived** instead: rows in a terminal state older than 90 days move to `*_archive` tables in batches.
- `processed_events` rows are kept 8 days (longer than Kafka's 7-day retention, so any redelivery is still deduplicated), then purged in batches.
- **No sharding now.** Peak writes (~2k/s) fit one primary. `event_id` / `scope_id` is kept as the future shard key; Vitess is the documented path.
- **Connection budget:** HikariCP ~20 connections per reservation-service pod; the sum across pods must stay under `max_connections`. ProxySQL is the documented option if the pod count grows.

---

## 11. Redis data model

Topology: single node locally; **Redis Cluster** (3 primaries + 3 replicas) in Kubernetes. AOF `everysec` is enabled but nothing depends on it (DD-11).

| Key | Owner | Type | TTL | Purpose |
|---|---|---|---|---|
| `seat:{e:sec}:<seatId>` | reservation | string → reservationId | `expires_at + 2 min` | Seat gate |
| `seatmap:{e:sec}` | reservation | hash seat → A/H/S | none (rebuilt) | Seat map read model |
| `seatcount:{e:sec}` | reservation | hash | none (rebuilt) | Section availability counts |
| `idem:{e:sec}:<userId>:<key>` | reservation | string → reservationId | 24 h | Seat-reservation idempotency fast path |
| `stock:{saleId:b}` | reservation | integer | sale end + 1 day | Stock bucket `b` |
| `buyer:{saleId:userId}` | reservation | string | 15 min pending; sale end + 1 day once reserved | Per-user claim + idempotency |
| `stock-events` | reservation | pub/sub channel | — | Sold-out / available broadcast |
| `wrseq:{scope}` | queue | integer | event end + 1 day | Ticket sequence |
| `wradm:{scope}` | queue | integer | event end + 1 day | `admittedUpTo` |
| `wrticket:{scope}:<userId>` | queue | string → ticketNo | event end + 1 day | One ticket per user |
| `wrpre:{scope}` | queue | set | until T0 | Pre-queue for the shuffle |
| `wrlease:{scope}` | queue | string | 5 s, renewed | Admission-controller leader lease |
| `rl:{route}:<principal>` | gateway | token bucket | seconds | Rate limiting |

Rules: every temporary key has an explicit TTL; each key family has exactly one owning service; multi-key atomicity only happens inside one hash-tag slot.

**Warm-up and repair.** At T−5 min before a HOT on-sale, a job loads seat maps and stock buckets from MySQL. If a key is missing during a sale, a single-flight rebuild (one worker per key via a short lock) restores it from MySQL while other requests get a brief `503` with `Retry-After`. After a Redis restart or failover, a repair pass rebuilds seat keys and maps from `event_seats` (HELD/SOLD rows) and buckets from `sale_stock`.

---

## 12. Kafka: topics, contracts, reliability

### 12.1 Topics (DD-13)

| Topic | Key | Partitions | Producer | Consumers |
|---|---|---|---|---|
| `event-catalog.events` | eventId | 6 | event-service | reservation |
| `flash-sale.events` | flashSaleId | 6 | product-service | reservation |
| `reservation.events` | reservationId | 12 | reservation | order, analytics |
| `order.events` | orderId | 12 | order | reservation, payment, notification, analytics |
| `payment.events` | orderId | 12 | payment | order, analytics |
| `<topic>.dlt` | same | same | error handler | ops / replay tool |

Production settings: replication factor 3, `min.insync.replicas=2`, producers with `acks=all` and `enable.idempotence=true`, retention 7 days (DLT: 30 days). Locally: one broker, RF 1.

**Why these keys.** Ordering is needed per reservation and per order, not per sale. Keying by `saleId` would put an entire flash sale on one partition (one hot partition, one busy consumer). Payment events use `orderId` so they are ordered with the order they belong to.

### 12.2 Event catalog

| Topic | Event types |
|---|---|
| `event-catalog.events` | `EventPublished`, `EventSaleOpened`, `EventSaleClosed`, `EventCancelled` |
| `flash-sale.events` | `FlashSaleScheduled`, `FlashSaleCancelled` |
| `reservation.events` | `ReservationHeld`, `ReservationCheckedOut`, `ReservationConfirmed`, `ReservationConfirmRejected`, `ReservationReleased{reason}` |
| `order.events` | `OrderCreated`, `OrderPaid`, `OrderConfirmed`, `OrderCancelled{reason}`, `OrderRefundRequested`, `OrderRefunded` |
| `payment.events` | `PaymentInitiated`, `PaymentSucceeded`, `PaymentFailed{reason}`, `PaymentRefunded` |

The spec's `inventory.reserved/released` merge into reservation events (same concept, one owner); `notification.requested` is dropped because notification-service consumes `order.events` directly.

### 12.3 Envelope

```json
{
  "eventId": "0192f3a4-7c1e-7b2a-9d4e-5f6a7b8c9d0e",
  "type": "ReservationHeld",
  "version": 1,
  "aggregateType": "Reservation",
  "aggregateId": "0192f3a4-6b00-7aaa-8bbb-0c1d2e3f4a5b",
  "occurredAt": "2026-09-27T10:15:30.123456Z",
  "causationId": "0192f3a4-5a00-7ccc-8ddd-1e2f3a4b5c6d",
  "payload": { "userId": "...", "type": "SEAT", "scopeId": "...", "quantity": 2, "amountMinor": 450000, "currency": "INR", "expiresAt": "..." }
}
```

W3C `traceparent` travels in a Kafka header (it doubles as the correlation id). Contracts are Java records plus JSON Schemas in the shared `rushbook-contracts` module, verified by contract tests. **Evolution rule:** only backward-compatible changes (add optional fields); a breaking change creates a new `version` and both are consumed during migration.

### 12.4 Transactional outbox (DD-15)

```
Business transaction:                     Outbox publisher (every 200 ms, per service):
  UPDATE aggregate ...                      SELECT ... FROM outbox_events
  INSERT outbox_events(...)                  WHERE status='NEW' ORDER BY id LIMIT 500
COMMIT                                       FOR UPDATE SKIP LOCKED
                                            send to Kafka (acks=all), await acks
                                            UPDATE status='SENT'
```

A crash after send and before marking `SENT` causes a re-send — acceptable because consumers deduplicate. UUIDv7 ids keep `ORDER BY id` in creation order. Metrics: `outbox_pending`, `outbox_oldest_age_seconds`.

### 12.5 Consumer rules (DD-16, DD-17)

1. Manual offset commit **after** the database transaction commits (`enable.auto.commit=false`).
2. In the same DB transaction as the business effect: `INSERT processed_events(consumer, event_id)`. A duplicate violates the primary key → skip and commit the offset.
3. State transitions are conditional; an event invalid for the current state is ignored and counted.
4. Transient errors on ordered topics: **blocking retry** with exponential backoff (1 s, 5 s, 25 s), then publish to `<topic>.dlt` with error headers. Non-blocking retry topics (`@RetryableTopic`) are used only for notification-service, where order does not matter.
5. Non-retryable errors (deserialization, validation) go straight to the DLT.
6. An admin endpoint replays DLT messages after a fix; safe because of rule 2.

---

## 13. Idempotency

`Idempotency-Key` (client-generated UUID) is **required** on `POST /reservations/*`, `POST /orders`, `POST /payments` and refunds (DD-22).

**Exception: release is idempotent by state.** `POST /reservations/{id}/release` needs no key: releasing an already-`RELEASED` reservation returns `200` with its current state (whatever the reason, the client's goal is met), and the conditional `UPDATE ... WHERE status='HELD'` guarantees one release and one `ReservationReleased` event. Releasing in `PAYMENT_PENDING` or `CONFIRMED` returns `409 INVALID_RESERVATION_STATE`.

| Aspect | Rule |
|---|---|
| Scope | `(user_id, scope, key)` where scope is the endpoint; keys never collide across users or endpoints |
| Fingerprint | SHA-256 of method + path + canonical JSON body |
| Same key, same fingerprint | Return the stored status code and body (`200` replay) |
| Same key, different fingerprint | `422 IDEMPOTENCY_CONFLICT` |
| Concurrent duplicates | The `idempotency_keys` row is inserted in the **same transaction** as the business effect. The second request blocks on the unique index until the first commits, then reads the stored result |
| Hot path | Seat and flash-sale reservations check a Redis fast path **inside the reservation Lua script** first, so duplicates are rejected without DB access |
| Retention | 24 h |
| Beyond HTTP | Payment webhooks dedupe on `provider_event_id`; Kafka consumers dedupe on `eventId` |

---

## 14. API, security and traffic protection

### 14.1 API surface (v1)

| Area | Endpoints | Served by |
|---|---|---|
| Auth | `POST /auth/register`, `POST /auth/login`, `POST /auth/refresh`, `POST /auth/logout`, `GET /users/me`, `GET /.well-known/jwks.json` | auth |
| Events | `POST /events`, `GET /events`, `GET /events/{id}`, `POST /events/{id}/publish`, `POST /events/{id}/open-sales`, `POST /events/{id}/close-sales` | event |
| Availability | `GET /events/{id}/availability`, `GET /events/{id}/seats?section=` | reservation |
| Flash sales | `POST /flash-sales`, `GET /flash-sales`, `GET /flash-sales/{id}` | product |
| Flash availability | `GET /flash-sales/{id}/availability` | reservation |
| Queue | `POST /queue/{scope}/join`, `GET /queue/{scope}/status`, `POST /queue/{scope}/claim` | queue |
| Reservations | `POST /reservations/seats`, `POST /reservations/products`, `GET /reservations/{id}`, `POST /reservations/{id}/release` | reservation |
| Orders | `POST /orders`, `GET /orders/{id}`, `GET /orders` | order |
| Payments | `POST /payments`, `GET /payments/{id}`, `POST /payments/{id}/refund`, `POST /payments/webhooks/sim`, `POST /payments/{id}/simulate-*` | payment |
| Admin | `GET /admin/reservations`, `GET /admin/orders`, `POST /admin/queue/{scope}/rate`, `POST /admin/dlt/{topic}/replay` | per owner |

All paths are prefixed `/api/v1`. The spec's `POST /flash-sales/{id}/reserve` is dropped in favour of the single `POST /reservations/products`. Errors use **RFC 9457 Problem Details** with a stable `code`:

| Code | HTTP | Meaning |
|---|---|---|
| `SEAT_UNAVAILABLE` | 409 | One or more seats taken (response lists them) |
| `SOLD_OUT` | 409 | No stock left |
| `PURCHASE_LIMIT_REACHED` | 409 | Per-user limit hit |
| `SALE_NOT_ACTIVE` | 409 | Outside the sale window |
| `ADMISSION_REQUIRED` | 403 | HOT scope without a valid admission token |
| `IDEMPOTENCY_CONFLICT` | 422 | Key reused with a different body |
| `RATE_LIMITED` | 429 | With `Retry-After` |
| `INVENTORY_UNAVAILABLE` | 503 | Redis or DB unavailable; with `Retry-After` |
| `VALIDATION_FAILED` | 400 | Malformed body, missing header, 0 or more than 6 seats (response lists `errors`) |
| `RESERVATION_NOT_FOUND` | 404 | Unknown reservation, or one owned by another user (no 403, so ids do not leak) |
| `ACTIVE_HOLD_EXISTS` | 409 | User already holds seats for this event (`uq_active_scope`) |
| `INVALID_RESERVATION_STATE` | 409 | Action not allowed in the current status (e.g. release after checkout) |
| `INVALID_SEAT_SELECTION` | 422 | Duplicate, unknown or multi-section seats |
| `INTERNAL_ERROR` | 500 | Unexpected failure; details only in logs |

An idempotent replay returns `200` with the original body and the header `Idempotent-Replayed: true`; the first success is `201` with `Location`.

### 14.2 Security (DD-24)

- auth-service issues **RS256 JWT access tokens (15 min)** and publishes JWKS. Services verify signatures locally with the public key; no per-request lookup.
- **Refresh tokens (7 days)** are opaque, stored hashed, and rotated on every use; reuse of an already-rotated token revokes the whole token family.
  Details (S2.3b): 32 random bytes (URL-safe Base64), stored as SHA-256 (not BCrypt: 256 random bits cannot be guessed, and a deterministic hash allows an indexed lookup). Expiry is sliding (each rotation gets 7 days). A family is one login; the generated unique key `uq_refresh_active_family` allows one live token per family. Expired is not reuse (401, family kept). Strict: two parallel refreshes with one token count as reuse, so a client must serialize refreshes; a short grace window is future work. Logout revokes the family and always answers 204. Reuse is counted (`rushbook.auth.refresh.reuse`) and logged without the token.
- Passwords: BCrypt, cost 12.
- JWT is verified at the gateway (early rejection) **and** again in every service (Spring Security resource server) — zero trust between services.
- RBAC: `USER`, `ADMIN`. Ownership is checked on every user-specific read/write (`reservation.user_id == jwt.sub`).
- Prices and amounts always come from server-side snapshots, never from the request body.
- Never logged: passwords, tokens, webhook secrets, payment payloads. Credentials come from environment variables / Kubernetes Secrets.
- Internal endpoints (`/internal/**`) are not routed by the gateway and are restricted by Kubernetes NetworkPolicy.

### 14.3 Traffic protection layers

| Layer | Mechanism | Stops |
|---|---|---|
| Edge (documented) | CDN caches status/availability; WAF; bot detection | Bots, volumetric abuse, cacheable reads |
| Waiting room | Admission tokens for HOT scopes | Spike shape; unfair access |
| Gateway, local | Bucket4j in-memory limiter per instance | Coarse load shedding with no network call |
| Gateway, global | Redis token bucket per user / IP | Per-principal abuse |
| Service | Local sold-out flag, Caffeine seat-map cache | Wasted work after sell-out |
| Client | `Retry-After`, exponential backoff with jitter, idempotency keys | Retry storms |

Default limits (tunable): login 5/min per IP+email; reservation endpoints 5/s per user with burst 10; queue join 1/min per user.

---

## 15. Decision log

Each entry: **context → decision → rejected alternatives (and why) → consequences.**

### DD-01 — Microservices instead of a monolith

- **Context.** During a drop, the reservation path needs 10–20× the capacity of auth or notification.
- **Decision.** Microservices with clear data ownership.
- **Rejected.**
  - *Modular monolith* — a genuinely valid choice for normal-day load at 10M users. Rejected because spikes would force scaling the entire application, a failure in one area (e.g. a slow payment provider) exhausts shared thread and connection pools, and one bad deploy takes down everything.
  - *Serverless functions* — cold starts during bursts, per-invocation connection limits to MySQL/Redis, little control over latency.
- **Consequences.** More operational work (deployments, tracing, contracts). Mitigated by shared infrastructure libraries and one repository. We state openly that below spike scale a monolith would be adequate.

### DD-02 — reservation-service owns all allocation state

- **Context.** The spec places seat status in event-service and stock in product-service while reservation-service performs allocation.
- **Decision.** reservation-service owns `event_seats` and `sale_stock`; catalog services own descriptive data only. Inventory is created from catalog events plus a snapshot fetch.
- **Rejected.**
  - *Catalog services own inventory; reservation calls them* — a synchronous hop on the hottest path, and the invariant would be split across two services.
  - *Shared database tables* — couples deployments and schemas; nobody owns the invariant.
- **Consequences.** Seat availability is served by reservation-service; prices are snapshotted at publish time (price changes after publish need an explicit re-sync event).

### DD-03 — Seat locking: Redis gate + MySQL conditional update

- **Decision.** Multi-key Lua on section-tagged keys, then `UPDATE event_seats ... WHERE status='AVAILABLE'` with affected-rows check; unique generated keys as further guards.
- **Rejected.**
  - *`SELECT ... FOR UPDATE`* — correct, but every contender holds a DB connection while waiting on the row lock; at 50k req/s the pool is exhausted and latency collapses.
  - *Optimistic locking only* — correct, but all N−1 losers still make a DB round trip; the DB carries full demand.
  - *Redis `SET NX` only* — Redis replication is asynchronous; after a failover the lock can vanish → double booking.
  - *Redlock* — safety disputed under clock drift and process pauses (Kleppmann's critique); unnecessary when the DB decides.
  - *ZooKeeper/etcd locks* — linearizable but in the thousands of ops/s; wrong tool for this rate.
  - *Hash tag per event* (`seat:{eventId}:...`) — puts a whole stadium on one Redis slot; per-section tags spread the load at the cost of limiting a reservation to one section.
- **Consequences.** Redis failure can cause `409`/`503`, never double booking. Multi-section group bookings are not supported.

### DD-04 — Flash-sale stock: bucketed Lua + guarded UPDATE + CHECK

- **Rejected.**
  - *`UPDATE stock SET n=n-1 WHERE n>0` only* — correct and simplest, but one hot row serialises at ~1–2k tx/s and the full demand hits MySQL.
  - *Redis `DECR` then `INCR` on negative* — not atomic as a check; transient negative stock and messy compensation.
  - *Pre-generated token list with `LPOP`* — elegant for quantity 1, awkward for multi-unit and per-user limits.
  - *Redis as source of truth with async persistence via Kafka* — highest throughput, but a failover loses decrements → oversell. Kept as a possible Phase 7 benchmark only.
  - *All requests into a Kafka queue with one allocator per product* — perfectly fair and contention-free, but the result is asynchronous (poor UX). The waiting room gives fairness with a synchronous answer.
  - *Single stock key* — pins the sale to one Redis core.
- **Consequences.** Per-user limit uses a separate claim key (per-user hash tag), so the claim and the decrement are not one atomic script; this is safe because the claim is taken first and compensated on failure, and the DB unique key is the final guard. Buckets can drain unevenly; the take-stock step falls back to other buckets.

### DD-05 — Own waiting room for HOT scopes

- **Rejected.**
  - *Rate limiting only* — rejects randomly; users hammer retry; bots win.
  - *Queue-it / Cloudflare Waiting Room* — what production systems actually use; noted as the production choice. We build our own to learn and demonstrate the mechanics.
  - *Sorted set with `ZRANK` per poll* — ~200k Redis ops/s from polling alone at 1M waiting users.
- **Decision.** Sequence-number queue; identical, CDN-cacheable status document; signed queue tickets and admission tokens verified locally; shuffled pre-queue; admission rate set manually by admin.
- **Consequences.** No-shows reduce effective admission; the admin tunes K live. Automatic rate control is future work.

### DD-06 — Seat map served from Redis with 1–2 s caching

- **Rejected.** *Reading from MySQL* (largest traffic share would hit the DB); *live push via SSE/WebSocket* (a million long-lived connections is its own project).
- **Consequences.** Users may see a seat as free for up to ~2 s after it is taken; the reservation call is authoritative and returns the exact conflict.

### DD-07 — Hot vs normal demand tiers

- **Decision.** Only `HOT` events/sales go through the queue; movies and dining use the direct path.
- **Rejected.** *Queue everything* — pointless friction and latency for low-contention bookings.

### DD-08 — Reservation first, synchronous checkout

- **Decision.** `POST /reservations/*` → `HELD`; `POST /orders` calls reservation checkout synchronously (REST via `RestClient`, Resilience4j timeout + circuit breaker + bulkhead); the rest is event-driven.
- **Rejected.**
  - *Auto-create order from `ReservationHeld`* — the client must poll for an order right before paying; adds latency and states.
  - *Order drives the reservation* (spec's `CREATED → INVENTORY_RESERVED`) — puts order creation on the hot path for every loser.
  - *gRPC for internal calls* — faster, but only a couple of internal calls exist and none are on the hot path; not worth a second toolchain.
- **Consequences.** A small synchronous dependency order → reservation, only for winners (hundreds/s).

### DD-09 — Separate state machines: order = money, reservation = inventory

- **Rejected.** *One combined state machine on the order* (spec's `INVENTORY_RELEASED` order state) — makes order-service depend on inventory internals and delays cancellation on inventory work.
- **Consequences.** The overall status of a purchase is visible on the order plus its history table; inventory detail is on the reservation.

### DD-10 — Expiry: single DB arbiter + polling job

- **Rejected.**
  - *Redis TTL alone* — the DB never learns the hold ended.
  - *Redis keyspace notifications* — fire-and-forget, lost when no subscriber is connected, not emitted at exact TTL time.
  - *Kafka delayed messages* — Kafka has no native delay; emulation is complex.
  - *RabbitMQ delayed messages* — works, but adds a second broker for one feature.
  - *Quartz job per reservation* — millions of job rows.
- **Consequences.** Expiry lag of a few seconds; exactly one of confirm/expire wins; late payments are refunded automatically.

### DD-11 — Redis failure policy: fail closed, rebuild from MySQL

- **Decision.** Reservation endpoints return `503 INVENTORY_UNAVAILABLE` with `Retry-After` when Redis is down. Rate limiting falls back to the local limiter. Redis state is rebuildable from MySQL at any time.
- **Rejected.** *Fall back to DB-only allocation* — correct, but exposes MySQL to the full crowd exactly when the system is degraded. *Trust Redis persistence* — AOF can still lose the last second, and failover can lose acknowledged writes.
- **Consequences.** A Redis outage during a drop pauses sales rather than risking correctness or the database.

### DD-12 — Kafka as the message broker

- **Rejected.**
  - *RabbitMQ* — has native delays and routing and is simpler at small scale, but deletes messages on consume (no replay), loses ordering with competing consumers, and needs a queue per fan-out consumer. Its main advantage (delays) is covered by the DB poller.
  - *Pulsar* — built-in delays and tiered storage, but thinner ecosystem and heavier operations.
  - *SQS/SNS* — AWS lock-in; FIFO throughput caps per message group; not portable to local Docker.
- **Consequences.** Ordering per partition, replay for recovery and analytics, a mature outbox/CDC ecosystem.

### DD-13 — One topic per aggregate; keys by reservation/order

- **Rejected.** *Topic per event type* (spec) — Kafka orders only within a partition of one topic, so `created` and `expired` on different topics can be seen out of order. *Keys by saleId/eventId* — a hot partition for the entire sale.
- **Consequences.** Consumers filter by `type`; partition counts are sized once (12) because partitions cannot be removed and adding them remaps keys.

### DD-14 — Order-centric choreography for the saga

- **Rejected.**
  - *2PC/XA* — Kafka does not participate; locks held across services; coordinator failure blocks everything.
  - *Temporal/Camunda orchestration* — best visibility and retries, but another stateful cluster and it hides the mechanics we want to demonstrate. Named as the upgrade path if the flow grows.
  - *Pure choreography with no owner* — nobody can answer "where is order X stuck?".
- **Consequences.** The order state machine plus history is the single place to see progress; the saga has four steps, so choreography remains readable.

### DD-15 — Transactional outbox with a polling publisher, from day one

- **Rejected.**
  - *Dual write (DB then Kafka)* — a crash in between loses or invents events.
  - *Kafka transactions* — atomic only across Kafka writes; they cannot include MySQL.
  - *Debezium CDC* — no polling latency or load, but requires Kafka Connect and binlog operations. Phase 7 experiment.
  - *Adding the outbox later (spec's Phase 5)* — means writing direct publishing first and rewriting it.
- **Consequences.** ~200 ms publish latency; small polling load; at-least-once publishing.

### DD-16 — At-least-once delivery + deduplicating consumers

- **Rejected.** *Kafka exactly-once semantics* — covers Kafka-to-Kafka processing only; our effects land in MySQL.
- **Consequences.** Every consumer has `processed_events`; the business effect happens once.

### DD-17 — Blocking retries on ordered topics, DLT, replay

- **Rejected.** *`@RetryableTopic` everywhere* — later messages for the same key overtake the parked one, breaking per-key ordering.
- **Consequences.** A poison message delays its partition by up to ~31 s before moving to the DLT; acceptable for our volumes.

### DD-18 — MySQL 8.4 LTS with READ COMMITTED (no MongoDB)

- **Context.** The workload is update-heavy on a few hot rows (`sale_stock`, `event_seats`), insert-heavy on time-ordered keys, read-heavy on replicas, and needs a credible path to horizontal scale.
- **Decision.** MySQL 8.4 LTS (InnoDB), transaction isolation `READ COMMITTED`, strict SQL mode.
- **Why MySQL fits this workload.**
  - *In-place updates with undo logs.* InnoDB rewrites a hot row in place; PostgreSQL's MVCC writes a new tuple version per update, producing dead tuples and VACUUM pressure on rows updated ~1k times/s. (PostgreSQL HOT updates narrow this gap when no indexed column changes, but still need autovacuum tuning.)
  - *Clustered primary key.* Rows are stored in PK order; UUIDv7 keys append at the end of the index.
  - *Proven sharding path.* Vitess (built at YouTube; used by Slack, GitHub, Shopify) is the most battle-tested sharding layer for any open-source RDBMS.
  - *Simple, well-understood replication* for the read replicas that serve browse traffic.
  - *Industry evidence.* Uber's 2016 PostgreSQL → MySQL migration cited write amplification and replication issues — the same update-heavy pattern.
  - The project spec mandates MySQL, and it is widely used in large consumer platforms.
- **Why READ COMMITTED, not the default REPEATABLE READ.** REPEATABLE READ takes gap/next-key locks on range scans, which causes avoidable lock waits and deadlocks in the expiry poller and outbox publisher (`FOR UPDATE SKIP LOCKED` over ranges). Our correctness never relies on repeatable snapshots: every state change is a conditional `UPDATE`, and InnoDB evaluates `UPDATE ... WHERE` against the latest committed row version (a "current read") under either level.
- **Rejected.**
  - *PostgreSQL* — an equally valid choice, and better in places: native partial unique indexes (we emulate them with nullable generated columns), exclusion constraints (ideal for overlapping time-slot bookings such as dining), transactional DDL (a failed MySQL migration can leave partial DDL), `RETURNING`, JSONB. None of these is decisive for our invariants; MySQL's in-place hot-row updates and Vitess tip the balance, together with the spec requirement.
  - *Microsoft SQL Server* — licence cost (Enterprise is priced per core; significant at 10M-user scale with replicas), weak fit with the Java/Spring open-source ecosystem, lock escalation (row → table locks after ~5,000 locks per statement) is hazardous under hot-spot contention, and no open-source sharding layer comparable to Vitess. Technically capable (filtered indexes, snapshot isolation), but the cost and ecosystem make it a poor fit.
  - *Cassandra/DynamoDB* — great write scale, but no multi-row transactions and only single-partition conditional writes; our problem is correctness, not write volume.
  - *CockroachDB/TiDB* — horizontal scale we do not need, at the cost of latency and operations.
  - *MongoDB (optional in spec)* — no workload needs a document store; outbox and Kafka cover event history.
- **Consequences.** Partial-uniqueness constraints use the generated-column pattern (§10.2). Flyway migrations must be small and forward-only because DDL is not transactional. Time-slot overlap constraints (if dining gains variable-length slots) must be enforced in application logic plus slot-row locking.

### DD-19 — Replicas + monthly partitions + archiving; no sharding yet

- **Consequences.** Simple operations now; documented sharding path (Vitess, key `event_id`). Partitioning is limited to append-only tables because of MySQL's unique-key rule.

### DD-20 — UUIDv7 identifiers stored as BINARY(16)

- **Rejected.** *Auto-increment* — enumerable, leaks volume, unknown before insert, collides across shards. *UUIDv4* — random B-tree inserts cause page splits. *Snowflake* — needs worker-id coordination.

### DD-21 — Money as BIGINT minor units

- **Rejected.** *DOUBLE* — floating-point rounding. *DECIMAL* — acceptable, but `BigDecimal` mapping mistakes (scale, equals) are common.

### DD-22 — Idempotency in Redis (fast path) and MySQL (guarantee)

- **Rejected.** *Redis only* — lost on failover → duplicate orders. *MySQL only* — a DB round trip for every duplicate on the hot path.

### DD-23 — Spring Cloud Gateway (reactive)

- **Rejected.** *NGINX/Envoy/Kong as the only gateway* — faster, but custom logic needs Lua/Wasm. Production layering is documented as CDN → WAF → Envoy/NGINX ingress → our gateway.
- **Note.** Only the gateway is reactive (WebFlux). Services use Spring MVC with blocking JDBC; virtual threads are evaluated under load in Phase 7 (JDK 21 pins carrier threads inside `synchronized` blocks, so this is measured, not assumed).

### DD-24 — Own auth-service with RS256 JWT

- **Rejected.** *Server-side sessions* — a lookup per request, another hot Redis workload at 100k req/s. *HS256* — shared secret means any service could mint tokens. *Keycloak/Cognito* — the production choice, but hides the learning.
- **Consequences.** Revocation is limited to the 15-min access-token lifetime plus refresh-token family revocation. Phone OTP login (what a real District-style app uses) is future work.

### DD-25 — Two-tier rate limiting

- **Rejected.** *Redis-only limiter* — a Redis call per request at 100k req/s is its own hot spot. *Local-only limiter* — limits scale with the number of gateway pods and cannot be enforced per user.

### DD-26 — Scheduled pre-scaling for drops, HPA as backup

- **Rejected.** *CPU-based HPA only* — reacts in 1–3 minutes; a drop peaks at T+0 seconds.
- **Decision.** At T−10 min: scale gateway, queue and reservation deployments; warm JVMs (JIT, connection pools) with synthetic traffic; T−5 min: preload Redis. HPA (optionally KEDA on request rate) handles unexpected load.

### DD-27 — Observability stack

- **Decision.** Micrometer → Prometheus → Grafana; Micrometer Tracing → OTLP → Tempo (or Jaeger); Spring Boot structured JSON logs; kafka-exporter for lag. Trace id is the correlation id across HTTP and Kafka.
- **Rejected.** *Custom correlation-id header* — duplicates what W3C trace context already provides.

### DD-28 — Java 21, Spring Boot 3.5, Maven

- **Decision.** Java 21 LTS, Spring Boot 3.5.x, Spring Cloud 2025.0.x, Maven multi-module.
- **Rejected.** *Java 25 + Boot 4* — newer, but the team chose the more widely known 3.x line. *Gradle* — Maven chosen for familiarity and ubiquity.
- **Consequences.** Pinned to Boot 3.5.16 / Spring Cloud 2025.0.3 (latest patches as of Sept 2026). The 3.5 line is near the end of its support window and Boot 4.1 is current, so upgrading to Boot 4 is listed as future work.

### DD-29 — Load testing with distributed JMeter and an open workload model

- **Rejected.** *Single-machine JMeter at 10k+ threads* — measures the load generator, not the system. *Closed model only* — suffers from coordinated omission (the generator slows down with the server and hides latency).

---

## 16. Failure modes

| Failure | Detection | Behaviour | Invariant held by |
|---|---|---|---|
| Redis down | Connection errors, circuit breaker | Reservations `503` + `Retry-After`; queue pauses; gateway uses local limiter | Nothing allocated without the DB |
| Redis failover loses recent writes | `db_guard_rejections` spike | DB guard rejects stale winners (`409`); repair pass rebuilds from MySQL | DB guard + constraints |
| Redis key evicted/missing mid-sale | Lua returns `MISSING` | Single-flight rebuild from MySQL; brief `503` | DB guard |
| MySQL primary down | Health checks, pool timeouts | `503`; Redis compensated; no success response without commit | No false confirmation |
| Crash between Redis take and DB commit | Stock reconciler / seat TTL | Temporary undersell; reconciler restores units; seat key expires | Only undersell possible |
| Crash after DB commit, before outbox publish | Outbox backlog | Publisher sends on restart | Outbox row committed atomically |
| Crash after Kafka send, before marking SENT | — | Event re-sent | Consumer dedupe |
| Consumer crash mid-processing | Consumer lag | Offset not committed; redelivered after rebalance | `processed_events` |
| Duplicate / reordered events | `consumer_duplicates`, `ignored_transitions` | Ignored | Conditional transitions |
| Poison message | Retry exhaustion | DLT after ~31 s; alert; replay after fix | Partition resumes |
| Payment provider timeout | Timeout poller | `FAILED(TIMEOUT)` → cancel → release | Order recoverable |
| Duplicate webhook | PK violation on `payment_callbacks` | Dropped | One payment transition |
| Late capture after timeout | Webhook for `FAILED` payment | Auto refund | No money without ticket |
| Reservation expires during payment | Conditional update race | One of confirm/expire wins; loser path refunds | Single arbiter |
| order-service crash after checkout, before insert | Client retry / expiry | Retry replays same `orderId`; otherwise hold expires | Idempotent checkout |
| Queue-service leader dies | Lease expiry (5 s) | Another instance takes the lease; admission pauses ≤ 5 s | Admission counter in Redis |
| Service restart | — | State recovered from DB and Kafka; pollers resume | Durable state only |
| Traffic 100× over plan | Queue depth, latency | Waiting room absorbs; admin lowers K; edge caches status | Admission control |

---

## 17. Consistency guarantees

**Guaranteed (by database constraints, independent of Redis):**

1. **No oversell** — `reserved + sold <= total` is a `CHECK` constraint.
2. **No double booking** — one row per seat with conditional update; unique active-hold and live-ticket keys.
3. **No money without a ticket** — every successful payment ends in `CONFIRMED` or `REFUNDED` (late payments and confirm rejections trigger refunds).
4. **Every hold is released eventually** — within `expires_at` + 30 s grace + one poll interval (≈5 s), barring a prolonged database outage.
5. **Effectively-once business effects** — for API retries (idempotency keys), webhooks (`provider_event_id`) and Kafka redeliveries (`processed_events`).
6. **Recoverability** — all state needed to resume lives in MySQL and Kafka; Redis is always rebuildable.

**Explicitly not guaranteed:**

- Seat maps and availability are eventually consistent (1–2 s stale).
- Temporary undersell is possible after Redis drift, until reconciliation.
- No end-to-end exactly-once delivery; no global ordering across aggregates.
- Queue fairness is per account, not per human (multi-account bots are an edge concern).

---

## 18. Observability

### 18.1 Metrics

| Metric | Type | Why |
|---|---|---|
| `http_server_requests_seconds` | histogram | Rate, errors, p50/p95/p99 per endpoint |
| `rushbook_reservation_attempts_total{type,outcome}` | counter | Success / conflict / sold-out / limit / error |
| `rushbook_reservation_duration_seconds{type}` | histogram | Hot-path latency |
| `rushbook_redis_gate_rejections_total{type}` | counter | Contention absorbed by Redis |
| `rushbook_db_guard_rejections_total{type}` | counter | **Redis drift signal** — should be ~0 |
| `rushbook_stock_drift_units{sale}` | gauge | Reconciler findings |
| `rushbook_sellout_seconds{sale}` | gauge | Time from open to sold-out |
| `rushbook_queue_waiting{scope}`, `rushbook_queue_admitted_total{scope}` | gauge / counter | Waiting-room health |
| `rushbook_order_transitions_total{from,to}` | counter | Saga flow |
| `rushbook_payment_outcomes_total{outcome}` | counter | Success / declined / timeout / late capture |
| `rushbook_outbox_pending`, `rushbook_outbox_oldest_age_seconds` | gauge | Publishing health |
| `rushbook_expiry_released_total{type}` | counter | Expiry activity |
| `rushbook_consumer_duplicates_total`, `rushbook_ignored_transitions_total` | counter | Redelivery / reordering visibility |
| `rushbook_dlt_messages_total{topic}` | counter | Poison messages |
| `kafka_consumergroup_lag` | gauge | Consumer lag (kafka-exporter) |
| `hikaricp_connections_*`, `jvm_*`, Redis `commandstats` | — | Resource saturation |

### 18.2 Alerts

Outbox oldest age > 30 s · consumer lag growing for 5 min · any new DLT message · `db_guard_rejections` spike · reservation p99 above target · reservations past `expires_at + 2 min` still active (stuck expiry) · late-capture refunds > 0 (investigate provider timeouts).

### 18.3 Logs and traces

Spring Boot structured JSON logging (ECS format). Every log line carries `traceId`, `spanId` and, where relevant, `reservationId`, `orderId`, `eventId`, `saleId`. Traces span gateway → reservation → Kafka → order → payment through the W3C `traceparent` header in HTTP and Kafka.

### 18.4 Targets to validate (not claims)

Reservation p99 < 250 ms at the admitted rate · seat-map p99 < 100 ms · queue status served from cache · zero oversell and zero double booking in every test run.

---

## 19. Deployment and scaling

### 19.1 Local (Docker Compose)

All nine services, MySQL 8.4 (one instance, seven schemas), Redis 7.4 (single node), Kafka 4.x (single KRaft broker), Prometheus, Grafana, Tempo. One `docker compose up` brings up the full system.

### 19.2 Kubernetes

```mermaid
flowchart TB
    ing["Ingress (NGINX / Envoy)"]
    cron["Pre-scale job<br/>(T-10 min before HOT on-sale)"]

    subgraph prescaled["Pre-scaled for HOT drops · HPA as backup"]
        gw["api-gateway"]
        q["queue-service"]
        r["reservation-service"]
    end

    subgraph standard["Standard services · HPA"]
        o["order-service"]
        p["payment-service"]
        a["auth / event / product"]
        n["notification-service"]
    end

    subgraph stateful["Stateful infrastructure · operators"]
        rc[("Redis Cluster<br/>3 primaries + 3 replicas")]
        my[("MySQL<br/>primary + read replicas")]
        kf[["Kafka via Strimzi<br/>3 brokers · RF 3"]]
    end

    ing --> gw
    cron -.->|scales| prescaled
    gw --> q
    gw --> r
    gw --> standard
    prescaled --> rc
    r --> my
    r --> kf
    standard --> my
    standard --> kf
```

- One Deployment + Service per microservice; ConfigMaps for configuration, Secrets for credentials.
- Readiness probe includes DB/Redis/Kafka connectivity; liveness probe is process-only (a dependency outage must not cause restart loops).
- Resource requests/limits on every pod; PodDisruptionBudgets for gateway, queue and reservation.
- NetworkPolicies block external access to `/internal/**` and restrict DB access per service.
- Pre-scaling job for HOT events (DD-26); HPA on CPU as backup, optionally KEDA on request rate.
- Kafka via the Strimzi operator; Redis Cluster via an operator or Helm chart; MySQL via an operator with replicas.

---

## 20. Load testing and correctness verification

### 20.1 Tooling

- **JMeter 5.6.x in distributed mode** — one controller, several worker containers (each worker ~1–2k threads), so the load generator is never the bottleneck.
- **Open workload model** (Arrivals / Concurrency Thread Group from the plugins) for burst scenarios, avoiding coordinated omission.
- **JUnit concurrency tests** (thread pool + `CountDownLatch` start barrier + Testcontainers) prove correctness independently of JMeter.
- **Toxiproxy** (via Testcontainers) injects latency and outages into MySQL, Redis and Kafka connections.

### 20.2 Scenarios

| ID | Scenario | Shape | Key measurements |
|---|---|---|---|
| A | Flash sale | 10k units; burst of arrivals at T0 through the waiting room | Throughput, p95/p99, sell-out time, success vs rejected, **oversell count**, Redis ops/s, DB guard rejections, Kafka lag |
| B | Ticket drop | Small seat pool; many users targeting the same seats | **Duplicate booking count**, conflict rate, reservation latency, DB lock waits |
| C | Normal day | Movie-style browse:book mix ~100:1 across many shows | Latency under steady load, cache hit rates |
| D | Soak | Scenario C for 2 h | Leaks, outbox/lag stability, GC |
| E | Failure under load | A/B while killing Redis primary, a consumer, the payment provider | Recovery time, invariants still hold |

### 20.3 Invariant checks after every run

Run with a read-only verification user that may read across schemas (verification tooling only).

```sql
-- 1. Oversell: sold must equal confirmed quantity and never exceed total
SELECT s.flash_sale_id, s.total, s.sold, COALESCE(SUM(r.quantity), 0) AS confirmed
  FROM rb_reservation.sale_stock s
  LEFT JOIN rb_reservation.reservations r
         ON r.scope_id = s.flash_sale_id AND r.type = 'QUANTITY' AND r.status = 'CONFIRMED'
 GROUP BY s.flash_sale_id, s.total, s.sold
HAVING s.sold <> confirmed OR confirmed > s.total;

-- 2. Double booking: at most one valid ticket per seat
SELECT event_id, seat_id, COUNT(*) FROM rb_reservation.tickets
 WHERE status = 'VALID' GROUP BY event_id, seat_id HAVING COUNT(*) > 1;

-- 3. Stuck holds: nothing active long past its expiry
SELECT COUNT(*) FROM rb_reservation.reservations
 WHERE status IN ('HELD','PAYMENT_PENDING') AND expires_at < NOW(6) - INTERVAL 2 MINUTE;

-- 4. Money without a ticket: succeeded payments whose order did not end confirmed or refunded
SELECT p.id FROM rb_payment.payments p
  JOIN rb_order.orders o ON o.id = p.order_id
 WHERE p.status = 'SUCCEEDED' AND o.status NOT IN ('CONFIRMED','REFUND_PENDING','REFUNDED')
   AND p.updated_at < NOW(6) - INTERVAL 5 MINUTE;

-- 5. Duplicate orders per reservation (must be impossible by constraint)
SELECT reservation_id, COUNT(*) FROM rb_order.orders GROUP BY reservation_id HAVING COUNT(*) > 1;
```

Every query must return zero rows (query 3 must return 0). A run with any non-zero result is a failed run regardless of throughput.

### 20.4 What every result must record

Git commit · hardware (CPU, RAM) of system and load generators · container/pod limits · replica counts · versions (JDK, Boot, MySQL, Redis, Kafka) · key configuration (pool sizes, partitions, buckets, admission rate) · dataset (seats, stock, users) · workload profile and duration · warm-up · raw JMeter output and Grafana snapshots. Results live in `docs/performance/` and are the only source for README or resume numbers.

---

## 21. Repository structure

```
rushbook/
├── pom.xml                        # parent: dependency management, plugins
├── libs/                          # infrastructure only — no domain logic
│   ├── rushbook-contracts/        # event records + JSON Schemas + contract tests
│   ├── rushbook-data/             # UUIDv7 ids, BINARY(16) / UTC DATETIME(6) conversions
│   ├── rushbook-web-common/       # problem details, trace/correlation, security config
│   ├── rushbook-outbox/           # outbox table + polling publisher
│   └── rushbook-idempotency/      # idempotency filter + storage
├── services/
│   ├── api-gateway/
│   ├── auth-service/
│   ├── event-service/
│   ├── product-service/
│   ├── queue-service/
│   ├── reservation-service/
│   ├── order-service/
│   ├── payment-service/
│   └── notification-service/
├── infrastructure/
│   ├── docker/                    # compose files
│   ├── kubernetes/
│   ├── prometheus/
│   └── grafana/
├── docs/
│   ├── design-decisions.md        # this document
│   ├── architecture/
│   ├── adr/
│   ├── api/
│   └── performance/
├── load-tests/
│   ├── jmeter/
│   └── verify/                    # invariant SQL + runner
└── README.md
```

Package layout inside a service (reservation-service shown). Plain layered names, one direction of dependency: `controller → service → dao`, and `model` depends on nothing.

```
com.rushbook.reservation
├── controller   # REST endpoints (Spring MVC), input validation, global exception → Problem Details mapping
├── dto          # request/response records (the HTTP contract)
├── model        # Reservation, statuses and their transition rules; no Spring, no SQL
├── service      # use cases: reserve, release, checkout, confirm, expire; owns @Transactional
├── dao          # SQL via JdbcClient: conditional updates return affected rows, nothing decides here
├── exception    # business exceptions carrying a stable error code (SEAT_UNAVAILABLE, ...)
├── scheduler    # @Scheduled entry points (expiry poller, reconciler); they only call services
├── redis        # Lua script adapters, seat gate, seat map (scripts in src/main/resources/redis/)
├── kafka        # consumers and outbox wiring
├── config       # Spring configuration and typed properties
└── util         # small helpers (UUIDv7 generator)
```

**Shared-library rule:** `libs/` holds infrastructure code only. Domain logic in a shared library would couple services' release cycles (a distributed monolith).

---

## 22. Roadmap

Revised to resolve the spec's conflict between its phase list and its build-order diagram.

| Phase | Deliverables |
|---|---|
| **0 — Design** | This document; repository skeleton; `CLAUDE.md` (org policy); event contracts drafted |
| **1 — Foundation** | Maven multi-module; gateway; auth-service (RS256, JWKS, refresh rotation); Compose with MySQL/Redis/Kafka/Prometheus/Grafana; `libs/` (problem details, tracing, idempotency, outbox skeleton) |
| **2 — Ticketing core** | event-service catalog + `EventPublished` + snapshot endpoint; reservation-service seat inventory; seat Lua + DB guard; seat map read model; expiry poller; JUnit concurrency tests |
| **3 — Checkout saga** | order-service, payment-service + simulator; outbox publishing; `processed_events`; state machines; late-capture and confirm-rejected refunds; notification-service |
| **4 — Flash sale + traffic protection** | product-service; stock buckets, buyer claims, sold-out flag, reconciler; two-tier rate limiting; queue-service + admission tokens |
| **5 — Reliability** | Blocking retries + DLT + replay; Redis repair and warm-up jobs; Toxiproxy failure-injection suite; guarantee verification |
| **6 — Observability** | Business metrics, Grafana dashboards, tracing across Kafka, alerts |
| **7 — Performance** | Distributed JMeter; baselines; bottleneck analysis; experiments (Debezium, split stock rows, virtual threads, Redis-only stock); recorded results |
| **8 — Kubernetes** | Manifests/Helm; Strimzi; Redis Cluster; probes, PDBs, NetworkPolicies; pre-scale job; HPA/KEDA; load test in cluster |
| **9 — Documentation** | README with measured results; architecture diagrams; ADRs extracted from §15 |

### 22.1 Progress

| Slice | Date | Delivered | Proof |
|---|---|---|---|
| **S1 — seat reservation engine** (part of Phase 2, built before Phase 1 on purpose) | 2026-12-20 | `reservation-service`: Flyway schema with invariant constraints (§10.2 subset + `idempotency_keys` + `outbox_events`), `POST /reservations/seats` (conditional `UPDATE`, idempotency row first, outbox row in the same transaction), seat map from MySQL, `GET /reservations/{id}`, user release (idempotent by state, §13), expiry poller (§9.3, per-row transactions). Compose with MySQL 8.4 + Redis 7.4. | 86 tests on Testcontainers MySQL; `SeatContentionIT`: 200 concurrent requests for one seat → exactly one `201`, 199 × `409`, SQL invariants hold, 5 repetitions per run |
| **S1 stretch — Redis seat gate** | 2026-12-21 | `reserve_seats.lua` (replay → check all seats → set all or none with `PXAT expires_at + 2 min`, seat map `H`, idem key 24 h) and `release_seats.lua` (compare-and-delete seats + idem key, seat map `A`) per §5.2. Gate runs before the transaction; DB guard rejection of a gate winner → compensation + `rushbook.db.guard.rejections`; Redis release after commit for user release and expiry (§9.3); Redis down → `503` (DD-11). `seatcount` deferred: `HINCRBY` on an empty hash would start at 0 until a loader exists. | 106 tests (+ Testcontainers Redis 7.4); `SeatGateIT` (Lua spec, 14), `RedisGateIT`: stale Redis → MySQL still rejects, no double booking; `RedisDownIT`: fail closed, nothing written |
| **S2.1 — shared libs** | 2026-12-21 | `libs/rushbook-data` (UUIDv7 `IdGenerator`, `JdbcTypes`), `rushbook-contracts` (`EventEnvelope`), `rushbook-web-common` (`ProblemCode`, `BusinessException`, abstract Problem Details handler; each service names its 503 code), `rushbook-idempotency`, `rushbook-outbox` (generic `append(topic, aggregate, ...)`). Beans via Spring Boot auto-configuration; domain codes, topic names and the `idem:` Redis fast path stay in reservation-service. Tables stay in each service's own Flyway migrations. | 114 tests: all 106 service/lib tests unchanged in behaviour + 8 lib unit tests (idempotency replay rules, outbox envelope) |
| **S2.2 — S1 review fixes** | 2026-12-22 | DB pool exhausted (Hikari `connection-timeout`): a `@Transactional` method fails with `CannotCreateTransactionException` (not a `DataAccessException`); the shared handler now maps it to `503` + `Retry-After` like other transient failures, instead of `500`. One active hold per user per event proven under a race: same user, two seats, two threads → one `201`, one `409 ACTIVE_HOLD_EXISTS` (`uq_active_scope`), loser's Redis seat key compensated. | 123 tests: + `DbPoolExhaustedIT` (pool 1, 250 ms; GET, release, reserve, recovery) + `OneActiveHoldIT` (repeated 5×) |
| **S2.3 — auth-service** | 2026-12-23 | `auth-service` (8081): `users` (`email` `utf8mb4_bin` + lower-case `CHECK`, unique; role `CHECK`), `POST /auth/register` (BCrypt 12, 72-byte limit), `POST /auth/login` (RS256 access token, 15 min, `Cache-Control: no-store`), `GET /users/me` (resource server: signature, `exp`/`nbf`, `iss`, `aud`), `GET /.well-known/jwks.json` (public key only, `kid` = RFC 7638 thumbprint). Login answers the same `401 INVALID_CREDENTIALS` for unknown email and wrong password and always runs BCrypt once (dummy hash) so timing does not reveal accounts. Key from `RB_AUTH_JWT_PRIVATE_KEY` (PKCS#8 PEM, ≥ 2048 bits); ephemeral key only with `allow-ephemeral-key` (dev, tests), otherwise startup fails. 401/403 as Problem Details with `WWW-Authenticate`. Refresh tokens deferred to S2.3b. | 164 tests: + 41 in auth-service — `AuthApiIT` (16: tampered, expired, foreign-key, wrong `iss`/`aud`, deleted user), `RegisterRaceIT` (10 threads, one email → one `201`), `SchemaInvariantsIT` (4), `JwtKeyConfigTest` (6), `TokenIssuerTest` (5), `AuthServiceTest` (9) |
| **S2.3b — refresh tokens** | 2026-12-23 | `refresh_tokens` (V2: SHA-256 `token_hash` unique, status `CHECK`, one ACTIVE per family via generated unique key, `ON DELETE CASCADE` from `users`). Login also returns a refresh token (7 days, sliding). `POST /auth/refresh`: find by hash → not ACTIVE = reuse → revoke family (`noRollbackFor`, so the revoke commits with the 401) → expired = 401 → conditional `UPDATE ... WHERE status = 'ACTIVE'` decides races → next token in the same family; the user is reloaded, so the new access token has the current role. `POST /auth/logout`: revokes the family, always `204`. Deadlock found by the race test and fixed: revoking via `family_id` locked the old row's index entry and primary key in opposite orders in two transactions; revoking via `active_family_id` touches only the live row. | 195 tests: + 31 — `RefreshApiIT` (15: rotation chain, theft scenario, other sessions unaffected, expiry, role change, logout), `RefreshRaceIT` (10 parallel refreshes of one token → one `200`, nine `401`, family revoked; 5×; 20× with no deadlock during the fix), `OpaqueTokensTest` (5), `SchemaInvariantsIT` (+3), `AuthServiceTest` (+3) |

S1 temporary shortcuts (listed in the README): `X-User-Id` header instead of JWT; dev-only seed instead of event-service; outbox rows not yet published; seat map still read from MySQL (the Redis `seatmap` hash is written, not read); no `seatcount`, warm-up or repair job yet.

If ADR files are written later, they map from this log as: ADR-001 ← DD-01 · ADR-002 ← DD-03/DD-11 · ADR-003 ← DD-12/DD-13 · ADR-004 ← DD-03 · ADR-005 ← DD-04 · ADR-006 ← DD-22 · ADR-007 ← DD-15 · ADR-008 ← DD-02/DD-18/DD-19 · ADR-009 ← DD-10 · ADR-010 ← DD-05 · ADR-011 ← DD-14.

---

## 23. Known limitations and future work

- **Spring Boot 4 upgrade** — Boot 3.5 is near the end of its support window; plan migration (Jackson 3, modularised starters).
- **Automatic admission control** — derive the admission rate from reservation latency, error rate and remaining inventory.
- **Bot protection** — CAPTCHA at queue join, device fingerprinting, per-payment-instrument limits; production would use a managed waiting room and WAF.
- **Live seat updates** — SSE/WebSocket push with fan-out infrastructure.
- **Phone OTP login** — as used by real District-style apps.
- **Temporal orchestration** — if the saga grows beyond a handful of steps.
- **Debezium CDC** in place of the polling publisher.
- **Sharding** with Vitess on `event_id` if write volume ever exceeds one primary.
- **Per-user limits > 1** — needs a `sale_buyers` table with a quantity `CHECK` instead of the unique key.
- **Multi-section group bookings** — currently one section per reservation because of Redis slot grouping.
- **Multi-region** — active-passive failover; active-active is out of scope because inventory needs a single writer.
- **PostgreSQL** — would simplify the partial-uniqueness constraints if the project ever moves off MySQL.

---

## 24. Glossary

| Term | Meaning |
|---|---|
| **Gate** | Redis layer that rejects losers quickly; not trusted for correctness |
| **Decider / DB guard** | MySQL conditional update and constraints that authoritatively accept a winner |
| **Hash tag** | The `{...}` part of a Redis key; keys with the same tag share a cluster slot, enabling multi-key Lua |
| **Bucket** | One of N Redis keys that together hold a flash sale's remaining stock |
| **Buyer claim** | Per-user Redis key enforcing the purchase limit and fast idempotency |
| **Admission token** | Short-lived signed token proving a user left the waiting room for a scope |
| **HOT / NORMAL** | Demand tier deciding whether a scope requires the waiting room |
| **Outbox** | Table written in the business transaction, published to Kafka asynchronously |
| **Arbiter** | The reservation row: the single place where confirm-vs-expire is decided |
| **Late capture** | Provider reports payment success after we already timed the payment out |
| **Claim-check** | Sending a reference in an event and fetching the large payload separately |
| **Coordinated omission** | Load-test error where the generator slows down with the system and hides latency |