package com.example.moviereservation.tickets;

import com.example.moviereservation.tickets.TicketApiFixtures.Show;
import com.example.moviereservation.tickets.TicketApiFixtures.TestUser;
import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verifies:
 * <ul>
 *   <li>External payment gateway calls during cancellation and compensating webhook refunds run
 *       outside database transactions and row locks.</li>
 *   <li>Server-side {@code GET /api/tickets/me?filter=} pagination and validation.</li>
 *   <li>Public booking policy config on {@code GET /api/auth/config}, security headers, and
 *       ADMIN-protected Micrometer metrics.</li>
 * </ul>
 */
class TicketTransactionBoundaryAndFilterIntegrationTest extends AbstractTicketIntegrationTest {

    @Autowired
    private MeterRegistry meterRegistry;

    @Test
    @DisplayName("cancelling a PENDING_PAYMENT ticket expires the Stripe session outside any DB transaction")
    void cancelPendingExpiresSessionOutsideTransaction() throws Exception {
        Show show = fixtures.createShow(fixtures.adminToken());
        TestUser user = fixtures.registerUser();
        long ticketId = pendingTicket(user.token(), show.scheduleId(), List.of(show.seat(0)));

        mockMvc.perform(delete("/api/tickets/" + ticketId)
                        .header("Authorization", TicketApiFixtures.bearer(user.token())))
                .andExpect(status().isNoContent());

        assertThat(paymentGateway.expiredSessionIds()).containsExactly(FakePaymentGateway.sessionIdOf(ticketId));
        assertThat(paymentGateway.wasExpireCalledInsideTransaction())
                .as("expireCheckoutSession must run outside @Transactional")
                .isFalse();
    }

    @Test
    @DisplayName("cancelling a PAID ticket invokes paymentGateway.refund outside any DB transaction and records metrics")
    void cancelPaidRefundsOutsideTransaction() throws Exception {
        Show show = fixtures.createShow(fixtures.adminToken());
        TestUser user = fixtures.registerUser();
        long ticketId = pendingTicket(user.token(), show.scheduleId(), List.of(show.seat(0)));
        payTicket(ticketId);

        double refundedBefore = meterRegistry.counter("cinema.tickets.refunded").count();

        mockMvc.perform(delete("/api/tickets/" + ticketId)
                        .header("Authorization", TicketApiFixtures.bearer(user.token())))
                .andExpect(status().isNoContent());

        assertThat(ticketStatus(ticketId)).isEqualTo("REFUNDED");
        assertThat(paymentGateway.refunds()).hasSize(1);
        assertThat(paymentGateway.wasRefundCalledInsideTransaction())
                .as("paymentGateway.refund must run outside @Transactional and row locks")
                .isFalse();
        assertThat(meterRegistry.counter("cinema.tickets.refunded").count())
                .isEqualTo(refundedBefore + 1.0);
    }

    @Test
    @DisplayName("compensating webhook refund invokes paymentGateway.refund outside any DB transaction")
    void compensatingWebhookRefundRunsOutsideTransaction() throws Exception {
        Show show = fixtures.createShow(fixtures.adminToken());
        TestUser user = fixtures.registerUser();
        long ticketId = pendingTicket(user.token(), show.scheduleId(), List.of(show.seat(0)));

        mockMvc.perform(delete("/api/tickets/" + ticketId)
                        .header("Authorization", TicketApiFixtures.bearer(user.token())))
                .andExpect(status().isNoContent());

        deliver(completedEvent(ticketId, "pi_test_tx_boundary_late"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result").value(org.hamcrest.Matchers.containsString("refunded")));

        assertThat(ticketStatus(ticketId)).isEqualTo("REFUNDED");
        assertThat(paymentGateway.refundOf("pi_test_tx_boundary_late")).isPresent();
        assertThat(paymentGateway.wasRefundCalledInsideTransaction())
                .as("compensating webhook refund must run outside @Transactional and row locks")
                .isFalse();
    }

    @Test
    @DisplayName("GET /api/tickets/me supports server-side filter=ALL|UPCOMING|PAST|CANCELLED and rejects invalid filters")
    void serverSideTicketFiltering() throws Exception {
        String adminToken = fixtures.adminToken();
        Show upcomingShow = fixtures.createShow(adminToken, OffsetDateTime.now(ZoneOffset.UTC).plusDays(2));
        Show pastShow = fixtures.createShow(adminToken, OffsetDateTime.now(ZoneOffset.UTC).plusDays(3));
        Show cancelledShow = fixtures.createShow(adminToken, OffsetDateTime.now(ZoneOffset.UTC).plusDays(4));
        TestUser user = fixtures.registerUser();

        long upcomingTicket = pendingTicket(user.token(), upcomingShow.scheduleId(), List.of(upcomingShow.seat(0)));
        payTicket(upcomingTicket);

        long pastTicket = pendingTicket(user.token(), pastShow.scheduleId(), List.of(pastShow.seat(0)));
        payTicket(pastTicket);
        // Move pastShow into the past directly in the DB to simulate a completed screening.
        jdbcTemplate.update(
                "UPDATE movie_schedules SET start_time = now() - interval '6 hours', end_time = now() - interval '4 hours' WHERE id = ?",
                pastShow.scheduleId());

        long cancelledTicket = pendingTicket(user.token(), cancelledShow.scheduleId(), List.of(cancelledShow.seat(0)));
        mockMvc.perform(delete("/api/tickets/" + cancelledTicket)
                        .header("Authorization", TicketApiFixtures.bearer(user.token())))
                .andExpect(status().isNoContent());

        // ALL (default and explicit)
        JsonNode allNode = fetchMe(user.token(), null);
        assertThat(allNode.path("totalElements").asLong()).isEqualTo(3);

        // UPCOMING (case-insensitive)
        JsonNode upcomingNode = fetchMe(user.token(), "upcoming");
        assertThat(upcomingNode.path("totalElements").asLong()).isEqualTo(1);
        assertThat(upcomingNode.path("content").get(0).path("id").asLong()).isEqualTo(upcomingTicket);

        // PAST
        JsonNode pastNode = fetchMe(user.token(), "PAST");
        assertThat(pastNode.path("totalElements").asLong()).isEqualTo(1);
        assertThat(pastNode.path("content").get(0).path("id").asLong()).isEqualTo(pastTicket);

        // CANCELLED
        JsonNode cancelledNode = fetchMe(user.token(), "cancelled");
        assertThat(cancelledNode.path("totalElements").asLong()).isEqualTo(1);
        assertThat(cancelledNode.path("content").get(0).path("id").asLong()).isEqualTo(cancelledTicket);

        // Unknown filter -> 400
        mockMvc.perform(get("/api/tickets/me").param("filter", "UNKNOWN")
                        .header("Authorization", TicketApiFixtures.bearer(user.token())))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));
    }

    @Test
    @DisplayName("GET /api/auth/config exposes booking policy and standard security headers, and /actuator/metrics is ADMIN-only")
    void publicConfigSecurityHeadersAndAdminMetrics() throws Exception {
        mockMvc.perform(get("/api/auth/config"))
                .andExpect(status().isOk())
                .andExpect(header().exists("Content-Security-Policy"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("X-Frame-Options", "DENY"))
                .andExpect(header().string("Referrer-Policy", "strict-origin-when-cross-origin"))
                .andExpect(header().exists("Permissions-Policy"))
                .andExpect(jsonPath("$.maxSeatsPerUser").isNumber())
                .andExpect(jsonPath("$.cancellationCutoffHours").isNumber())
                .andExpect(jsonPath("$.currency").isString())
                .andExpect(jsonPath("$.holdDurationMinutes").isNumber());

        TestUser user = fixtures.registerUser();
        mockMvc.perform(get("/actuator/metrics"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/actuator/metrics")
                        .header("Authorization", TicketApiFixtures.bearer(user.token())))
                .andExpect(status().isForbidden());
        mockMvc.perform(get("/actuator/metrics")
                        .header("Authorization", TicketApiFixtures.bearer(fixtures.adminToken())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.names").isArray());
    }

    private JsonNode fetchMe(String token, String filter) throws Exception {
        var req = get("/api/tickets/me")
                .header("Authorization", TicketApiFixtures.bearer(token));
        if (filter != null) {
            req = req.param("filter", filter);
        }
        String body = mockMvc.perform(req)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return objectMapper.readTree(body);
    }
}
