package com.example.moviereservation.tickets;

/**
 * Lifecycle of one persisted provider checkout attempt.
 *
 * <p>The request payload and idempotency key are written before the provider is called, so a
 * timeout, a lost response or a retry can reuse exactly the same parameters instead of opening a
 * second payable page.
 */
enum CheckoutAttemptStatus {
    /** Written before the provider call; a retry may still complete it. */
    PENDING,
    /** Provider session id is stored on the attempt and on the ticket. */
    SUCCEEDED,
    /** The ticket changed state while the provider call was in flight. */
    ABANDONED
}
