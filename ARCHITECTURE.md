# Architecture — Tomato Live Backend

## 1. Architectural Overview (Modular Monolith)

Tomato Live uses a single-deployable **Spring Boot 3.5 (Java 21)** modular monolith with clear domain packages (`auth`, `order`, `rider`, `dispatch`, `tracking`, `payment`, `support`, `restaurant`, `common`, `config`). PostgreSQL is the transactional source of truth; Redis GEO + ZSET handles high-frequency spatial ingestion with automatic PostgreSQL failover.

```mermaid
flowchart LR
    Clients["Customer / Restaurant / Rider / Simulator"] --> RL["RateLimitFilter (Token Bucket)"]
    RL --> JWT["JwtAuthenticationFilter (Stateless HS256)"]
    JWT --> API["REST & SSE Controllers"]

    API --> OrderSvc["OrderService (State Machine + Idempotency)"]
    API --> RiderLoc["RiderLocationService (Geo + Circuit Breaker)"]
    API --> PaySvc["PaymentWebhookService (Raw-Body HMAC + Replay)"]
    API --> SupSvc["AiSupportService + SupportOrderTool"]
    API --> TrackSvc["TrackingService (SSE Registry + Live ETA)"]

    OrderSvc -- "AFTER_COMMIT OrderReadyEvent" --> Worker["DispatchWorker (@Async + @Scheduled)"]
    Worker --> DispSvc["DispatchService (SKIP LOCKED + Min-Heap + RouteBatchOptimizer)"]

    OrderSvc & PaySvc & DispSvc --> PG[("PostgreSQL 17 (Flyway V1/V2)")]
    RiderLoc --> Redis[("Redis 7.4 GEO + ZSET")]
    RiderLoc -. "Circuit OPEN Fallback / Resync" .-> PG
    RiderLoc -- "RiderLocationUpdatedEvent" --> TrackSvc
    OrderSvc & DispSvc -- "OrderStatusChangedEvent" --> TrackSvc
```

---

## 2. Data Model (PostgreSQL + Redis)

### Relational Schema (`V1__init_schema.sql` & `V2__partial_offer_rider_index.sql`)

```mermaid
erDiagram
    users ||--o| customers : "user_id"
    users ||--o| restaurants : "user_id"
    users ||--o| riders : "user_id"
    customers ||--o{ orders : "customer_id"
    restaurants ||--o{ orders : "restaurant_id"
    riders ||--o{ orders : "rider_id"
    orders ||--|{ order_items : "order_id"
    orders ||--o| dispatch_jobs : "order_id"
    orders ||--o{ delivery_offers : "order_id"
    riders ||--o{ delivery_offers : "rider_id"
```

Key database-enforced invariants:
- **`riders`**: `CHECK (active_order_count >= 0 AND active_order_count <= capacity)` + `@Version` optimistic lock prevents capacity overflow across all nodes.
- **`delivery_offers`**:
  - `uq_offer_pending_per_order`: partial unique index on `(order_id) WHERE status = 'PENDING'` (at most one active pending offer per order).
  - `uq_offer_order_accepted`: partial unique index on `(order_id) WHERE status = 'ACCEPTED'` (at most one rider can ever be assigned per order).
  - `uq_offer_order_rider_active` (`V2`): partial unique index on `(order_id, rider_id) WHERE status IN ('PENDING', 'ACCEPTED')`, preventing simultaneous duplicate offers to the same rider while allowing re-offers after `EXPIRED`.
- **`idempotency_keys`**: unique constraint on `(actor_id, endpoint, idempotency_key)` stores SHA-256 request digest and cached JSON response.
- **`payment_events`**: unique constraint on `event_id` deduplicates retried/replayed webhooks idempotently.

### Redis Data Structures
- `riders:geo` (`GEO`): `(lng, lat, riderId)` updated on every ping via `GEOADD` / `GEOSEARCH`.
- `riders:last_seen` (`ZSET`): `(riderId -> epochMs)` evaluated by `findNearestOnlineRiders` (`>= now - 60s`) and `sweepOfflineRiders` batch eviction (`OFFLINE_SWEEP_BATCH = 500`).
- `rider:meta:{id}` (`HASH`, `TTL >= 120s`): caches `lastDbSyncMs` so Redis pings write PostgreSQL only every `45s` (`DB_CHECKPOINT_INTERVAL_MS`).

---

## 3. Core Engineering Patterns & Trade-offs

### 1. Deadlock-Free Concurrency & Zero Double Assignment
- **Async dispatch boundary:** Moving an order to `READY` writes `dispatch_jobs` in the same DB transaction and wakes `DispatchWorker` via `@TransactionalEventListener(AFTER_COMMIT)`, keeping HTTP calls non-blocking.
- **Multi-instance work leasing:** Background workers lease due jobs with `SELECT ... FROM dispatch_jobs ... FOR UPDATE SKIP LOCKED`, set a 5s `locked_until`, prioritize via Binary Min-Heap (`next_attempt_at - ageBoost - surgeBoost`), and process across Java 21 virtual threads.
- **Consistent global lock order:** Both `DispatchService.acceptOfferTransactional` and `OrderService.updateStatus` acquire pessimistic row locks in strict order **`orders -> delivery_offers -> riders`**, preventing `40P01` cross-transaction deadlocks during simultaneous rider acceptance vs cancellation. `RetrySupport` wraps transient lock contention with bounded exponential backoff + jitter.

### 2. PostgreSQL Idempotency Race Safety
- Executing `INSERT INTO idempotency_keys` inside a `@Transactional` boundary causes PostgreSQL to mark the entire transaction aborted (`25P02`) on unique conflict. `OrderService.createOrder` runs creation inside a child `TransactionTemplate` so a `DataIntegrityViolationException` rolls back cleanly and replays the committed winner row in a fresh read transaction (`MessageDigest.isEqual` digest verification).

### 3. Algorithmic Optimizations
- **Spatial Surge (`SpatialGridSurgeIndex`):** 64-bit packed `0.01 deg` (~1.1 km) grid keys with a 5-minute ring buffer compute surge multipliers in $O(1)$ without synchronous `COUNT(*)` SQL scans.
- **Top-K Geo Fallback (`RiderLocationService`):** When `ResilientCircuitBreaker` (`3` failures, `10s` cooldown) opens on Redis outage, GPS pings fail over to an in-memory mirror + throttled `10s` PostgreSQL checkpoint and `2s` cross-node DB presence refresh using a bounded Max-Heap in $O(N \log K)$ time and $O(K)$ space. When Redis recovers (`HALF_OPEN -> CLOSED`), `resyncFromDatabaseSafe()` restores active riders into Redis GEO.
- **2-Order Route Batching (`RouteBatchOptimizer`):** Evaluates precedence-constrained pickup/dropoff permutations in $O(1)$ to cap marginal detour distance (`max-batch-detour-km: 2.5`).

### 4. Key Trade-offs
- **Modular Monolith vs Microservices:** Avoided cross-service distributed sagas and network hops so order state, dispatch offers, and rider capacity share ACID transactions. *Trade-off:* scales vertically / horizontally via stateless replicas sharing PostgreSQL & Redis; per-JVM `SseEmitter` maps (`TrackingService`) and `SpatialGridSurgeIndex` are local to each instance (sticky sessions or Redis Pub/Sub would be needed for multi-replica live SSE push fan-out).
- **SSE `?token=` Query Param vs Cookies:** Supported strictly on `GET /api/orders/*/track` alongside `Authorization: Bearer` so browser `EventSource` works directly. *Trade-off:* reverse-proxy logs can record URL query tokens unless access log query strings are scrubbed.
- **Dedicated Redis Health in `SystemHealthIndicator`:** Spring's built-in `RedisHealthIndicator` is disabled in favor of `deliverySubsystem` (`UP` / `DEGRADED`, HTTP `200`) so transient Redis blips degrade seamlessly to PostgreSQL instead of failing platform `/actuator/health` probes with `503`.

---

## 4. Verified Quality & Load Summary

- **Automated Test Suite (`.\mvnw.cmd clean verify -B`):** **1,076 / 1,076 passed** (`1,052` Surefire unit/slice/jqwik-property/contract tests + `21` EmbeddedPostgres concurrency/Flyway ITs + `3` Testcontainers PG 16 & Redis 7 ITs; `0` failures, `0` skipped).
- **Code Coverage (`JaCoCo 0.8.16`, 98 classes):** **96.84%** line coverage (`1,897 / 1,959`), **85.60%** branch coverage (`624 / 729`), **97.34%** instruction coverage.
- **Static Security (`SpotBugs 4.10.5.0 + FindSecBugs 1.14.0`):** `0` Priority-1 (High) findings (`61` informational/low/DI notices).
- **Live Load Simulation (`simulator/dispatch_simulator.py`, 100 moving riders, 300 orders over 2 min against Docker Compose Postgres 17 + Redis 7.4):**
  - `300 / 300` (**100.0%**) assigned & delivered in `121.87s` (`2.46 orders/sec`)
  - Avg dispatch latency: `1,226.33 ms` (`P95 = 4,637.06 ms`, `P99 = 7,446.18 ms`)
  - Failed requests: **`0`**, Duplicate assignments: **`0`** (verified in `delivery_offers`), Rider capacity violations: **`0`** (verified in `riders`)
