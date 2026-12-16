package com.example.moviereservation.seatreservation;

import java.time.Instant;
import java.util.List;

/**
 * Post-commit seat-map notification sent over Server-Sent Events ({@code seat-change}) whenever
 * one or more seats of a schedule transition between {@code AVAILABLE}, {@code HELD}, and
 * {@code BOOKED}.
 *
 * @param scheduleId showtime whose seat map changed
 * @param type       event kind ({@code SEATS_HELD}, {@code SEATS_RELEASED}, {@code SEATS_BOOKED},
 *                   {@code HOLDS_EXPIRED}, {@code PAYMENT_CONFIRMED}, {@code TICKET_CANCELLED},
 *                   {@code TICKET_REFUNDED})
 * @param seatIds    affected seat ids (may be empty for schedule-level refreshes)
 * @param occurredAt UTC instant when the event was published
 */
public record SeatChangeEvent(
        Long scheduleId,
        String type,
        List<Long> seatIds,
        Instant occurredAt
) {
}
