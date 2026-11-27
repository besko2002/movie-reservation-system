package com.example.moviereservation.tickets;

import com.example.moviereservation.tickets.TicketApiFixtures.Show;
import com.example.moviereservation.tickets.TicketApiFixtures.TestUser;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MvcResult;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The failure paths of a checkout whose provider call runs outside the booking transaction.
 *
 * <p>Every test here simulates the payment provider being slow, unreachable, or answering after the
 * database already moved on. What must never happen is a second payable page for the same ticket,
 * a rolled-back ticket that still has a page at the provider, or a checkout overwriting a
 * cancellation/payment that won the race.
 */
class TicketCheckoutProviderFailureIntegrationTest extends AbstractTicketIntegrationTest {

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @AfterEach
    void stopExecutor() {
        paymentGateway.releaseBlockedCreate();
        executor.shutdownNow();
    }

    @Test
    @DisplayName("a timeout before the provider created a page leaves a retryable ticket; the retry creates exactly one page")
    void timeoutBeforeSessionIsRetryable() throws Exception {
        Show show = fixtures.createShow(fixtures.adminToken());
        TestUser user = fixtures.registerUser();
        fixtures.holdSeats(user.token(), show.scheduleId(), List.of(show.seat(0)));
        paymentGateway.failNextCreateBeforeSession();

        postCheckout(user.token(), show.scheduleId())
                .andExpect(status().isServiceUnavailable());

        long ticketId = ticketIdOf(user.id(), show.scheduleId());
        // The short prepare transaction committed before the provider was called: the ticket and the
        // persisted attempt survive the timeout, so the client can retry instead of losing its seats.
        assertThat(ticketStatus(ticketId)).isEqualTo("PENDING_PAYMENT");
        assertThat(ticketSessionId(ticketId)).isNull();
        assertThat(attemptStatus(ticketId)).isEqualTo("PENDING");
        assertThat(attemptProviderSessionId(ticketId)).isNull();
        assertThat(paymentGateway.checkoutSessionCount()).isZero();
        String attemptKey = attemptIdempotencyKey(ticketId);

        String retryBody = postCheckout(user.token(), show.scheduleId())
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode retry = objectMapper.readTree(retryBody);

        assertThat(retry.path("ticketId").asLong()).isEqualTo(ticketId);
        assertThat(retry.path("checkoutUrl").asText())
                .isEqualTo(FakePaymentGateway.CHECKOUT_URL_PREFIX + FakePaymentGateway.sessionIdOf(ticketId));
        assertThat(ticketStatus(ticketId)).isEqualTo("PENDING_PAYMENT");
        assertThat(ticketSessionId(ticketId)).isEqualTo(FakePaymentGateway.sessionIdOf(ticketId));
        assertThat(attemptStatus(ticketId)).isEqualTo("SUCCEEDED");
        assertThat(attemptProviderSessionId(ticketId)).isEqualTo(FakePaymentGateway.sessionIdOf(ticketId));
        // Exactly one provider create call and exactly the key persisted by the first attempt.
        assertThat(paymentGateway.checkoutSessionCount()).isEqualTo(1);
        assertThat(paymentGateway.checkoutIdempotencyKeys()).containsExactly(attemptKey);
    }

    @Test
    void providerExpiryRejectionRenewsTheAttemptWithoutLosingTheTicket() throws Exception {
        Show show = fixtures.createShow(fixtures.adminToken());
        TestUser user = fixtures.registerUser();
        fixtures.holdSeats(user.token(), show.scheduleId(), List.of(show.seat(0)));
        paymentGateway.failNextCreateBeforeSession();
        postCheckout(user.token(), show.scheduleId()).andExpect(status().isServiceUnavailable());

        long ticketId = ticketIdOf(user.id(), show.scheduleId());
        String oldKey = attemptIdempotencyKey(ticketId);
        String payload = jdbcTemplate.queryForObject(
                "select request_payload from checkout_attempts where ticket_id = ?", String.class, ticketId);
        var request = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(payload);
        request.put("expiresAt", java.time.OffsetDateTime.now().plusMinutes(20).toString());
        jdbcTemplate.update("update checkout_attempts set request_payload = ? where ticket_id = ?",
                objectMapper.writeValueAsString(request), ticketId);
        paymentGateway.validateCheckoutExpiry();

        var response = postCheckout(user.token(), show.scheduleId()).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(objectMapper.readTree(response).path("ticketId").asLong()).isEqualTo(ticketId);
        var attempts = jdbcTemplate.queryForList(
                "select status, idempotency_key from checkout_attempts where ticket_id = ? order by id", ticketId);
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0)).containsEntry("status", "ABANDONED").containsEntry("idempotency_key", oldKey);
        assertThat(attempts.get(1)).containsEntry("status", "SUCCEEDED");
        assertThat(paymentGateway.checkoutIdempotencyKeys()).containsExactly(
                (String) attempts.get(1).get("idempotency_key")).doesNotContain(oldKey);
        assertThat(paymentGateway.checkoutSessionCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("a lost response after the provider created a page is retried with the same key and returns that same page")
    void lostResponseAfterSessionReturnsTheOriginalPage() throws Exception {
        Show show = fixtures.createShow(fixtures.adminToken());
        TestUser user = fixtures.registerUser();
        fixtures.holdSeats(user.token(), show.scheduleId(), List.of(show.seat(0)));
        paymentGateway.failNextCreateAfterSession();

        postCheckout(user.token(), show.scheduleId())
                .andExpect(status().isServiceUnavailable());

        long ticketId = ticketIdOf(user.id(), show.scheduleId());
        String attemptKey = attemptIdempotencyKey(ticketId);
        CheckoutSessionRequest persistedRequest = paymentGateway.checkoutRequestFor(ticketId).orElseThrow();
        assertThat(ticketStatus(ticketId)).isEqualTo("PENDING_PAYMENT");
        assertThat(ticketSessionId(ticketId)).isNull();
        assertThat(attemptStatus(ticketId)).isEqualTo("PENDING");
        assertThat(paymentGateway.checkoutSessionCount()).isEqualTo(1);

        String retryBody = postCheckout(user.token(), show.scheduleId())
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode retry = objectMapper.readTree(retryBody);

        assertThat(retry.path("ticketId").asLong()).isEqualTo(ticketId);
        assertThat(retry.path("checkoutUrl").asText())
                .isEqualTo(FakePaymentGateway.CHECKOUT_URL_PREFIX + FakePaymentGateway.sessionIdOf(ticketId));
        // The retry reused the persisted key and the persisted payload, so the provider answered with
        // the page it had already created instead of opening a second one.
        assertThat(paymentGateway.checkoutIdempotencyKeys()).containsExactly(attemptKey);
        assertThat(paymentGateway.checkoutRequestForKey(attemptKey)).contains(persistedRequest);
        assertThat(paymentGateway.checkoutSessionCount()).isEqualTo(1);
        assertThat(ticketSessionId(ticketId)).isEqualTo(FakePaymentGateway.sessionIdOf(ticketId));
        assertThat(attemptStatus(ticketId)).isEqualTo("SUCCEEDED");
    }

    @Test
    @DisplayName("a timeout while reading an existing page is retryable and never replaces the session")
    void retrieveTimeoutIsRetryable() throws Exception {
        Show show = fixtures.createShow(fixtures.adminToken());
        TestUser user = fixtures.registerUser();
        long ticketId = pendingTicket(user.token(), show.scheduleId(), List.of(show.seat(0)));
        String sessionId = ticketSessionId(ticketId);
        paymentGateway.failNextRetrieve();

        postCheckout(user.token(), show.scheduleId())
                .andExpect(status().isServiceUnavailable());

        assertThat(ticketStatus(ticketId)).isEqualTo("PENDING_PAYMENT");
        assertThat(ticketSessionId(ticketId)).isEqualTo(sessionId);
        assertThat(attemptStatus(ticketId)).isEqualTo("SUCCEEDED");
        assertThat(paymentGateway.checkoutSessionCount()).isEqualTo(1);

        String retryBody = postCheckout(user.token(), show.scheduleId())
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        JsonNode retry = objectMapper.readTree(retryBody);

        assertThat(retry.path("ticketId").asLong()).isEqualTo(ticketId);
        assertThat(retry.path("checkoutUrl").asText())
                .isEqualTo(FakePaymentGateway.CHECKOUT_URL_PREFIX + sessionId);
        assertThat(ticketSessionId(ticketId)).isEqualTo(sessionId);
        assertThat(paymentGateway.checkoutSessionCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("cancelling while the provider call is in flight wins; the new page is expired and the checkout answers 409")
    void cancellationDuringProviderCallWins() throws Exception {
        Show show = fixtures.createShow(fixtures.adminToken());
        TestUser user = fixtures.registerUser();
        fixtures.holdSeats(user.token(), show.scheduleId(), List.of(show.seat(0)));

        CountDownLatch providerEntered = paymentGateway.blockNextCreate();
        Future<MvcResult> checkout = startCheckout(user.token(), show.scheduleId());
        assertThat(providerEntered.await(30, TimeUnit.SECONDS)).isTrue();

        // The prepare transaction is committed, so the ticket is visible while the provider is stuck.
        long ticketId = ticketIdOf(user.id(), show.scheduleId());
        mockMvc.perform(delete("/api/tickets/" + ticketId)
                        .header("Authorization", TicketApiFixtures.bearer(user.token())))
                .andExpect(status().isNoContent());

        paymentGateway.releaseBlockedCreate();
        MvcResult result = checkout.get(30, TimeUnit.SECONDS);

        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertThat(ticketStatus(ticketId)).isEqualTo("CANCELLED");
        assertThat(reservationStatusesOfTicket(ticketId)).containsExactly("RELEASED");
        assertThat(fixtures.seatStatus(show.scheduleId(), show.seat(0))).isEqualTo("AVAILABLE");
        // The finalize transaction saw the cancellation and refused to bind the new page to the
        // ticket; the page itself is expired so it cannot take a late payment.
        assertThat(attemptStatus(ticketId)).isEqualTo("ABANDONED");
        assertThat(paymentGateway.expiredSessionIds())
                .contains(FakePaymentGateway.sessionIdOf(ticketId));
    }

    @Test
    @DisplayName("a webhook that pays while the provider call is in flight wins; the checkout answers 409 and keeps the payment")
    void webhookDuringProviderCallWins() throws Exception {
        Show show = fixtures.createShow(fixtures.adminToken());
        TestUser user = fixtures.registerUser();
        fixtures.holdSeats(user.token(), show.scheduleId(), List.of(show.seat(0)));

        CountDownLatch providerEntered = paymentGateway.blockNextCreate();
        Future<MvcResult> checkout = startCheckout(user.token(), show.scheduleId());
        assertThat(providerEntered.await(30, TimeUnit.SECONDS)).isTrue();

        long ticketId = ticketIdOf(user.id(), show.scheduleId());
        deliver(completedEvent(ticketId, "pi_test_webhook_race"))
                .andExpect(status().isOk());

        paymentGateway.releaseBlockedCreate();
        MvcResult result = checkout.get(30, TimeUnit.SECONDS);

        assertThat(result.getResponse().getStatus()).isEqualTo(409);
        assertThat(ticketStatus(ticketId)).isEqualTo("PAID");
        assertThat(ticketPaymentIntent(ticketId)).isEqualTo("pi_test_webhook_race");
        assertThat(ticketSessionId(ticketId)).isEqualTo(FakePaymentGateway.sessionIdOf(ticketId));
        assertThat(reservationStatusesOfTicket(ticketId)).containsExactly("CONFIRMED");
        // The paid page is not expired: it belongs to the payment that was already accepted.
        assertThat(attemptStatus(ticketId)).isEqualTo("ABANDONED");
        assertThat(paymentGateway.expiredSessionIds())
                .doesNotContain(FakePaymentGateway.sessionIdOf(ticketId));
    }

    // --- helpers -------------------------------------------------------------------------------

    private Future<MvcResult> startCheckout(String token, long scheduleId) {
        return executor.submit(() -> mockMvc.perform(post("/api/tickets")
                        .header("Authorization", TicketApiFixtures.bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"scheduleId":%d}""".formatted(scheduleId)))
                .andReturn());
    }

    private long ticketIdOf(long userId, long scheduleId) {
        Long id = jdbcTemplate.queryForObject(
                "SELECT id FROM tickets WHERE user_id = ? AND schedule_id = ? ORDER BY id DESC LIMIT 1",
                Long.class, userId, scheduleId);
        assertThat(id).as("ticket of user %d in schedule %d", userId, scheduleId).isNotNull();
        return id;
    }

    private String attemptStatus(long ticketId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM checkout_attempts WHERE ticket_id = ? ORDER BY id DESC LIMIT 1",
                String.class, ticketId);
    }

    private String attemptIdempotencyKey(long ticketId) {
        return jdbcTemplate.queryForObject(
                "SELECT idempotency_key FROM checkout_attempts WHERE ticket_id = ? ORDER BY id DESC LIMIT 1",
                String.class, ticketId);
    }

    private String attemptProviderSessionId(long ticketId) {
        return jdbcTemplate.queryForObject(
                "SELECT provider_session_id FROM checkout_attempts WHERE ticket_id = ? ORDER BY id DESC LIMIT 1",
                String.class, ticketId);
    }
}
