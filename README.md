# Tomato Live — Order Dispatch & Live Tracking Backend

Food delivery dispatch, live SSE tracking, grounded AI support, and signed webhook backend built with **Java 21**, **Spring Boot 3.5.16**, **PostgreSQL 17**, **Redis 7.4 GEO**, **Flyway**, **Spring Security (JWT)**, and **Docker**.

See [ARCHITECTURE.md](ARCHITECTURE.md) for system diagrams, PostgreSQL + Redis data model, concurrency invariants, trade-offs, and verified benchmark results.

---

## Repository Structure

```text
.
├── backend/                  # Spring Boot 3.5 Maven app & container Dockerfile
│   ├── pom.xml
│   ├── mvnw / mvnw.cmd
│   ├── Dockerfile
│   └── src/
│       ├── main/java/com/tomato/delivery/
│       │   ├── auth/         # JWT, BCrypt, RBAC, /api/auth/**, /api/eval/actors
│       │   ├── common/       # SpatialGridSurgeIndex, ResilientCircuitBreaker, RateLimitFilter, GeoUtils
│       │   ├── config/       # Security, Redis, OpenAPI (/docs), Async, SystemHealthIndicator
│       │   ├── dispatch/     # SKIP LOCKED Min-Heap dispatch, RouteBatchOptimizer, recovery sweep
│       │   ├── order/        # Idempotent creation, state machine, payment gating
│       │   ├── payment/      # Raw-body HMAC-SHA256 webhook verification & replay protection
│       │   ├── restaurant/   # Restaurant profiles & coordinates
│       │   ├── rider/        # Redis GEO ingestion, DB fallback/resync, 60s offline sweep
│       │   ├── support/      # Grounded tool-calling AI support (/api/support/ask)
│       │   └── tracking/     # Authorized SSE tracking (/api/orders/:id/track) & live ETA
│       └── test/             # Unit, @WebMvcTest, EmbeddedPostgres & Testcontainers IT tests
├── simulator/                # 100-rider / 300-order moving-rider load & invariant simulator
├── docker-compose.yml        # PostgreSQL 17 + Redis 7.4 + Spring Boot service
├── .env.example              # Environment variable template (zero secrets committed)
├── README.md                 # Setup, contracts, test logins, feature status, AI log
└── ARCHITECTURE.md           # Diagrams, ER data model, concurrency design, trade-offs
```

---

## Quick Start (Local Docker Compose)

```bash
cp .env.example .env
# Edit .env with local passwords/secrets, then:
docker compose up --build -d
```

- **Swagger UI:** `http://localhost:8080/docs`
- **OpenAPI Spec:** `http://localhost:8080/v3/api-docs`
- **Health Check:** `http://localhost:8080/actuator/health` (also `/actuator/health/liveness`)

---

## Local Build & Automated Tests

```bash
cd backend
./mvnw clean verify        # Windows: .\mvnw.cmd clean verify
```

---

## Cloud Deployment (Render Docker Web Service)

1. Push the repository to a **public GitHub repository** (`.env` is gitignored; no secrets in code).
2. Create a **Render Web Service** -> **Docker**, pointing **Dockerfile Path** to `backend/Dockerfile` (Docker Build Context: `backend`).
3. Provision external **PostgreSQL** (e.g., Neon Postgres to avoid 30-day free DB expiry, or Render Postgres) and **Redis** (Render Key Value / Upstash Redis).
4. Set environment variables in the Render dashboard:
   - `SPRING_DATASOURCE_URL` (e.g., `jdbc:postgresql://<host>:5432/<db>?sslmode=require`)
   - `SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`
   - `DB_POOL_MAX_SIZE=10` *(recommended for 512 MB / free DB limits)*
   - `SPRING_DATA_REDIS_HOST`, `SPRING_DATA_REDIS_PORT` *(plus `SPRING_DATA_REDIS_PASSWORD` / `SPRING_DATA_REDIS_SSL_ENABLED=true` if required by Redis host)*
   - `JWT_SECRET` (random 32+ char string)
   - `PAYMENT_WEBHOOK_SECRET` (evaluation webhook signing secret)
   - `EVAL_ACTORS_ENABLED=true` *(during automated evaluation)*
   - `RATE_LIMIT_TRUST_FORWARDED_HEADERS=true` *(required behind Render's reverse proxy)*
   - `SPRING_PROFILES_ACTIVE=prod` *(optional; enforces non-default `JWT_SECRET`)*
5. Set Render Health Check Path to `/actuator/health`.

---

## Required API Contracts & Test Logins

No default admin credentials are hardcoded in migrations or production code (`ADMIN` self-registration returns `403 ADMIN_REGISTRATION_FORBIDDEN`).

### 1. Register & Login Test Actors (`CUSTOMER`, `RESTAURANT`, `RIDER`)

```bash
# Register a customer
curl -X POST http://localhost:8080/api/auth/register \
  -H "Content-Type: application/json" \
  -d '{"email":"cust1@example.com","password":"Password123!","fullName":"Customer One","role":"CUSTOMER","lat":12.9716,"lng":77.5946}'

# Register a restaurant
curl -X POST http://localhost:8080/api/auth/register \
  -H "Content-Type: application/json" \
  -d '{"email":"rest1@example.com","password":"Password123!","fullName":"Owner One","restaurantName":"Spice Hub","role":"RESTAURANT","lat":12.9720,"lng":77.5950}'

# Register a rider
curl -X POST http://localhost:8080/api/auth/register \
  -H "Content-Type: application/json" \
  -d '{"email":"rider1@example.com","password":"Password123!","fullName":"Rider One","role":"RIDER","capacity":2}'

# Login anytime
curl -X POST http://localhost:8080/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"email":"cust1@example.com","password":"Password123!"}'
```

### 2. Automated Evaluation Hook (`EVAL_ACTORS_ENABLED=true`)

```bash
curl -X POST http://localhost:8080/api/eval/actors \
  -H "Content-Type: application/json" \
  -d '{"riders":5,"restaurants":2,"customers":3,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":2}'
# Returns {"riders":[{"id","token","capacity"}], "restaurants":[{"id","token"}], "customers":[{"id","token"}]}
```

### 3. Implemented Endpoints

- `POST /api/auth/register`, `POST /api/auth/login`, `GET /api/auth/me`
- `POST /api/orders` *(supports `Idempotency-Key` header)*, `GET /api/orders/:id`, `POST /api/orders/:id/status`
- `POST /api/riders/:id/location`
- `GET /api/riders/:id/offers`, `POST /api/riders/:id/offers/:offerId/accept`
- `GET /api/orders/:id/track` *(SSE stream; supports `Authorization: Bearer` or `?token=` for `EventSource`)*
- `POST /api/payments/webhook` *(`X-Signature: t=<unix_seconds>,v1=<hex_HMAC_SHA256>` over raw body)*
- `POST /api/support/ask`
- `POST /api/eval/actors` *(env-gated via `EVAL_ACTORS_ENABLED`)*

---

## Feature Status

| Module / Feature | Status | Key Verification |
|---|---|---|
| **M1: Auth & RBAC (JWT + BCrypt + Validation)** | Complete | 4 roles, `ADMIN` signup blocked, RFC 9457 `ProblemDetail` errors |
| **M2: Order State Machine & Idempotency** | Complete | `PLACED -> ACCEPTED -> READY -> PICKED_UP -> DELIVERED` + cancel rules + TX-safe idempotency |
| **M3: Rider Locations & 60s Offline Sweep** | Complete | Redis GEO + ZSET + 45s DB checkpoint + 60s eviction + circuit-breaker PostgreSQL fallback |
| **M4: Async Nearest-Rider Dispatch & Locking** | Complete | `AFTER_COMMIT` wakeup, `SKIP LOCKED` Min-Heap worker, 30s timeout, zero double assignment/capacity overflow |
| **M5: Real-Time SSE Tracking & Dynamic ETA** | Complete | Owner-authorized SSE `/track` with initial snapshot, live rider ETA updates, terminal completion |
| **M6: Signed Payment Webhooks** | Complete | Raw-body constant-time HMAC-SHA256, replay window, idempotent dedupe, underpayment & payment-before-accept guards |
| **M7: Grounded AI Support (`POST /api/support/ask`)** | Complete | Tool-backed snapshot & delay classifier; never fabricates order/rider/ETA state |
| **G1 & G2: Race Tests + Moving-Rider Simulator** | Complete | EmbeddedPostgres + Testcontainers IT suites + Python 100-rider / 300-order simulator (`100%` assigned, `0` dupes) |
| **Bonus: Route Batching, Surge Grid, Rate Limiting** | Complete | $O(1)$ 2-order TSP detour check, $O(1)$ 5-min grid surge index, bounded IP token bucket |

---

## Running the Dispatch Simulator

```bash
export PAYMENT_WEBHOOK_SECRET=<your-webhook-secret>
python simulator/dispatch_simulator.py --base-url http://localhost:8080 --riders 100 --orders 300 --duration-seconds 120 --capacity 2
```

---

## AI Usage Log

- **Planning & Modular Design:** Used AI coding assistant to scaffold the Spring Boot 3.5 modular monolith layout, Flyway SQL schema (`V1` + `V2`), OpenAPI wiring, and Python load simulator.
- **Security & Concurrency Auditing Fixes (Human-Verified via Automated Suites):**
  - Blocked unauthenticated `ADMIN` registration, enforced startup failure on blank or prod-placeholder `JWT_SECRET`, and gated `X-Forwarded-For` behind `RATE_LIMIT_TRUST_FORWARDED_HEADERS`.
  - Fixed PostgreSQL idempotency race (`TransactionTemplate` rollback/replay), aligned global lock order (`orders -> delivery_offers -> riders`) to eliminate accept-vs-cancel deadlocks, added Flyway `V2` partial unique index for post-expiry re-offers, added webhook underpayment rejection, and fixed Redis-fallback multi-instance cache refresh & `/actuator/health` degraded liveness probes.
- **Quality Verification:** Generated and executed **1,076** automated tests (`96.84%` JaCoCo line coverage, `85.60%` branch coverage), PIT mutation analysis, SpotBugs + FindSecBugs scan, and live Docker Compose 300-order simulation.
