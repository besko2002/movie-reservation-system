package com.example.moviereservation.tickets;

import com.example.moviereservation.common.ServiceUnavailableException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Deterministic {@link PaymentGateway} used by every ticket integration test.
 *
 * <p>It exists so the test suite can exercise the complete checkout, webhook and refund flow
 * <strong>without a single network call and without Stripe credentials</strong>: ids are derived
 * from the ticket id, so a test can predict them, and every refund is recorded so a test can assert
 * that the right amount was actually asked for.
 *
 * <p>Checkout creation honors the idempotency key exactly like Stripe: repeating the same key
 * returns the original session and does not create a second one. The failure switches let a test
 * simulate a timeout before or after the provider created the session, and the latches let a test
 * hold the provider call open while a cancellation or webhook races it.
 *
 * <p>Note what is <em>not</em> faked: webhook signature verification. That happens in the
 * production {@link StripeWebhookVerifier} with a real HMAC-SHA256 over the raw body, so the tests
 * cover the real verification code instead of a stub that accepts everything.
 */
class FakePaymentGateway implements PaymentGateway {

    /** Prefix of the generated session ids, mirroring Stripe's {@code cs_test_...} shape. */
    static final String SESSION_PREFIX = "cs_test_fake_";

    /** Base of the generated payment URLs; deliberately not a real host. */
    static final String CHECKOUT_URL_PREFIX = "https://checkout.test.invalid/pay/";

    /** One refund the production code asked for. */
    record RecordedRefund(String paymentIntentId, BigDecimal amount, String idempotencyKey) {
    }

    private final Map<String, PaymentSessionDto> sessionsById = new ConcurrentHashMap<>();
    private final Map<String, PaymentSessionDto> sessionsByKey = new ConcurrentHashMap<>();
    private final Map<String, CheckoutSessionRequest> requestsByKey = new ConcurrentHashMap<>();
    private final List<CheckoutSessionRequest> checkoutRequests =
            Collections.synchronizedList(new ArrayList<>());
    private final List<String> checkoutKeys = Collections.synchronizedList(new ArrayList<>());
    private final List<RecordedRefund> refunds = Collections.synchronizedList(new ArrayList<>());
    private final List<String> expiredSessions = Collections.synchronizedList(new ArrayList<>());

    private volatile boolean failRefunds = false;
    private volatile boolean refundCalledInsideTransaction = false;
    private volatile boolean expireCalledInsideTransaction = false;
    private volatile boolean validateCheckoutExpiry;
    private volatile boolean failNextCreateBeforeSession = false;
    private volatile boolean failNextCreateAfterSession = false;
    private volatile boolean failNextRetrieve = false;
    private volatile CountDownLatch createEntered;
    private volatile CountDownLatch createRelease;

    @Override
    public boolean isEnabled() {
        return true;
    }

    @Override
    public PaymentSessionDto createCheckoutSession(CheckoutSessionRequest request) {
        return createCheckoutSession(request, "legacy-" + request.ticketId() + "-" + UUID.randomUUID());
    }

    @Override
    public PaymentSessionDto createCheckoutSession(CheckoutSessionRequest request, String idempotencyKey) {
        // Block outside the monitor: a test may cancel the ticket (which calls expire) while this
        // provider call is deliberately stuck.
        CountDownLatch entered = createEntered;
        CountDownLatch release = createRelease;
        if (entered != null) {
            entered.countDown();
            try {
                if (!release.await(30, TimeUnit.SECONDS)) {
                    throw new ServiceUnavailableException("Simulated provider timeout while creating a session");
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new ServiceUnavailableException("Simulated provider interruption");
            }
        }

        if (failNextCreateBeforeSession) {
            failNextCreateBeforeSession = false;
            throw new ServiceUnavailableException("Simulated provider timeout before session creation");
        }

        synchronized (this) {
            PaymentSessionDto existing = sessionsByKey.get(idempotencyKey);
            if (existing != null) {
                CheckoutSessionRequest previous = requestsByKey.get(idempotencyKey);
                if (!previous.equals(request)) {
                    throw new IllegalStateException(
                            "Idempotency key %s was reused with different checkout parameters"
                                    .formatted(idempotencyKey));
                }
                return existing;
            }

            if (validateCheckoutExpiry && request.expiresAt().isBefore(
                    OffsetDateTime.now().plusMinutes(TicketCheckoutWindow.MIN_MINUTES))) {
                throw new CheckoutExpiryRejected();
            }

            checkoutRequests.add(request);
            checkoutKeys.add(idempotencyKey);
            String sessionId = SESSION_PREFIX + request.ticketId();
            // Stripe stores the expires_at it is given verbatim, so the fake echoes it too; a request
            // without one falls back to Stripe's own minimum window.
            OffsetDateTime expiresAt = request.expiresAt() != null
                    ? request.expiresAt()
                    : OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(30).truncatedTo(ChronoUnit.SECONDS);
            PaymentSessionDto session =
                    new PaymentSessionDto(sessionId, CHECKOUT_URL_PREFIX + sessionId, expiresAt);
            sessionsById.put(sessionId, session);
            sessionsByKey.put(idempotencyKey, session);
            requestsByKey.put(idempotencyKey, request);

            if (failNextCreateAfterSession) {
                failNextCreateAfterSession = false;
                // The provider did create the page, but the caller never saw the response.
                throw new ServiceUnavailableException("Simulated provider timeout after session creation");
            }
            return session;
        }
    }

    @Override
    public PaymentSessionDto retrieveCheckoutSession(String sessionId) {
        if (failNextRetrieve) {
            failNextRetrieve = false;
            throw new ServiceUnavailableException("Simulated provider timeout while reading a session");
        }
        PaymentSessionDto known = sessionsById.get(sessionId);
        if (known != null) {
            return known;
        }
        // A session created by an earlier test context: still answer deterministically instead of
        // failing, because "the same page comes back" is what the caller is testing.
        return new PaymentSessionDto(sessionId, CHECKOUT_URL_PREFIX + sessionId, null);
    }

    @Override
    public RefundDto refund(String paymentIntentId, BigDecimal amount) {
        return refund(paymentIntentId, amount, null);
    }

    public void setFailRefunds(boolean failRefunds) {
        this.failRefunds = failRefunds;
    }

    @Override
    public RefundDto refund(String paymentIntentId, BigDecimal amount, String idempotencyKey) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            refundCalledInsideTransaction = true;
        }
        if (failRefunds) {
            throw new ServiceUnavailableException(
                    "The payment provider could not process the refund right now; please try again");
        }
        synchronized (this) {
            refunds.add(new RecordedRefund(paymentIntentId, amount, idempotencyKey));
            return new RefundDto("re_test_fake_" + refunds.size(), paymentIntentId, amount, "succeeded");
        }
    }

    @Override
    public void expireCheckoutSession(String sessionId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            expireCalledInsideTransaction = true;
        }
        synchronized (this) {
            expiredSessions.add(sessionId);
            sessionsById.remove(sessionId);
        }
    }

    // --- failure / blocking controls -----------------------------------------------------------

    /** Next create fails before any session is stored (provider never accepted the request). */
    void validateCheckoutExpiry() {
        validateCheckoutExpiry = true;
    }

    synchronized void failNextCreateBeforeSession() {
        failNextCreateBeforeSession = true;
    }

    /** Next create stores the session and then fails (the response was lost). */
    synchronized void failNextCreateAfterSession() {
        failNextCreateAfterSession = true;
    }

    /** Next retrieve fails, simulating a provider timeout on the repeated-checkout path. */
    synchronized void failNextRetrieve() {
        failNextRetrieve = true;
    }

    /**
     * Makes the next create block until {@link #releaseBlockedCreate()} is called. The returned
     * latch is counted down when the provider call has actually started.
     */
    synchronized CountDownLatch blockNextCreate() {
        createEntered = new CountDownLatch(1);
        createRelease = new CountDownLatch(1);
        return createEntered;
    }

    void releaseBlockedCreate() {
        CountDownLatch release = createRelease;
        createEntered = null;
        createRelease = null;
        if (release != null) {
            release.countDown();
        }
    }

    // --- test inspection ---------------------------------------------------------------------

    synchronized void reset() {
        failRefunds = false;
        refundCalledInsideTransaction = false;
        expireCalledInsideTransaction = false;
        validateCheckoutExpiry = false;
        failNextCreateBeforeSession = false;
        failNextCreateAfterSession = false;
        failNextRetrieve = false;
        releaseBlockedCreate();
        sessionsById.clear();
        sessionsByKey.clear();
        requestsByKey.clear();
        checkoutRequests.clear();
        checkoutKeys.clear();
        refunds.clear();
        expiredSessions.clear();
    }

    synchronized List<RecordedRefund> refunds() {
        return List.copyOf(refunds);
    }

    synchronized List<String> expiredSessionIds() {
        return List.copyOf(expiredSessions);
    }

    boolean wasRefundCalledInsideTransaction() {
        return refundCalledInsideTransaction;
    }

    boolean wasExpireCalledInsideTransaction() {
        return expireCalledInsideTransaction;
    }

    /** @return the refund recorded for that payment intent, if the code asked for one */
    synchronized Optional<RecordedRefund> refundOf(String paymentIntentId) {
        return refunds.stream()
                .filter(refund -> refund.paymentIntentId().equals(paymentIntentId))
                .findFirst();
    }

    /** @return the checkout session request the service sent for that ticket */
    synchronized Optional<CheckoutSessionRequest> checkoutRequestFor(long ticketId) {
        return checkoutRequests.stream()
                .filter(request -> request.ticketId() != null && request.ticketId() == ticketId)
                .findFirst();
    }

    synchronized Optional<CheckoutSessionRequest> checkoutRequestForKey(String idempotencyKey) {
        return Optional.ofNullable(requestsByKey.get(idempotencyKey));
    }

    synchronized List<String> checkoutIdempotencyKeys() {
        return List.copyOf(checkoutKeys);
    }

    synchronized int checkoutSessionCount() {
        return checkoutRequests.size();
    }

    static String sessionIdOf(long ticketId) {
        return SESSION_PREFIX + ticketId;
    }
}
