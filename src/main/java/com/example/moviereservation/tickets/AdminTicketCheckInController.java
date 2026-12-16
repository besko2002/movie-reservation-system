package com.example.moviereservation.tickets;

import com.example.moviereservation.common.ApiError;
import com.example.moviereservation.security.AuthenticatedUser;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Staff box-office check-in endpoint for verifying signed QR passes or ticket codes.
 */
@RestController
@RequestMapping("/api/admin/tickets")
@Tag(name = "Admin check-in", description = "Cryptographic QR pass verification and staff ticket check-in (ADMIN)")
public class AdminTicketCheckInController {

    private final TicketService ticketService;

    public AdminTicketCheckInController(TicketService ticketService) {
        this.ticketService = ticketService;
    }

    @PostMapping("/check-in")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Verify and check in a PAID ticket by signed QR payload or ticket code (ADMIN)",
            description = "Validates the HMAC-SHA256 signature in constant time when qrPayload is supplied, "
                    + "verifies the ticket is PAID and not previously checked in, and atomically records "
                    + "checked_in_at and checked_in_by under a row lock. Replay attempts answer 409 Conflict.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Ticket verified and checked in"),
            @ApiResponse(responseCode = "400", description = "Missing payload/code or invalid/tampered QR signature",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @ApiResponse(responseCode = "401", description = "Missing or invalid token",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @ApiResponse(responseCode = "403", description = "Caller is not an ADMIN",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @ApiResponse(responseCode = "404", description = "Ticket not found",
                    content = @Content(schema = @Schema(implementation = ApiError.class))),
            @ApiResponse(responseCode = "409", description = "Ticket is not PAID or was already checked in",
                    content = @Content(schema = @Schema(implementation = ApiError.class)))
    })
    public TicketCheckInDto checkIn(@AuthenticationPrincipal AuthenticatedUser principal,
                                    @RequestBody(required = false) TicketCheckInRequest request) {
        return ticketService.checkInTicket(request, principal.id());
    }
}
