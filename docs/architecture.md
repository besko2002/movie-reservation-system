# Movie reservation architecture

The application is a **modular monolith**: one Spring Boot application and one
PostgreSQL database, with a React booking frontend. Modules own their entities,
tables, and repositories; cross-module work goes through public services.

## Module boundaries

| Module | Responsibility |
|---|---|
| Users | Accounts, authentication, and current user profiles |
| Movies | Movies, genres, schedules, and showtime pricing |
| Theaters | Cinema halls and their seat grids |
| Seat reservation | Seat availability, timed holds, release, and expiry |
| Tickets | Checkout, verified payment events, cancellation, refunds, and reports |

A schedule links a movie and a theater. A ticket groups the user's held seats for
one schedule. The [module map](../README.md#overview--architecture) and
[endpoint reference](../README.md#endpoints) describe the public interfaces.

## Booking and payment flow

1. The customer selects a schedule and holds available seats for a limited time.
2. Checkout persists the pending ticket, extends its holds to the payment
   deadline, and records the provider attempt before calling Stripe.
3. Stripe Checkout supplies the hosted payment page. A signature-verified
   webhook confirms payment; the browser redirect does not confirm it.
4. Failed or expired checkout releases seats. Cancellation before the configured
   cutoff refunds a paid ticket. Late payments after cancellation are refunded.

Stripe is isolated behind the `PaymentGateway` port. Integration tests use a fake
provider; SDK contract tests send real SDK requests to a local HTTP stub. Neither
requires Stripe credentials or calls Stripe's servers.

## Database guarantees

- Flyway owns schema changes; the migration files are the schema reference.
- The partial unique index in
  [V6](../src/main/resources/db/migration/V6__create_seat_reservations.sql)
  permits only one `HELD` or `CONFIRMED` reservation per schedule and seat,
  preventing concurrent double-booking.
- Showtime overlap is rejected by the application and a PostgreSQL exclusion
  constraint. Seat prices are captured when held; VIP prices belong to schedules.
- Checkout persists retry parameters and uses stable provider idempotency keys.

See the [end-to-end walkthrough](../README.md#booking-flow-end-to-end) and
[payment reliability notes](../README.md) for detailed state transitions and
operational configuration.
