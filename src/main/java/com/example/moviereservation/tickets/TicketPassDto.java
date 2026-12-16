package com.example.moviereservation.tickets;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

/**
 * Signed digital pass for a PAID ticket, returned by {@code GET /api/tickets/{id}/pass}.
 */
public record TicketPassDto(
        Long ticketId,
        String ticketCode,
        String verificationCode,
        String qrPayload,
        String movieTitle,
        String theaterName,
        OffsetDateTime scheduleStartTime,
        TicketStatus status,
        BigDecimal totalPrice,
        String currency,
        List<TicketSeatDto> seats,
        OffsetDateTime paidAt,
        OffsetDateTime checkedInAt
) {
}
