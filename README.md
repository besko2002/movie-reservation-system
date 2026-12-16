# Movie Reservation System & CineBook Frontend

[![CI](https://github.com/besko2002/movie-reservation-system/actions/workflows/ci.yml/badge.svg)](https://github.com/besko2002/movie-reservation-system/actions/workflows/ci.yml)

A cinema booking application with a Spring Boot REST API and a React customer booking website
(**CineBook**): browse movies and showtimes, hold seats with a countdown timer, pay through Stripe
Checkout, and cancel with a full refund before the show.

- **CineBook UI**: <http://localhost:5177>
- **Swagger UI**: <http://localhost:8093/swagger-ui.html> (or <http://localhost:8080/swagger-ui.html> in Docker)
- **Actuator Health**: <http://localhost:8093/actuator/health>

| Pick a showtime | Hold seats (timed) |
|---|---|
| ![Showtimes](docs/screenshots/frontend/2-movie-showtimes.png) | ![Seat selection](docs/screenshots/frontend/3-seat-selection.png) |
| **Paid through Stripe** | **My tickets (cancel & refund)** |
| ![Booking confirmed](docs/screenshots/frontend/4-payment-success.png) | ![My tickets](docs/screenshots/frontend/5-my-tickets.png) |

## Overview & architecture

See [architecture notes](docs/architecture.md) for module boundaries, the booking flow, and database guarantees.

**Modular monolith**: one Spring Boot application and one PostgreSQL database, split into modules
that each own their tables, entities and repositories. A module never touches another module's
repository — it calls that module's public service.

```
                ┌──────────────────── client (CineBook / Swagger UI) ────────────────────┐
                │                                                                       │
  users ──── movies ──── theaters ──── seatreservation ──── tickets ────────────► Stripe
    │           │            │               │                  │
    └───────────┴────────────┴─── PostgreSQL (one database, Flyway V1–V14) ──────┘
```

| Module            | Responsibility |
| ----------------- | -------------- |
| `users`           | Register / login / Google SSO / password reset → JWT, roles `ADMIN` / `USER`, seeded admin, public booking policy config, current profile. |
| `movies`          | Movies, genres and schedules (showtimes). `end_time` is computed from the movie duration plus a cleaning buffer; overlapping shows in the same hall are rejected. |
| `theaters`        | Theaters (halls); creating one generates its seat grid (rows × seats per row, `NORMAL` / `VIP`). |
| `seatreservation` | Seat map per showtime, live SSE seat-change stream (`SeatStreamBroker`), timed seat holds, Micrometer metrics, and a scheduled sweeper that releases expired holds. |
| `tickets`         | Multi-phase checkout & cancellation/refund through a `PaymentGateway` port (Stripe calls always run outside DB transactions/locks), signature-verified webhook, server-side ticket filtering, HMAC-SHA256 signed QR passes, atomic staff check-in, admin reports. |
| `security`        | `JwtService`, `JwtAuthenticationFilter`, stateless `SecurityConfig` with CSP & security headers, `BookingRateLimiter`, production-secret startup guard. |
| `common`          | `ApiError`, `PageResponse`, exception types and the global exception handler. |
| `config`          | `OpenApiConfig` (Swagger metadata), `SchedulingConfig`, `SpaWebController`. |

## Tech stack

Java 21 · Spring Boot 3.5.16 (Web, Data JPA, Validation, Security, Actuator, Micrometer) · Maven (wrapper) ·
PostgreSQL 16 · Flyway (V1–V14) · jjwt 0.13 (HS256) · stripe-java 34.2.0 · springdoc-openapi 2.9 (Swagger UI) ·
Server-Sent Events (`SseEmitter`) · HMAC-SHA256 QR passes · JUnit 5 / Mockito / Testcontainers · k6 · Docker & Docker Compose.

## Prerequisites

- **JDK 21** (`java -version` → 21). On macOS: `export JAVA_HOME=$(/usr/libexec/java_home -v 21)`.
- **PostgreSQL 16**, either native or in Docker. Docker Desktop (or another Docker engine)
  is needed only for the Testcontainers tests and optional container builds/runs.
- Optional: the [Stripe CLI](https://docs.stripe.com/stripe-cli) to exercise real payments.
- No local Maven install required; use `./mvnw`.

## Quick start

### Native macOS (no Docker at runtime)

Install JDK 21, PostgreSQL 16, and Node.js. In your local PostgreSQL server,
create a `movie_reservation` database owned by a dedicated application role.
Copy `.env.example` to `.env` and update `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`,
`JWT_SECRET`, and the bootstrap administrator credentials. Leave the Stripe
keys empty for a local run without payments. Before sourcing the file, quote values
that contain spaces, such as `ADMIN_NAME='System Admin'`.

From this repository's root, start the backend:

```bash
set -a
. ./.env
set +a
SERVER_ADDRESS=127.0.0.1 SERVER_PORT=8093 APP_BASE_URL=http://localhost:5177 ./mvnw spring-boot:run
```

In a second terminal, run `cd frontend && npm ci && npm run dev`. Open the
[CineBook UI](http://localhost:5177) or [Swagger UI](http://localhost:8093/swagger-ui.html).

### CineBook customer frontend (`frontend/`)

Built with React 18, TypeScript, Vite, React Router, Vitest, Testing Library, and ESLint.
Runs on port 5177 with Vite proxy forwarding `/api` and `/payment` to `http://localhost:8093`.

#### Screens
1. **Home**: Now showing movie grid, featured hero, day selector, genre filter chips, and search.
2. **Movie & Showtimes**: Detailed synopsis, runtime, genre chips, and showtime slots grouped by cinema hall.
3. **Seat Selection**: Interactive hall seat grid (Standard & VIP seats), live Server-Sent Events (SSE) seat-map updates, real-time hold countdown timer, backend-driven seat limits/currency, and Stripe checkout trigger.
4. **Payment Success**: Webhook-confirmed ticket status polling, cryptographically signed HMAC-SHA256 QR pass, deterministic verification code, and printable cinema pass.
5. **My Tickets**: Server-side filtered tabbed ticket management (`Upcoming`, `Past`, `Cancelled & refunded`), signed QR voucher modal with print support, and automated Stripe refund processing.
6. **Authentication**: Sign in and registration modals/pages with Google Identity Services SSO and email/password.
7. **Password Recovery**: Self-service 30-minute tokenized password reset (`/forgot-password` and `/reset-password`).
8. **Staff Admin Console**: Staff-only administration panel (`/admin`) for movies catalogue, genres classification, halls & seating grids, showtimes with bulk scheduler, business reports (revenue, hall occupancy, tickets ledger), and **Box-Office Check-In Scanner** (`/admin/check-in`).

Screenshots are catalogued under `docs/screenshots/frontend/`:
- `1-home.png`
- `2-movie-showtimes.png`
- `3-seat-selection.png`
- `4-payment-success.png`
- `5-my-tickets.png`
- `6-sign-in.png`
- `7-register.png`
- `8-mobile-375px.png`
- `9-forgot-password.png`
- `10-reset-password.png`
- `11-admin-movies.png`
- `12-admin-showtimes.png`
- `13-admin-reports.png`

#### Accessibility & Contrast
All color combinations strictly comply with WCAG 2.1 AA (≥ 4.5:1 for standard text, ≥ 3:1 for UI boundaries). Faint secondary text is elevated to `#9298ba` (> 5.5:1 on background `#0b0d16`). Seats feature dual sensory indicators (shape/color + diamond `◆`, checkmark `✓`, clock `⏱`, and cross `✕` symbols) with full screen-reader ARIA labeling. Reduced-motion preferences are honored.

#### Design Scope & Limitations
- Strict adherence to the backend API: unsupported mock data (star ratings, trailers, coming soon tab) is intentionally omitted. Digital passes use real server-signed HMAC-SHA256 QR payloads verified at `/api/admin/tickets/check-in`.
- Stripe test mode operates with test card `4242 4242 4242 4242`.

### Docker alternatives

Copy the example environment first (optional for local runs — every value has a sane default):

```bash
cp .env.example .env    # then edit secrets; .env is git-ignored
```

### (a) Database in Docker, application from Maven

```bash
docker compose up -d                                   # starts only PostgreSQL (host port 5434)
JAVA_HOME=$(/usr/libexec/java_home -v 21) ./mvnw spring-boot:run
```

- API: <http://localhost:8080>
- Swagger UI: <http://localhost:8080/swagger-ui.html> · OpenAPI JSON: `/v3/api-docs`
- Health: <http://localhost:8080/actuator/health>

Flyway migrations `V1`–`V14` run at startup and the admin user is seeded if missing. `V10`
adds a PostgreSQL exclusion constraint for non-overlapping showtimes, `V13` adds persisted checkout
attempts, and `V14` adds unique ticket codes and staff check-in audit columns.

### (b) Everything in Docker

```bash
docker compose --profile app up -d --build --wait      # PostgreSQL + the API image
curl -s localhost:8080/actuator/health                 # {"status":"UP"}
docker compose --profile app down                      # stop (named volume is kept)
```

The `app` service sits behind the `app` compose profile on purpose, so a plain
`docker compose up -d` still starts **only** PostgreSQL. Inside the compose network the app talks to
`postgres:5432`; `5434` is only the host-side mapping for local runs.

Build the image on its own with:

```bash
docker build -t movie-reservation-system:local .
```

Multi-stage: `maven:3.9.11-eclipse-temurin-21` builds the fat jar with `./mvnw -DskipTests package`,
`eclipse-temurin:21-jre` runs it as the non-root user `app`, exposes `8080` and has a
`HEALTHCHECK` that curls `/actuator/health`.

## Configuration

Every setting is an environment variable (`src/main/resources/application.yml` holds the defaults).

| Variable | Default | Meaning |
| -------- | ------- | ------- |
| `DB_URL` | `jdbc:postgresql://localhost:5434/movie_reservation` | JDBC URL. In compose the `app` service overrides it with `jdbc:postgresql://postgres:5432/movie_reservation`. |
| `DB_USERNAME` | `movie` | Database user. |
| `DB_PASSWORD` | `movie` | Database password. |
| `JWT_SECRET` | dev-only placeholder (≥ 32 bytes) | HS256 signing key. Must be at least 32 bytes or the app refuses to start. **Always override outside development.** |
| `JWT_EXPIRATION` | `3600000` | Access-token lifetime in milliseconds (1 hour). |
| `AUTH_LOGIN_FAILURES` | `5` | Failed logins per IP/email per window; an IP-wide ceiling is also applied. |
| `AUTH_REGISTRATIONS_PER_IP` | `120` | Registration attempts per remote IP per window. |
| `AUTH_RATE_WINDOW_SECONDS` | `60` | Per-instance auth and booking limiter window; use a shared edge limiter for multiple replicas. |
| `BOOKING_SEAT_HOLDS_PER_USER` | `30` | Maximum `POST /api/seat-reservations` calls per authenticated user per window. |
| `BOOKING_SEAT_HOLDS_PER_IP` | `300` | Maximum `POST /api/seat-reservations` calls per remote IP per window. |
| `BOOKING_CHECKOUTS_PER_USER` | `20` | Maximum `POST /api/tickets` calls per authenticated user per window. |
| `BOOKING_CHECKOUTS_PER_IP` | `300` | Maximum `POST /api/tickets` calls per remote IP per window. |
| `ADMIN_EMAIL` | `admin@cinema.local` | Seeded administrator's email (created at startup when absent). |
| `ADMIN_PASSWORD` | `Admin@12345` | Seeded administrator's password. |
| `ADMIN_NAME` | `System Admin` | Seeded administrator's display name. |
| `STRIPE_SECRET_KEY` | *(empty)* | Stripe API key (`sk_test_...`). Empty ⇒ payments disabled: endpoints that need a provider answer `503`. |
| `STRIPE_WEBHOOK_SECRET` | *(empty)* | Webhook signing secret (`whsec_…`); the raw body is verified with HMAC-SHA256. |
| `STRIPE_CURRENCY` | `usd` | ISO 4217 currency of every Checkout Session and refund. |
| `TICKET_CANCELLATION_CUTOFF_HOURS` | `2` | A PAID ticket can be cancelled (full refund) only until this many hours before the showtime. |
| `TICKET_CHECKOUT_MINUTES` | `35` | Payment window: both the Checkout Session's `expires_at` and the extended seat-hold expiry. Stripe accepts 30–1440; outside that range the app fails to start. |
| `TICKET_PASS_SECRET` | *(empty)* | Optional dedicated HMAC-SHA256 signing secret for QR passes; when blank, derives a domain-separated key from `JWT_SECRET`. |
| `SSE_TIMEOUT_MS` | `300000` | Timeout in milliseconds for live seat-map SSE connections. |
| `SSE_HEARTBEAT_MS` | `25000` | Interval in milliseconds for SSE keep-alive heartbeat comments. |
| `SCHEDULE_BUFFER_MINUTES` | `15` | Cleaning time added after the movie duration when computing a schedule's `end_time`. |
| `SCHEDULE_ZONE` | `UTC` | Cinema time zone (IANA, e.g. `Africa/Cairo`). The admin panel enters and lists showtimes in this zone, the starting catalogue is planned in it, and it interprets `GET /api/schedules?date=yyyy-MM-dd`. |
| `RESERVATION_HOLD_MINUTES` | `10` | How long a seat hold stays valid. |
| `RESERVATION_MAX_SEATS` | `10` | Maximum seats per hold request. |
| `RESERVATION_MAX_SEATS_PER_USER` | `8` | Maximum active seats (held or paid) one user may occupy in one schedule. |
| `RESERVATION_SWEEP_MS` | `60000` | Interval of the expired-hold sweeper, in milliseconds. |
| `APP_BASE_URL` | `http://localhost:8080` | Absolute base URL used to build Stripe success/cancel return URLs. |
| `GOOGLE_CLIENT_ID` | *(empty)* | Google OAuth Web Client ID for Google Identity Services token verification. |
| `RESEND_API_KEY` | *(empty)* | Resend HTTPS API key for sending password reset emails. |
| `MAIL_FROM` | `noreply@cinebook.local` | Sender address for outgoing emails (e.g. `CineBook <boxoffice@example.com>`). |

Copy `.env.example` to `.env` (which is git-ignored) and populate secrets before starting the server.

For deployment, activate `SPRING_PROFILES_ACTIVE=prod`, supply strong `JWT_SECRET`,
`ADMIN_PASSWORD` and `DB_PASSWORD`, and terminate HTTPS before the API. The `prod` profile
rejects published secrets and disables Swagger/OpenAPI. The compose defaults are **local-demo only**.
Postgres binds to `127.0.0.1:5434` rather than the public interface.

### Seeded admin — change it

On every startup the application creates the administrator if that email is not present yet:

```
email:    admin@cinema.local
password: Admin@12345
```

> **Warning:** these are development credentials. Set `ADMIN_EMAIL` / `ADMIN_PASSWORD` (and a real
> `JWT_SECRET`) before exposing the API anywhere — and change the password of any admin that was
> already seeded with the default. Production deployments should also set
> `SPRING_PROFILES_ACTIVE=prod`: the application then refuses to start while either published
> default is still in use.

## Endpoints

`public` = no token · `USER` = any valid bearer token · `ADMIN` = token of a user with role `ADMIN`.

### Authentication & users (`users`)

| Method & path | Auth | Description |
| ------------- | ---- | ----------- |
| `GET /api/auth/config` | public | Public auth capabilities (`googleClientId`, `passwordResetEnabled`) plus booking policy (`maxSeatsPerUser`, `cancellationCutoffHours`, `currency`, `holdDurationMinutes`). |
| `POST /api/auth/register` | public | Create an account (role `USER`) and return a token. |
| `POST /api/auth/login` | public | Exchange email + password for an access token. |
| `POST /api/auth/google` | public | Exchange a verified Google Identity Services ID token for a session token. |
| `POST /api/auth/forgot-password` | public | Dispatch a 30-minute one-time password reset link (anti-enumeration response). |
| `POST /api/auth/reset-password` | public | Complete password recovery with a one-time reset token. |
| `POST /api/auth/logout` | USER | Revoke all issued JWTs for this account; sign in again for a new token. |
| `GET /api/users/me` | USER | Profile of the token owner. |

### Movies (`movies`)

| Method & path | Auth | Description |
| ------------- | ---- | ----------- |
| `GET /api/movies?genre=&title=&page=&size=&sort=` | public | Paged movie list with filters. |
| `GET /api/movies/{id}` | public | One movie including its genres. |
| `POST /api/movies` | ADMIN | Create a movie. |
| `PUT /api/movies/{id}` | ADMIN | Replace a movie (genre set included). |
| `DELETE /api/movies/{id}` | ADMIN | Delete a movie. |

### Genres (`movies`)

| Method & path | Auth | Description |
| ------------- | ---- | ----------- |
| `GET /api/genres` | public | All genres, sorted by name. |
| `GET /api/genres/{id}` | public | One genre. |
| `POST /api/genres` | ADMIN | Create a genre. |
| `PUT /api/genres/{id}` | ADMIN | Rename a genre. |
| `DELETE /api/genres/{id}` | ADMIN | Delete a genre. |

### Schedules / showtimes (`movies`)

| Method & path | Auth | Description |
| ------------- | ---- | ----------- |
| `GET /api/schedules?movieId=&theaterId=&date=&from=&to=&page=&size=&sort=` | public | Paged showtimes; `date` is a local date in `SCHEDULE_ZONE`, `from`/`to` are ISO-8601 instants compared as `[from, to)`. |
| `GET /api/schedules/settings` | public | `{zone, bufferMinutes}`: the cinema time zone (`SCHEDULE_ZONE`) and cleaning buffer the admin UI plans in |
| `GET /api/schedules/{id}` | public | One showtime with movie, theater and prices. |
| `POST /api/schedules` | ADMIN | Create a showtime (`endTime` computed, overlaps rejected). |
| `PUT /api/schedules/{id}` | ADMIN | Replace a showtime (overlap check runs again). |
| `DELETE /api/schedules/{id}` | ADMIN | Delete a showtime. |

### Theaters (`theaters`)

| Method & path | Auth | Description |
| ------------- | ---- | ----------- |
| `GET /api/theaters?page=&size=&sort=` | public | Paged theater list. |
| `GET /api/theaters/{id}` | public | One theater including seat counts. |
| `GET /api/theaters/{id}/seats` | public | Seat grid, ordered by row label then seat number. |
| `POST /api/theaters` | ADMIN | Create a theater and generate its seats. |
| `PUT /api/theaters/{id}` | ADMIN | Replace a theater; seats are regenerated only when the grid changes. |
| `DELETE /api/theaters/{id}` | ADMIN | Delete a theater and its seats. |

### Seat reservations (`seatreservation`)

| Method & path | Auth | Description |
| ------------- | ---- | ----------- |
| `GET /api/schedules/{scheduleId}/seats` | public | Seat map with per-seat price and status `AVAILABLE` / `HELD` / `BOOKED`. |
| `GET /api/schedules/{scheduleId}/seats/stream` | public | Live Server-Sent Events (`text/event-stream`) feed publishing post-commit `seat-change` events whenever seats are held, released, booked, expired, or cancelled. |
| `POST /api/seat-reservations` | USER | Hold seats `{scheduleId, seatIds[]}` for `RESERVATION_HOLD_MINUTES` (rate-limited per user and IP). |
| `GET /api/seat-reservations/me` | USER | The caller's reservations that still occupy a seat. |
| `DELETE /api/seat-reservations/{id}` | USER | Release one of your own holds (an ADMIN may release any). |

### Tickets & payments (`tickets`)

| Method & path | Auth | Description |
| ------------- | ---- | ----------- |
| `POST /api/tickets` | USER | Checkout `{scheduleId}` → `PENDING_PAYMENT` ticket + Stripe `checkoutUrl`. Idempotent per (user, schedule), including simultaneous requests: `201` when created, `200` when an existing pending ticket is returned; `409` after the showtime starts; `429` if rate-limited; `503` when Stripe is not configured. |
| `GET /api/tickets/me?filter=&page=&size=` | USER | Server-side filtered, paginated tickets, newest first (`filter`: `ALL`, `UPCOMING`, `PAST`, `CANCELLED`; default `ALL`, size default 20, max 100). |
| `GET /api/tickets/{id}` | USER | One ticket (your own; an ADMIN may read any). |
| `GET /api/tickets/{id}/pass` | USER | Cryptographically signed HMAC-SHA256 QR pass (`v1.<ticketId>.<ticketCode>.<hmac>`), deterministic verification code, and pass metadata for a `PAID` ticket. |
| `DELETE /api/tickets/{id}` | USER | Cancel a ticket; a pending one expires its Stripe page post-commit, a PAID one is refunded outside DB locks if the cutoff has not passed. A payment that still lands after cancellation is refunded by the webhook. |
| `POST /api/payments/stripe/webhook` | Stripe signature | Webhook deliveries; public route, authenticated by the `Stripe-Signature` header. |
| `GET /payment/success`, `/payment/cancel` | public | Non-sensitive browser return pages; the verified webhook, not the redirect, confirms payment. |

### Admin reports & check-in (`tickets`)

| Method & path | Auth | Description |
| ------------- | ---- | ----------- |
| `POST /api/admin/tickets/check-in` | ADMIN | Verify a signed QR payload (`qrPayload`) in constant time or look up a manual `ticketCode`, validate `PAID` status, and atomically record check-in (`409` on replay/unpaid/cancelled). |
| `GET /api/admin/tickets?status=&scheduleId=&userId=&page=&size=` | ADMIN | Every ticket, newest first. |
| `GET /api/admin/reports/revenue?from=&to=` | ADMIN | Gross captures by payment time, refund deltas by refund time, net = gross − refunds. Multiple currencies in one window are rejected rather than summed. |
| `GET /api/admin/reports/occupancy/{scheduleId}` | ADMIN | How full one showtime is. |

### Operations

| Method & path | Auth | Description |
| ------------- | ---- | ----------- |
| `GET /actuator/health` | public | Liveness/readiness (`{"status":"UP"}`); used by the container `HEALTHCHECK`. |
| `GET /actuator/metrics` | ADMIN | Micrometer metrics registry (`cinema.seat.holds`, `cinema.seat.conflicts`, `cinema.seat.hold.duration`, `cinema.tickets.paid`, `cinema.tickets.checked_in`, `cinema.tickets.refunded`, `cinema.tickets.checkout.duration`). |
| `GET /swagger-ui.html` | public in development | Swagger UI (disabled with the `prod` profile). |
| `GET /v3/api-docs` | public in development | OpenAPI 3 document (disabled with the `prod` profile). |

## Booking flow, end to end

All examples assume `BASE=http://localhost:8080`.

**1 — Register (or log in).**

```bash
BASE=http://localhost:8080

curl -s -X POST "$BASE/api/auth/register" \
  -H 'Content-Type: application/json' \
  -d '{"name":"Ada Lovelace","email":"ada@example.com","password":"Str0ng@Pass1"}'

TOKEN=$(curl -s -X POST "$BASE/api/auth/login" \
  -H 'Content-Type: application/json' \
  -d '{"email":"ada@example.com","password":"Str0ng@Pass1"}' \
  | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')
```

The admin token comes from the same endpoint:

```bash
ADMIN_TOKEN=$(curl -s -X POST "$BASE/api/auth/login" \
  -H 'Content-Type: application/json' \
  -d '{"email":"admin@cinema.local","password":"Admin@12345"}' \
  | sed -n 's/.*"accessToken":"\([^"]*\)".*/\1/p')
```

**2 — Find a showtime and its free seats.** (An admin creates the catalogue first: theater → movie →
schedule.)

```bash
curl -s "$BASE/api/schedules?page=0&size=5"
curl -s "$BASE/api/schedules/1/seats"     # seatId, rowLabel, seatNumber, type, price, status
```

**3 — Hold the seats** (`HELD` for `RESERVATION_HOLD_MINUTES`, 10 by default):

```bash
curl -s -X POST "$BASE/api/seat-reservations" \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"scheduleId":1,"seatIds":[12,13]}'
# → {"reservationIds":[...],"scheduleId":1,"seats":[...],"totalPrice":...,"expiresAt":"..."}
```

**4 — Checkout**: turns every seat you hold in that schedule into a `PENDING_PAYMENT` ticket and
returns the hosted Stripe payment page. The holds are extended to the payment deadline, so the
sweeper cannot free the seats while the buyer is paying.

```bash
curl -s -X POST "$BASE/api/tickets" \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"scheduleId":1}'
# → {"ticketId":7,"status":"PENDING_PAYMENT","totalPrice":25.00,"currency":"usd",
#    "checkoutUrl":"https://checkout.stripe.com/c/pay/cs_test_…","expiresAt":"…"}
```

Without `STRIPE_SECRET_KEY` this answers `503` with an `ApiError` — everything up to step 3 still
works.

**5 — Pay; Stripe calls the webhook.** Open `checkoutUrl`, pay with the test card
`4242 4242 4242 4242`. Stripe then POSTs `checkout.session.completed` to:

```bash
# Stripe (or the Stripe CLI) sends this; the signature header is what authenticates it.
curl -s -X POST "$BASE/api/payments/stripe/webhook" \
  -H 'Content-Type: application/json' \
  -H 'Stripe-Signature: t=1700000000,v1=<hmac-sha256-of-"t.payload"-with-STRIPE_WEBHOOK_SECRET>' \
  --data-binary '{"id":"evt_1","type":"checkout.session.completed","data":{"object":{"id":"cs_test_123","object":"checkout.session","client_reference_id":"7","payment_status":"paid","payment_intent":"pi_123","amount_total":2500,"currency":"usd"}}}'
```

A verified `checkout.session.completed` marks the ticket **PAID** and its reservations `CONFIRMED`
only when `payment_status` is `paid` and the event's amount and currency match the ticket; it also
fills a missing session reference but never overwrites an existing one. A failed or expired session
cancels the ticket and releases the seats. If a payment still arrives for an already cancelled or
expired ticket, or for the wrong amount, the webhook refunds it instead of keeping the money. An
invalid signature is rejected with `400` and changes nothing.

**6 — Check the result, cancel if needed.**

```bash
curl -s "$BASE/api/tickets/me" -H "Authorization: Bearer $TOKEN"            # status PAID
curl -s -X DELETE "$BASE/api/tickets/7" -H "Authorization: Bearer $TOKEN"   # full refund + seats released
```

If nothing is paid before the deadline, the expiry sweeper releases the holds and the seats become
available again.

## Payment & refund transaction boundaries

No external Stripe network call ever executes inside a `@Transactional` boundary or while holding a
`PESSIMISTIC_WRITE` row lock:

- **Checkout (`POST /api/tickets`)**: Phase 1 commits the ticket, extended seat holds, and a
  persisted checkout attempt before calling Stripe. Phase 2 creates/retrieves the hosted session
  outside any transaction with the persisted idempotency key. Phase 3 records the session only
  while the ticket is still `PENDING_PAYMENT`.
- **Cancellation & refunds (`DELETE /api/tickets/{id}`)**: For pending tickets, Phase 1 cancels the
  ticket and releases seats, and Phase 2 expires the hosted Stripe session post-commit. For paid
  tickets, Phase 1 validates ownership, cutoff, and remaining refundable amount under a short row
  lock; Phase 2 calls `paymentGateway.refund(...)` with a stable idempotency key outside any DB
  transaction/lock; Phase 3 re-locks the row, records the refund ledger entry, marks the ticket
  `REFUNDED`, and releases its seats.
- **Compensating webhook refunds**: Late payments for cancelled/expired tickets, mismatched
  amounts, or lost seat holds follow the same 3-phase `TransactionTemplate` split so slow Stripe
  refund API calls never hold PostgreSQL connections or row locks.

## Observability & concurrency benchmarks

### Micrometer metrics & Prometheus

Domain metrics are instrumented via Micrometer (`cinema.seat.holds`, `cinema.seat.conflicts`,
`cinema.seat.hold.duration`, `cinema.tickets.paid`, `cinema.tickets.checked_in`,
`cinema.tickets.refunded`, `cinema.tickets.checkout.duration`) and exposed at `/actuator/metrics`
for authenticated `ADMIN` callers. To export Prometheus text format in production, add
`io.micrometer:micrometer-registry-prometheus` and configure Prometheus with a bearer token against
`/actuator/prometheus`:

```yaml
scrape_configs:
  - job_name: 'movie-reservation-system'
    metrics_path: '/actuator/prometheus'
    bearer_token_file: '/etc/prometheus/admin-jwt.token'
    static_configs:
      - targets: ['movie-reservation-system:8080']
```

### Reproducible 200-VU seat-race benchmark (`k6`)

Verify zero double-bookings and measure p95/p99 latency under 200 simultaneous virtual users racing
for the exact same seat:

```bash
# Start the API with local benchmark IP ceilings
AUTH_REGISTRATIONS_PER_IP=500 BOOKING_SEAT_HOLDS_PER_IP=500 ./mvnw spring-boot:run

# Run the 200-VU concurrency race
k6 run benchmarks/k6/seat-race.js
```

The benchmark asserts `race_winners == 1`, `unexpected_statuses == 0`, `p(95) < 500ms`,
`p(99) < 1000ms`, and confirms via `/api/admin/reports/occupancy/{scheduleId}` that exactly one
seat is held.

## How double booking is prevented

Two layers, and the decisive one is in the database:

1. **Partial unique index** (`V6__create_seat_reservations.sql`):

   ```sql
   CREATE UNIQUE INDEX ux_active_seat_per_schedule
       ON seat_reservations (schedule_id, seat_id)
       WHERE status IN ('HELD', 'CONFIRMED');
   ```

   Only *active* rows take part in the uniqueness scope, so a `RELEASED` (expired or cancelled) hold
   never blocks a later booking of the same seat, while two concurrent attempts to hold seat *S* of
   showtime *X* can never both exist.

2. **One transaction per hold request.** The hold runs inside a single transaction that checks
   the requested seats and inserts their reservations; if another request wins the same-seat race,
   the index raises a constraint violation, translated into `409 Conflict`, and the whole hold
   rolls back. A transaction-scoped PostgreSQL advisory lock on (user, schedule) also serializes
   the active-seat count before inserting, so parallel requests for different seats cannot exceed
   the per-user seat limit. Concurrency tests cover both cases.

## Stripe setup (test mode)

1. Create a Stripe account and copy the **test** secret key (`sk_test_...`) from the dashboard.
2. Start the webhook listener — it prints the signing secret (`whsec_…`):

   ```bash
   stripe login
   stripe listen --forward-to localhost:8080/api/payments/stripe/webhook
   ```

3. Put both values into `.env` and restart the app:

   ```dotenv
   STRIPE_SECRET_KEY=sk_test_...
   STRIPE_WEBHOOK_SECRET=whsec_...
   STRIPE_CURRENCY=usd
   ```

4. Check out a ticket (step 4 above), pay on the returned `checkoutUrl` with test card
   `4242 4242 4242 4242`, any future expiry and any CVC. The CLI forwards the event and the ticket
   flips to `PAID`.

Leaving both variables empty is a supported mode: the app starts, `DisabledPaymentGateway` is used,
and the endpoints that need a provider answer `503` instead of failing with a `500`.

## Running the tests

```bash
JAVA_HOME=$(/usr/libexec/java_home -v 21) ./mvnw clean verify
```

Unit tests plus `@SpringBootTest` integration tests that start a **real PostgreSQL 16 via
Testcontainers** — Docker must be running. Without Docker, run the same suite against throwaway
databases on a PostgreSQL server. Set `MOVIE_TEST_DB_URL` to a maintenance database
such as `jdbc:postgresql://127.0.0.1:5432/postgres`. Set `MOVIE_TEST_DB_USERNAME`
and `MOVIE_TEST_DB_PASSWORD` to credentials for a dedicated test role with
`CREATEDB`, then run `./mvnw clean verify`. Tests create and clean up their own
databases. Tests never call Stripe servers: payment integration tests use the
`PaymentGateway` port with a fake provider, while `StripePaymentGatewayContractTest`
exercises stripe-java 34.2.0 against a local HTTP stub to check SDK request and response
compatibility. The suite covers the late-payment
refund, concurrent checkout, unpaid and async payment events, amount and session mismatches, partial
refunds, the per-user seat cap and the production-secret guard.

## Project structure

```
movie-reservation-system/
├── Dockerfile                  # multi-stage build (Maven+JDK 21 → JRE 21, non-root, healthcheck)
├── .dockerignore
├── docker-compose.yml          # postgres (always) + app (profile "app")
├── .env.example                # every environment variable with a safe placeholder
├── benchmarks/k6/seat-race.js  # reproducible 200-VU concurrent seat-race k6 benchmark
├── docs/architecture.md        # module boundaries, booking flow, and database guarantees
├── frontend/                   # React 18 + TypeScript + Vite + Vitest customer & admin SPA
├── README.md
├── mvnw, mvnw.cmd, .mvn/       # Maven wrapper
├── pom.xml
└── src
    ├── main
    │   ├── java/com/example/moviereservation
    │   │   ├── MovieReservationSystemApplication.java
    │   │   ├── common/             # ApiError, PageResponse, exceptions, global handler
    │   │   ├── config/             # OpenApiConfig, SchedulingConfig, SpaWebController
    │   │   ├── movies/             # movies, genres, schedules
    │   │   ├── seatreservation/    # seat map, live SSE broker, holds, expiry sweeper
    │   │   ├── security/           # JwtService, SecurityConfig + CSP, BookingRateLimiter
    │   │   ├── theaters/           # theaters + seat generation
    │   │   ├── tickets/            # checkout, Stripe gateway, webhook, refunds, QR passes, check-in, reports
    │   │   └── users/              # register/login/Google/reset, public policy config, admin seeding
    │   └── resources
    │       ├── application.yml
    │       └── db/migration/       # V1__baseline … V14__ticket_check_in
    └── test/java/com/example/moviereservation
        ├── TestcontainersConfiguration.java   # shared PostgreSQL 16 container
        ├── ApiDocsTest.java, ApplicationContextAndFlywayTest.java
        └── common/ movies/ seatreservation/ security/ theaters/ tickets/ users/
```

## License

MIT License — see [LICENSE](LICENSE).

### Stripe staging checklist

Run the staging override on a separate host or Docker context with a fresh
PostgreSQL volume. Supply a private env file with `DB_PASSWORD`, `JWT_SECRET`,
`ADMIN_EMAIL`, `ADMIN_PASSWORD`, the public HTTPS `APP_BASE_URL`, a Stripe
**test-mode** secret key, and the matching staging webhook signing secret.
Publish HTTPS through a reverse proxy to the app's loopback port (18093 by
default). Set `TRUSTED_PROXIES` to the exact proxy peer address regex and
overwrite forwarded headers at the proxy. Postgres is reachable only on the Compose network.

```sh
docker compose --env-file .env.staging -f docker-compose.yml \
  -f docker-compose.staging.yml --profile app up -d --build --wait
```

Register the Stripe test endpoint at `/api/payments/stripe/webhook`. Verify an
approved checkout becomes paid after the signed event, a repeat event leaves one
payment, an expired checkout releases its seats, and an eligible cancellation
creates one refund in Stripe. Check the database state and Stripe dashboard for
each case before switching to a separate live configuration.

### Render portfolio deployment

Create a Docker web service with the root directory left blank,
Dockerfile path `Dockerfile`, port `8080`, and health check
`/actuator/health`. Provide the JDBC `DB_URL`, `DB_USERNAME`, `DB_PASSWORD`,
`JWT_SECRET` and unique `ADMIN_EMAIL` and `ADMIN_PASSWORD` in the Render
environment. Use `SPRING_PROFILES_ACTIVE=prod` for a catalogue demo. For
test-mode checkout, set `SPRING_PROFILES_ACTIVE=prod,staging`, provide the Stripe
test key and webhook secret, and use the generated Render HTTPS URL when
registering the webhook at `/api/payments/stripe/webhook`. The app uses that
Render URL for payment returns unless you set `APP_BASE_URL`.
