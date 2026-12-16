package com.example.moviereservation.tickets;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * Result of a successful staff check-in at {@code POST /api/admin/tickets/check-in}.
 */
public record TicketCheckInDto(
        Long ticketId,
        String ticketCode,
        String movieTitle,
        String theaterName,
        OffsetDateTime scheduleStartTime,
        int seatCount,
        List<TicketSeatDto> seats,
        OffsetDateTime checkedInAt,
        Long checkedInBy,
        boolean verifiedBySignature
) {
}
