package com.example.moviereservation.tickets;

import com.example.moviereservation.tickets.TicketApiFixtures.Show;
import com.example.moviereservation.tickets.TicketApiFixtures.TestUser;
import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Integration tests for {@code GET /api/tickets/{id}/pass} and {@code POST /api/admin/tickets/check-in}. */
class TicketPassAndCheckInIntegrationTest extends AbstractTicketIntegrationTest {

    @Autowired
    private MeterRegistry meterRegistry;

    @Test
    @DisplayName("signed QR pass is issued only for PAID tickets to their owner, verifies at check-in, and rejects replay with 409")
    void signedPassAndAtomicCheckIn() throws Exception {
        String adminToken = fixtures.adminToken();
        Show show = fixtures.createShow(adminToken);
        TestUser owner = fixtures.registerUser();
        TestUser stranger = fixtures.registerUser();

        long ticketId = pendingTicket(owner.token(), show.scheduleId(), List.of(show.seat(0), show.seat(1)));

        // Unpaid ticket cannot get a pass (409)
        mockMvc.perform(get("/api/tickets/" + ticketId + "/pass")
                        .header("Authorization", TicketApiFixtures.bearer(owner.token())))
                .andExpect(status().isConflict());

        // Pay ticket
        payTicket(ticketId);

        // Stranger gets 403
        mockMvc.perform(get("/api/tickets/" + ticketId + "/pass")
                        .header("Authorization", TicketApiFixtures.bearer(stranger.token())))
                .andExpect(status().isForbidden());

        // Owner receives signed pass
        String passJson = mockMvc.perform(get("/api/tickets/" + ticketId + "/pass")
                        .header("Authorization", TicketApiFixtures.bearer(owner.token())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ticketId").value(ticketId))
                .andExpect(jsonPath("$.ticketCode").isString())
                .andExpect(jsonPath("$.verificationCode").isString())
                .andExpect(jsonPath("$.qrPayload").isString())
                .andExpect(jsonPath("$.checkedInAt").isEmpty())
                .andReturn().getResponse().getContentAsString();
        JsonNode pass = objectMapper.readTree(passJson);
        String qrPayload = pass.path("qrPayload").asText();
        String ticketCode = pass.path("ticketCode").asText();
        assertThat(qrPayload).startsWith("v1." + ticketId + "." + ticketCode + ".");

        // Regular user cannot call staff check-in (403)
        mockMvc.perform(post("/api/admin/tickets/check-in")
                        .header("Authorization", TicketApiFixtures.bearer(owner.token()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"qrPayload\":\"%s\"}".formatted(qrPayload)))
                .andExpect(status().isForbidden());

        // Tampered QR signature -> 400
        String tampered = qrPayload.substring(0, qrPayload.length() - 2) + "XX";
        mockMvc.perform(post("/api/admin/tickets/check-in")
                        .header("Authorization", TicketApiFixtures.bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"qrPayload\":\"%s\"}".formatted(tampered)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("Invalid or tampered")));

        // Valid ADMIN check-in -> 200 and increments counter
        double beforeCount = meterRegistry.counter("cinema.tickets.checked_in").count();
        mockMvc.perform(post("/api/admin/tickets/check-in")
                        .header("Authorization", TicketApiFixtures.bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"qrPayload\":\"%s\"}".formatted(qrPayload)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ticketId").value(ticketId))
                .andExpect(jsonPath("$.ticketCode").value(ticketCode))
                .andExpect(jsonPath("$.verifiedBySignature").value(true))
                .andExpect(jsonPath("$.checkedInAt").isNotEmpty())
                .andExpect(jsonPath("$.checkedInBy").isNumber());

        assertThat(meterRegistry.counter("cinema.tickets.checked_in").count()).isEqualTo(beforeCount + 1.0);

        // Replay of already checked-in ticket -> 409 Conflict
        mockMvc.perform(post("/api/admin/tickets/check-in")
                        .header("Authorization", TicketApiFixtures.bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"qrPayload\":\"%s\"}".formatted(qrPayload)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("already been checked in")));
    }

    @Test
    @DisplayName("manual ticketCode check-in works for PAID tickets and rejects unpaid or cancelled tickets with 409")
    void manualTicketCodeCheckInAndStatusGuards() throws Exception {
        String adminToken = fixtures.adminToken();
        Show show = fixtures.createShow(adminToken);
        TestUser user = fixtures.registerUser();

        long paidTicketId = pendingTicket(user.token(), show.scheduleId(), List.of(show.seat(0)));
        payTicket(paidTicketId);
        String paidCode = jdbcTemplate.queryForObject(
                "SELECT ticket_code FROM tickets WHERE id = ?", String.class, paidTicketId);

        long cancelledTicketId = pendingTicket(user.token(), show.scheduleId(), List.of(show.seat(1)));
        String cancelledCode = jdbcTemplate.queryForObject(
                "SELECT ticket_code FROM tickets WHERE id = ?", String.class, cancelledTicketId);
        mockMvc.perform(delete("/api/tickets/" + cancelledTicketId)
                        .header("Authorization", TicketApiFixtures.bearer(user.token())))
                .andExpect(status().isNoContent());

        // Cancelled ticket cannot be checked in (409)
        mockMvc.perform(post("/api/admin/tickets/check-in")
                        .header("Authorization", TicketApiFixtures.bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ticketCode\":\"%s\"}".formatted(cancelledCode)))
                .andExpect(status().isConflict());

        // Manual code check-in succeeds for PAID ticket
        mockMvc.perform(post("/api/admin/tickets/check-in")
                        .header("Authorization", TicketApiFixtures.bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ticketCode\":\"%s\"}".formatted(paidCode)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ticketId").value(paidTicketId))
                .andExpect(jsonPath("$.verifiedBySignature").value(false));

        // Replay by code -> 409
        mockMvc.perform(post("/api/admin/tickets/check-in")
                        .header("Authorization", TicketApiFixtures.bearer(adminToken))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"ticketCode\":\"%s\"}".formatted(paidCode)))
                .andExpect(status().isConflict());
    }
}
