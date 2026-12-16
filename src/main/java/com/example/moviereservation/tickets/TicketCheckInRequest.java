package com.example.moviereservation.tickets;

/**
 * Staff check-in payload for {@code POST /api/admin/tickets/check-in}. Callers supply either the
 * cryptographically signed {@code qrPayload} ({@code v1.<ticketId>.<ticketCode>.<hmac>}) or a
 * manual {@code ticketCode} ({@code CB-...}).
 */
public record TicketCheckInRequest(
        String qrPayload,
        String ticketCode
) {
}
