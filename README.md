# RushBook

A distributed backend for scarce inventory — event seats and flash-sale stock — built to stay correct when a million users compete for the same seat or the last few units.

> **Status:** design complete, Phase 0 (repository skeleton). Implementation proceeds phase by phase; see the roadmap in the design document.

## Why this project

Booking systems are easy at low traffic and hard during a ticket drop or flash sale. RushBook focuses on the hard parts:

- **No overselling, no double booking** under extreme contention — Redis gates the crowd, MySQL constraints decide the winners.
- **Waiting room** that turns a burst of arrivals into a controlled admission rate.
- **Reservation expiry** racing safely with payment completion.
- **Idempotent APIs and Kafka consumers**, transactional outbox, retries and dead-letter handling.
- **Observability and load testing** — every performance claim backed by a recorded, reproducible run.

## Documentation

- [Design decisions](docs/design-decisions.md) — scale model, architecture, data model, Kafka contracts, failure modes, guarantees, and every decision with its rejected alternatives.

## Tech stack

Java 21 · Spring Boot 3.5 · Spring Cloud Gateway · MySQL 8.4 · Redis 7.4 · Apache Kafka (KRaft) · Prometheus/Grafana · Testcontainers · JMeter · Docker Compose · Kubernetes

## Getting started

Prerequisites: JDK 21, Docker Desktop.

```bash
./mvnw -q validate
```

Local environment setup, API examples and measured performance results will be added as the phases land.