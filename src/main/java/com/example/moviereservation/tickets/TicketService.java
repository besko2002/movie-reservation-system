package com.example.moviereservation.tickets;

import com.example.moviereservation.common.BadRequestException;
import com.example.moviereservation.common.ConflictException;
import com.example.moviereservation.common.PageResponse;
import com.example.moviereservation.common.ResourceNotFoundException;
import com.example.moviereservation.common.ServiceUnavailableException;
import com.example.moviereservation.movies.ScheduleDto;
import com.example.moviereservation.movies.ScheduleService;
import com.example.moviereservation.seatreservation.SeatReservationDto;
import com.example.moviereservation.seatreservation.SeatReservationService;
import com.example.moviereservation.seatreservation.SeatStreamBroker;
import com.example.moviereservation.theaters.SeatDto;
import com.example.moviereservation.theaters.TheaterService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Currency;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Public API of the tickets module: checkout, the webhook state machine, "my tickets" and
 * cancellation with refund.
 *
 * <h2>Checkout idempotency (documented decision: return the existing pending ticket)</h2>
 * A user who already has a {@code PENDING_PAYMENT} ticket for the same schedule and posts
 * {@code POST /api/tickets} again gets <strong>that same ticket and that same payment page</strong>
 * back, answered with {@code 200 OK} instead of {@code 201 Created}; no second ticket and no second
 * session are ever created. A double click, a retried request or a client that lost the first
 * response can therefore never produce two payable tickets for one set of seats — which matters
 * because the buyer could otherwise pay both.
 *
 * <p>Only the session id is stored in {@code tickets}, so the URL and the expiry of that existing
 * session are read back through {@link PaymentGateway#retrieveCheckoutSession(String)}; the amount
 * shown stays the amount the existing session was opened with, and the answer's
 * {@code totalPrice} is the ticket's stored total for exactly that reason.
 *
 * <p>Consequence to know about: to pay for a different set of seats, the pending ticket has to be
 * cancelled first ({@code DELETE /api/tickets/{id}}); the next checkout then opens a fresh session.
 * The 409 answer of that {@code DELETE} is the only way a client can get stuck, and it cannot: a
 * pending ticket is always cancellable.
 *
 * <h2>The payment window (why a buyer cannot pay for seats somebody else got)</h2>
 * A fresh seat hold lives {@code app.reservation.hold-minutes} (10 by default) and
 * {@code SeatReservationExpirySweeper} releases it afterwards, while a hosted payment page lives
 * much longer. Creating a ticket therefore pushes the buyer's holds out to
 * {@code now + app.ticket.checkout-minutes} ({@link TicketCheckoutWindow}) and opens the payment
 * page with that very same {@code expiresAt}: the seats and the page die together, so the window in
 * which the seats could be resold while the page is still payable does not exist. The repeat of an
 * idempotent checkout does not extend anything — it hands back the original page, which still
 * expires with the original holds.
 *
 * <p>Should a payment nevertheless arrive with the seats gone, or after the ticket was cancelled or
 * expired, the ticket is <em>not</em> marked PAID: the captured amount is refunded and the ticket
 * becomes REFUNDED (see {@code refundPaymentWithoutSeats}). The system never keeps money it cannot
 * deliver seats for. A cancelled pending ticket also asks the gateway to expire its hosted page,
 * so a late payment is normally prevented rather than merely compensated.
 *
 * <h2>Concurrency</h2>
 * Checkout takes a transaction-scoped PostgreSQL advisory lock keyed by (user, schedule) before it
 * checks for an existing pending ticket, so two simultaneous requests create one ticket and one
 * payment page. Ticket state transitions take a row lock: a webhook and a cancellation racing for
 * the same ticket are serialized, and the second one sees the first one's committed status.
 *
 * <h2>Webhook idempotency</h2>
 * Every transition is guarded by the current status ({@code PENDING_PAYMENT -> PAID} and so on).
 * A redelivered event therefore finds the ticket already in its target state and does nothing,
 * which is exactly what Stripe's at-least-once delivery needs. No separate "processed events"
 * table is required because each event type has one target state and that state is idempotent.
 * Refunds additionally use a stable per-payment idempotency key, so a redelivery after a database
 * failure asks Stripe for the same refund instead of creating a second one.
 *
 * <h2>Module boundaries</h2>
 * Seats are read and changed only through {@link SeatReservationService}, schedules only through
 * {@link ScheduleService}, seat labels only through {@link TheaterService}. No other module's
 * repository or entity is touched.
 */
@Service
public class TicketService {

    private static final Logger log = LoggerFactory.getLogger(TicketService.class);

    public static final int DEFAULT_PAGE_SIZE = 20;
    public static final int MAX_PAGE_SIZE = 100;

    private static final Set<TicketStatus> ACTIVE_FILTER_STATUSES =
            EnumSet.of(TicketStatus.PENDING_PAYMENT, TicketStatus.PAID);
    private static final Set<TicketStatus> CANCELLED_FILTER_STATUSES =
            EnumSet.of(TicketStatus.CANCELLED, TicketStatus.REFUNDED, TicketStatus.EXPIRED);

    private final TicketRepository ticketRepository;
    private final TicketRefundRepository refundRepository;
    private final CheckoutAttemptRepository checkoutAttemptRepository;
    private final SeatReservationService seatReservationService;
    private final SeatStreamBroker seatStreamBroker;
    private final ScheduleService scheduleService;
    private final TheaterService theaterService;
    private final PaymentGateway paymentGateway;
    private final TicketCheckoutWindow checkoutWindow;
    private final TicketPassService ticketPassService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final MeterRegistry meterRegistry;
    private final Counter ticketsCheckedInCounter;
    private final Counter ticketsRefundedCounter;
    private final Counter ticketsPaidCounter;
    private final Timer checkoutTimer;

    private final String currency;
    private final int cancellationCutoffHours;

    public TicketService(TicketRepository ticketRepository,
                         TicketRefundRepository refundRepository,
                         CheckoutAttemptRepository checkoutAttemptRepository,
                         SeatReservationService seatReservationService,
                         SeatStreamBroker seatStreamBroker,
                         ScheduleService scheduleService,
                         TheaterService theaterService,
                         PaymentGateway paymentGateway,
                         TicketCheckoutWindow checkoutWindow,
                         TicketPassService ticketPassService,
                         ObjectMapper objectMapper,
                         PlatformTransactionManager transactionManager,
                         ObjectProvider<MeterRegistry> meterRegistryProvider,
                         @Value("${app.stripe.currency}") String currency,
                         @Value("${app.ticket.cancellation-cutoff-hours}") int cancellationCutoffHours) {
        this.ticketRepository = ticketRepository;
        this.refundRepository = refundRepository;
        this.checkoutAttemptRepository = checkoutAttemptRepository;
        this.seatReservationService = seatReservationService;
        this.seatStreamBroker = seatStreamBroker;
        this.scheduleService = scheduleService;
        this.theaterService = theaterService;
        this.paymentGateway = paymentGateway;
        this.checkoutWindow = checkoutWindow;
        this.ticketPassService = ticketPassService;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.meterRegistry = meterRegistryProvider.getIfAvailable();
        this.ticketsCheckedInCounter = meterRegistry != null
                ? Counter.builder("cinema.tickets.checked_in")
                        .description("Total tickets checked in by staff")
                        .register(meterRegistry)
                : null;
        this.ticketsRefundedCounter = meterRegistry != null
                ? Counter.builder("cinema.tickets.refunded")
                        .description("Total tickets refunded")
                        .register(meterRegistry)
                : null;
        this.ticketsPaidCounter = meterRegistry != null
                ? Counter.builder("cinema.tickets.paid")
                        .description("Total tickets confirmed as paid")
                        .register(meterRegistry)
                : null;
        this.checkoutTimer = meterRegistry != null
                ? Timer.builder("cinema.tickets.checkout.duration")
                        .description("End-to-end latency of ticket checkout")
                        .register(meterRegistry)
                : null;
        this.currency = currency.toLowerCase(Locale.ROOT);
        this.cancellationCutoffHours = cancellationCutoffHours;
    }

    /** @return how many hours before the showtime a paid ticket can still be cancelled */
    public int getCancellationCutoffHours() {
        return cancellationCutoffHours;
    }

    // --- checkout ------------------------------------------------------------------------------

    /**
     * Turns the caller's live seat holds in one schedule into a ticket plus a hosted payment page.
     *
     * <p>The seats are the ones the caller currently holds — a client cannot pay for seats it does
     * not hold. The seats stay {@code HELD}: they only become {@code CONFIRMED} when the payment
     * webhook arrives. Creating a new ticket extends those holds to
     * {@code now + app.ticket.checkout-minutes}, the instant the payment page also expires at, so
     * the seats cannot be swept away under a buyer who is still paying.
     *
     * <p>Idempotent per (user, schedule): while a {@code PENDING_PAYMENT} ticket exists for that
     * pair, the very same ticket and payment page come back and
     * {@link TicketCheckoutResult#created()} is {@code false}, so the endpoint answers 200 instead
     * of 201.
     *
     * @param userId  buyer
     * @param request which schedule to check out
     * @return the created (or already existing) ticket and where to pay
     * @throws ResourceNotFoundException when no schedule has that id
     * @throws ConflictException         when the caller holds no seat in that schedule
     * @throws com.example.moviereservation.common.ServiceUnavailableException when no payment
     *                                   provider is configured or it cannot be reached
     */
    public TicketCheckoutResult checkout(Long userId, CreateTicketRequest request) {
        Timer.Sample sample = meterRegistry != null ? Timer.start(meterRegistry) : null;
        try {
            return executeCheckout(userId, request);
        } finally {
            if (sample != null && checkoutTimer != null) {
                sample.stop(checkoutTimer);
            }
        }
    }

    private TicketCheckoutResult executeCheckout(Long userId, CreateTicketRequest request) {
        if (!paymentGateway.isEnabled()) {
            throw new ServiceUnavailableException(
                    "Online payment is not configured on this server; ticket checkout and refunds are unavailable");
        }

        // Phase 1: short transaction. It validates, takes the booking lock, creates the ticket and
        // its seat holds, and persists the provider request + idempotency key. No network call here.
        CheckoutPlan plan = Objects.requireNonNull(transactionTemplate.execute(
                status -> prepareCheckout(userId, request)));

        // The old page of a stale pending ticket is expired only after that transaction committed.
        if (plan.sessionToExpire() != null) {
            expireQuietly(plan.sessionToExpire());
        }

        // Phase 2: the provider call runs with no database transaction and no booking lock held.
        // The persisted attempt key makes a retry return the same session instead of a second page.
        PaymentSessionDto session;
        try {
            session = openCheckout(plan);
        } catch (PaymentGateway.CheckoutExpiryRejected rejected) {
            CheckoutPlan rejectedPlan = plan;
            plan = Objects.requireNonNull(transactionTemplate.execute(
                    status -> renewRejectedCheckout(rejectedPlan)));
            session = openCheckout(plan);
        }

        // Phase 3: short transaction. Store the session id only if the ticket is still pending; a
        // cancellation or webhook that won the race is never overwritten.
        CheckoutPlan completedPlan = plan;
        String sessionId = session.sessionId();
        CheckoutFinalization finalization = Objects.requireNonNull(transactionTemplate.execute(
                status -> finalizeCheckout(completedPlan, sessionId)));

        if (!finalization.finalized()) {
            if (finalization.expireSession() && session.sessionId() != null) {
                expireQuietly(session.sessionId());
            }
            if (finalization.status() == null) {
                throw new ResourceNotFoundException("Ticket", plan.ticketId());
            }
            throw new ConflictException(
                    "Ticket %d is already %s; checkout is no longer pending"
                            .formatted(plan.ticketId(), finalization.status()));
        }

        // A fresh checkout answers with the expiry this server put on the holds and the page. A
        // repeated checkout answers with what the provider reports, exactly as before.
        OffsetDateTime expiresAt = plan.created() ? plan.requestedExpiresAt() : session.expiresAt();
        log.info("{} ticket {} for user {} ({} seat(s) of schedule {}, total {} {}, payable until {})",
                plan.created() ? "Created" : "Reused", plan.ticketId(), userId,
                plan.providerRequest() == null ? 0 : plan.providerRequest().lineItems().size(),
                plan.providerRequest() == null ? null : plan.providerRequest().scheduleId(),
                plan.totalPrice(), plan.currency(), format(expiresAt));
        return new TicketCheckoutResult(
                new TicketCheckoutDto(plan.ticketId(), TicketStatus.PENDING_PAYMENT, plan.totalPrice(),
                        plan.currency(), session.checkoutUrl(), expiresAt),
                plan.created());
    }

    private PaymentSessionDto openCheckout(CheckoutPlan plan) {
        if (plan.knownSessionId() != null) {
            return paymentGateway.retrieveCheckoutSession(plan.knownSessionId());
        }
        return paymentGateway.createCheckoutSession(plan.providerRequest(), plan.idempotencyKey());
    }

    private CheckoutPlan renewRejectedCheckout(CheckoutPlan rejected) {
        CheckoutSessionRequest previous = rejected.providerRequest();
        ticketRepository.lockCheckoutPair(checkoutLockKey(previous.userId(), previous.scheduleId()));
        Ticket ticket = ticketRepository.findByIdForUpdate(rejected.ticketId())
                .filter(candidate -> candidate.getStatus() == TicketStatus.PENDING_PAYMENT)
                .orElseThrow(() -> new ConflictException("This checkout is no longer pending"));

        CheckoutAttempt latest = checkoutAttemptRepository
                .findFirstByTicketIdOrderByIdDesc(ticket.getId()).orElseThrow();
        if (!Objects.equals(latest.getId(), rejected.attemptId())
                || sessionIdOf(ticket, latest) != null) {
            // Another retry already renewed or finalized the attempt.
            return existingCheckoutPlan(ticket, latest);
        }

        if (!scheduleService.getStartTime(previous.scheduleId()).isAfter(OffsetDateTime.now())) {
            throw new ConflictException("This showtime has already started");
        }
        OffsetDateTime expiry = checkoutWindow.expiryFrom(OffsetDateTime.now())
                .withOffsetSameInstant(ZoneOffset.UTC);
        List<Long> seats = seatReservationService.listLiveHeldSeatsOfTicket(ticket.getId())
                .stream().map(SeatReservationDto::id).toList();
        if (seats.size() != previous.lineItems().size()) {
            throw new ConflictException("The checkout no longer has all of its seat holds");
        }
        seatReservationService.attachHeldSeatsToTicket(previous.userId(), previous.scheduleId(),
                seats, ticket.getId(), expiry);

        latest.markAbandoned();
        CheckoutSessionRequest providerRequest = new CheckoutSessionRequest(
                previous.ticketId(), previous.userId(), previous.scheduleId(), previous.movieTitle(),
                previous.totalPrice(), previous.lineItems(), expiry);
        CheckoutAttempt replacement = checkoutAttemptRepository.saveAndFlush(new CheckoutAttempt(
                ticket.getId(), newCheckoutKey(ticket.getId()), serialize(providerRequest)));
        return new CheckoutPlan(ticket.getId(), ticket.getTotalPrice(), ticket.getCurrency(),
                replacement.getId(), replacement.getIdempotencyKey(), providerRequest, null,
                expiry, rejected.created(), null);
    }

    /**
     * First short transaction of a checkout. Everything written here is committed before the
     * provider is contacted, so a timeout leaves a retryable ticket instead of a rolled-back request
     * whose payment page may already exist at the provider.
     */
    private CheckoutPlan prepareCheckout(Long userId, CreateTicketRequest request) {
        Long scheduleId = request.scheduleId();
        if (!scheduleService.scheduleExists(scheduleId)) {
            throw new ResourceNotFoundException("Schedule", scheduleId);
        }
        OffsetDateTime startTime = scheduleService.getStartTime(scheduleId);
        if (!startTime.isAfter(OffsetDateTime.now())) {
            throw new ConflictException(
                    "Schedule %d already started at %s; tickets cannot be bought for it anymore"
                            .formatted(scheduleId, format(startTime)));
        }
        // Serializes the check-then-create below for this buyer and showtime. The lock lives only
        // for this short transaction, never across the provider call.
        ticketRepository.lockCheckoutPair(checkoutLockKey(userId, scheduleId));

        List<SeatReservationDto> held = seatReservationService.getHeldSeatsForUser(userId, scheduleId);
        if (held.isEmpty()) {
            throw new ConflictException(
                    ("You have no live seat hold in schedule %d; hold seats with POST /api/seat-reservations "
                            + "before checking out").formatted(scheduleId));
        }

        Optional<Ticket> pending = ticketRepository.findFirstByUserIdAndScheduleIdAndStatusOrderByIdDesc(
                userId, scheduleId, TicketStatus.PENDING_PAYMENT);
        if (pending.isPresent()) {
            // Like every other transition, lock the row first and re-check its status: a webhook for
            // this ticket may have changed it while we waited, and must not be overwritten.
            Ticket pendingTicket = ticketRepository.findByIdForUpdate(pending.get().getId())
                    .filter(locked -> locked.getStatus() == TicketStatus.PENDING_PAYMENT)
                    .orElse(null);
            if (pendingTicket != null) {
                CheckoutAttempt attempt = checkoutAttemptRepository
                        .findFirstByTicketIdOrderByIdDesc(pendingTicket.getId())
                        .orElse(null);
                List<SeatReservationDto> liveTicketHolds =
                        seatReservationService.listLiveHeldSeatsOfTicket(pendingTicket.getId());
                boolean noPaymentRecord = attempt == null && pendingTicket.getStripeSessionId() == null;

                if (liveTicketHolds.isEmpty() || noPaymentRecord) {
                    // The holds attached to this pending ticket are gone, or a crashed old checkout
                    // never recorded a payment page. Expire it and let this request create a new one.
                    String staleSessionId = sessionIdOf(pendingTicket, attempt);
                    pendingTicket.markExpired(OffsetDateTime.now());
                    if (attempt != null) {
                        attempt.markAbandoned();
                    }
                    seatReservationService.releaseSeatsOfTicket(pendingTicket.getId());
                    ticketRepository.flush();
                    return createCheckoutPlan(userId, scheduleId, held, staleSessionId);
                }

                // Holds that are not attached to the pending ticket would not be covered by its payment.
                boolean extraHolds = held.stream().anyMatch(reservation -> reservation.ticketId() == null);
                if (extraHolds) {
                    throw new ConflictException(
                            ("A checkout is already pending for schedule %d (ticket %d) and does not cover the seats you "
                                    + "held since; pay or cancel ticket %d first")
                                    .formatted(scheduleId, pendingTicket.getId(), pendingTicket.getId()));
                }
                return existingCheckoutPlan(pendingTicket, attempt);
            }
        }

        return createCheckoutPlan(userId, scheduleId, held, null);
    }

    private CheckoutPlan createCheckoutPlan(Long userId, Long scheduleId,
                                            List<SeatReservationDto> held,
                                            String sessionToExpire) {
        BigDecimal total = seatReservationService.totalPriceOf(held);
        Ticket ticket = ticketRepository.saveAndFlush(new Ticket(
                userId, scheduleId, total, currency, ticketPassService.generateTicketCode()));

        // Bind exactly the priced holds to this ticket and align their expiry with the payment page.
        // Normalize to UTC so the value stored in the attempt payload and the value sent on a retry
        // are byte-for-byte the same instant (OffsetDateTime.equals also compares the offset).
        OffsetDateTime expiresAt = checkoutWindow.expiryFrom(OffsetDateTime.now())
                .withOffsetSameInstant(ZoneOffset.UTC);
        seatReservationService.attachHeldSeatsToTicket(userId, scheduleId,
                held.stream().map(SeatReservationDto::id).toList(), ticket.getId(), expiresAt);

        ScheduleDto schedule = scheduleService.getScheduleById(scheduleId);
        Map<Long, SeatDto> seats = seatsOfSchedule(scheduleId);
        CheckoutSessionRequest providerRequest = new CheckoutSessionRequest(
                ticket.getId(), userId, scheduleId, schedule.movie().title(), total,
                lineItems(held, seats, schedule), expiresAt);

        // Persist before the provider call: a retry must send exactly these parameters with exactly
        // this idempotency key, even if prices, titles or seat rows changed in the meantime.
        CheckoutAttempt attempt = checkoutAttemptRepository.saveAndFlush(new CheckoutAttempt(
                ticket.getId(), newCheckoutKey(ticket.getId()), serialize(providerRequest)));

        return new CheckoutPlan(ticket.getId(), total, currency, attempt.getId(),
                attempt.getIdempotencyKey(), providerRequest, null, expiresAt, true, sessionToExpire);
    }

    private CheckoutPlan existingCheckoutPlan(Ticket ticket, CheckoutAttempt attempt) {
        CheckoutSessionRequest providerRequest = attempt == null
                ? null
                : deserialize(attempt.getRequestPayload());
        String knownSessionId = sessionIdOf(ticket, attempt);
        return new CheckoutPlan(ticket.getId(), ticket.getTotalPrice(), ticket.getCurrency(),
                attempt == null ? null : attempt.getId(),
                attempt == null ? null : attempt.getIdempotencyKey(),
                providerRequest, knownSessionId,
                providerRequest == null ? null : providerRequest.expiresAt(),
                false, null);
    }

    private String sessionIdOf(Ticket ticket, CheckoutAttempt attempt) {
        if (attempt != null && attempt.getProviderSessionId() != null) {
            return attempt.getProviderSessionId();
        }
        return ticket.getStripeSessionId();
    }

    /**
     * Third short transaction of a checkout. Locks the ticket row and stores the provider session
     * only while the ticket is still {@code PENDING_PAYMENT}.
     */
    private CheckoutFinalization finalizeCheckout(CheckoutPlan plan, String sessionId) {
        Ticket ticket = ticketRepository.findByIdForUpdate(plan.ticketId()).orElse(null);
        if (ticket == null) {
            return new CheckoutFinalization(false, null, plan.knownSessionId() == null);
        }
        if (ticket.getStatus() != TicketStatus.PENDING_PAYMENT) {
            markAttemptAbandoned(plan.attemptId());
            boolean expireNewSession = plan.knownSessionId() == null
                    && ticket.getStatus() != TicketStatus.PAID;
            return new CheckoutFinalization(false, ticket.getStatus(), expireNewSession);
        }

        String currentSessionId = ticket.getStripeSessionId();
        if (currentSessionId == null) {
            ticket.setStripeSessionId(sessionId);
        } else if (!currentSessionId.equals(sessionId)) {
            // Another attempt somehow produced a different page for this ticket. Never overwrite the
            // session the webhook is already bound to; drop the new one instead.
            log.error("Checkout for ticket {} produced session {} but the ticket already uses {}; "
                            + "the new session will be expired",
                    ticket.getId(), sessionId, currentSessionId);
            markAttemptAbandoned(plan.attemptId());
            return new CheckoutFinalization(false, ticket.getStatus(), plan.knownSessionId() == null);
        }

        if (plan.attemptId() != null) {
            checkoutAttemptRepository.findByIdForUpdate(plan.attemptId())
                    .ifPresent(attempt -> attempt.markSucceeded(sessionId));
        }
        ticketRepository.flush();
        return new CheckoutFinalization(true, ticket.getStatus(), false);
    }

    private void markAttemptAbandoned(Long attemptId) {
        if (attemptId == null) {
            return;
        }
        checkoutAttemptRepository.findByIdForUpdate(attemptId).ifPresent(CheckoutAttempt::markAbandoned);
    }

    private String serialize(CheckoutSessionRequest request) {
        try {
            return objectMapper.writeValueAsString(request);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not persist the checkout request", ex);
        }
    }

    private CheckoutSessionRequest deserialize(String payload) {
        try {
            return objectMapper.readValue(payload, CheckoutSessionRequest.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not read the persisted checkout request", ex);
        }
    }

    /** Stable per persisted attempt; the ticket id keeps logs readable, the UUID keeps it unique. */
    private static String newCheckoutKey(Long ticketId) {
        return "checkout-%d-%s".formatted(ticketId, UUID.randomUUID());
    }

    private record CheckoutPlan(
            Long ticketId,
            BigDecimal totalPrice,
            String currency,
            Long attemptId,
            String idempotencyKey,
            CheckoutSessionRequest providerRequest,
            String knownSessionId,
            OffsetDateTime requestedExpiresAt,
            boolean created,
            String sessionToExpire
    ) {
    }

    private record CheckoutFinalization(
            boolean finalized,
            TicketStatus status,
            boolean expireSession
    ) {
    }

    // --- reads ---------------------------------------------------------------------------------

    /**
     * @param userId caller
     * @return the caller's tickets, newest first, each with its seats
     */
    @Transactional(readOnly = true)
    public PageResponse<TicketDto> listMyTickets(Long userId, Integer page, Integer size) {
        return listMyTickets(userId, null, page, size);
    }

    /**
     * Server-side filtered listing of the caller's tickets, newest first.
     *
     * @param userId caller
     * @param filter optional filter: {@code ALL} (default), {@code UPCOMING}, {@code PAST}, or
     *               {@code CANCELLED} (case-insensitive)
     * @param page   zero-based page index
     * @param size   page size clamped to {@value #MAX_PAGE_SIZE}
     * @return filtered page of tickets with seats
     * @throws BadRequestException when {@code filter} is not one of the supported values
     */
    @Transactional(readOnly = true)
    public PageResponse<TicketDto> listMyTickets(Long userId, String filter, Integer page, Integer size) {
        String normalizedFilter = parseTicketFilter(filter);
        Pageable pageable = PageRequest.of(
                page == null || page < 0 ? 0 : page,
                size == null || size < 1 ? DEFAULT_PAGE_SIZE : Math.min(size, MAX_PAGE_SIZE),
                Sort.by(Sort.Order.desc("id")));

        Page<Ticket> tickets = switch (normalizedFilter) {
            case "ALL" -> ticketRepository.findByUserId(userId, pageable);
            case "CANCELLED" -> ticketRepository.findByUserIdAndStatusIn(
                    userId, CANCELLED_FILTER_STATUSES, pageable);
            case "UPCOMING", "PAST" -> findMyTicketsByTimeWindow(
                    userId, "UPCOMING".equals(normalizedFilter), pageable);
            default -> throw new BadRequestException(
                    "Unknown ticket filter '%s'; allowed: [ALL, UPCOMING, PAST, CANCELLED]".formatted(filter));
        };
        return PageResponse.of(tickets, toDtos(tickets.getContent()));
    }

    private Page<Ticket> findMyTicketsByTimeWindow(Long userId, boolean upcoming, Pageable pageable) {
        List<Long> candidateSchedules = ticketRepository.findDistinctScheduleIdsByUserIdAndStatusIn(
                userId, ACTIVE_FILTER_STATUSES);
        if (candidateSchedules.isEmpty()) {
            return Page.empty(pageable);
        }
        Map<Long, OffsetDateTime> startTimes = scheduleService.getStartTimes(candidateSchedules);
        OffsetDateTime now = OffsetDateTime.now();
        List<Long> matchingSchedules = candidateSchedules.stream()
                .filter(scheduleId -> {
                    OffsetDateTime start = startTimes.get(scheduleId);
                    if (start == null) {
                        return false;
                    }
                    return upcoming ? !start.isBefore(now) : start.isBefore(now);
                })
                .toList();
        if (matchingSchedules.isEmpty()) {
            return Page.empty(pageable);
        }
        return ticketRepository.findByUserIdAndStatusInAndScheduleIdIn(
                userId, ACTIVE_FILTER_STATUSES, matchingSchedules, pageable);
    }

    private static String parseTicketFilter(String filter) {
        if (filter == null || filter.isBlank()) {
            return "ALL";
        }
        String upper = filter.trim().toUpperCase(Locale.ROOT);
        if (!upper.equals("ALL") && !upper.equals("UPCOMING")
                && !upper.equals("PAST") && !upper.equals("CANCELLED")) {
            throw new BadRequestException(
                    "Unknown ticket filter '%s'; allowed: [ALL, UPCOMING, PAST, CANCELLED]".formatted(filter));
        }
        return upper;
    }

    // --- digital passes & staff check-in -------------------------------------------------------

    /**
     * Generates a cryptographically signed QR pass for a PAID ticket.
     *
     * @param ticketId         ticket to issue a pass for
     * @param requesterId      authenticated caller
     * @param requesterIsAdmin whether the caller has the ADMIN role
     * @return signed pass metadata, deterministic verification code, and QR payload
     * @throws ResourceNotFoundException when no ticket has that id
     * @throws AccessDeniedException     when the ticket belongs to another user and the caller is not ADMIN
     * @throws ConflictException         when the ticket is not PAID
     */
    @Transactional
    public TicketPassDto getTicketPass(Long ticketId, Long requesterId, boolean requesterIsAdmin) {
        Ticket ticket = requireOwnedTicket(ticketId, requesterId, requesterIsAdmin);
        if (ticket.getStatus() != TicketStatus.PAID) {
            throw new ConflictException(
                    "A digital pass is only available for PAID tickets (ticket %d is %s)"
                            .formatted(ticketId, ticket.getStatus()));
        }
        String code = ensureTicketCode(ticket);
        ScheduleDto schedule = scheduleService.getScheduleById(ticket.getScheduleId());
        Map<Long, SeatDto> seats = seatsOfTheater(schedule.theater().id());
        List<TicketSeatDto> ticketSeats = reservationsOf(ticket).stream()
                .map(reservation -> toSeatDto(reservation, seats.get(reservation.seatId())))
                .toList();
        return new TicketPassDto(
                ticket.getId(),
                code,
                ticketPassService.verificationCode(ticket.getId(), code),
                ticketPassService.signPayload(ticket.getId(), code),
                schedule.movie().title(),
                schedule.theater().name(),
                schedule.startTime(),
                ticket.getStatus(),
                ticket.getTotalPrice(),
                ticket.getCurrency(),
                ticketSeats,
                ticket.getPaidAt(),
                ticket.getCheckedInAt());
    }

    /**
     * Verifies a signed QR pass payload or manual ticket code and atomically checks the ticket in.
     *
     * @param request     signed QR payload or ticket code
     * @param staffUserId authenticated ADMIN performing the check-in
     * @return check-in confirmation with seat and showtime details
     * @throws BadRequestException       when input is missing or the HMAC signature is invalid/tampered
     * @throws ResourceNotFoundException when no ticket matches the verified id or ticket code
     * @throws ConflictException         when the ticket is not PAID or has already been checked in
     */
    @Transactional
    public TicketCheckInDto checkInTicket(TicketCheckInRequest request, Long staffUserId) {
        if (request == null) {
            throw new BadRequestException("Either qrPayload or ticketCode must be provided");
        }
        boolean hasQr = request.qrPayload() != null && !request.qrPayload().isBlank();
        boolean hasCode = request.ticketCode() != null && !request.ticketCode().isBlank();
        if (!hasQr && !hasCode) {
            throw new BadRequestException("Either qrPayload or ticketCode must be provided");
        }

        Ticket ticket;
        boolean verifiedBySignature;
        if (hasQr) {
            TicketPassService.VerifiedPassPayload verified = ticketPassService
                    .verifySignedPayload(request.qrPayload())
                    .orElseThrow(() -> new BadRequestException("Invalid or tampered ticket QR pass signature"));
            ticket = ticketRepository.findByIdForUpdate(verified.ticketId())
                    .orElseThrow(() -> new ResourceNotFoundException("Ticket", verified.ticketId()));
            if (ticket.getTicketCode() == null
                    || !verified.ticketCode().equalsIgnoreCase(ticket.getTicketCode())) {
                throw new BadRequestException("Ticket QR pass code does not match ticket record");
            }
            verifiedBySignature = true;
        } else {
            String normalizedCode = request.ticketCode().trim().toUpperCase(Locale.ROOT);
            ticket = ticketRepository.findByTicketCodeForUpdate(normalizedCode)
                    .orElseThrow(() -> new ResourceNotFoundException(
                            "Ticket not found with code " + normalizedCode));
            verifiedBySignature = false;
        }

        if (ticket.getStatus() != TicketStatus.PAID) {
            throw new ConflictException(
                    "Ticket %d cannot be checked in because its status is %s"
                            .formatted(ticket.getId(), ticket.getStatus()));
        }
        if (ticket.isCheckedIn()) {
            throw new ConflictException(
                    "Ticket %d (%s) has already been checked in at %s"
                            .formatted(ticket.getId(), ticket.getTicketCode(), format(ticket.getCheckedInAt())));
        }

        OffsetDateTime now = OffsetDateTime.now();
        ticket.markCheckedIn(staffUserId, now);
        ticketRepository.flush();
        if (ticketsCheckedInCounter != null) {
            ticketsCheckedInCounter.increment();
        }

        ScheduleDto schedule = scheduleService.getScheduleById(ticket.getScheduleId());
        Map<Long, SeatDto> seats = seatsOfTheater(schedule.theater().id());
        List<TicketSeatDto> ticketSeats = reservationsOf(ticket).stream()
                .map(reservation -> toSeatDto(reservation, seats.get(reservation.seatId())))
                .toList();

        log.info("Checked in ticket {} ({}) by staff user {} (verifiedBySignature={})",
                ticket.getId(), ticket.getTicketCode(), staffUserId, verifiedBySignature);
        return new TicketCheckInDto(
                ticket.getId(),
                ticket.getTicketCode(),
                schedule.movie().title(),
                schedule.theater().name(),
                schedule.startTime(),
                ticketSeats.size(),
                ticketSeats,
                ticket.getCheckedInAt(),
                ticket.getCheckedInBy(),
                verifiedBySignature);
    }

    private String ensureTicketCode(Ticket ticket) {
        if (ticket.getTicketCode() == null || ticket.getTicketCode().isBlank()) {
            ticket.setTicketCode(ticketPassService.generateTicketCode());
            ticketRepository.flush();
        }
        return ticket.getTicketCode();
    }

    /**
     * @param ticketId         ticket to read
     * @param requesterId      authenticated caller
     * @param requesterIsAdmin whether the caller has the ADMIN role
     * @return the ticket with its seats
     * @throws ResourceNotFoundException when no ticket has that id
     * @throws AccessDeniedException     when the ticket belongs to another user and the caller is
     *                                   not an ADMIN (403, not a 404 disguise — same decision as
     *                                   the seat reservation module)
     */
    @Transactional(readOnly = true)
    public TicketDto getTicket(Long ticketId, Long requesterId, boolean requesterIsAdmin) {
        return toDto(requireOwnedTicket(ticketId, requesterId, requesterIsAdmin));
    }

    // --- cancellation --------------------------------------------------------------------------

    /**
     * Cancels a ticket using multi-phase transactions so external payment gateway calls
     * ({@code expireCheckoutSession} and {@code refund}) never execute inside a database
     * transaction or while holding a {@code PESSIMISTIC_WRITE} row lock.
     *
     * <ul>
     *   <li>{@code PENDING_PAYMENT} &rarr; Phase 1 cancels the ticket and releases its holds;
     *       Phase 2 expires the Stripe Checkout Session outside the transaction.</li>
     *   <li>{@code PAID} &rarr; Phase 1 validates ownership, cutoff, and remaining refundable
     *       amount under a short row lock; Phase 2 requests the idempotent refund from
     *       {@link PaymentGateway} with no DB transaction/lock held; Phase 3 re-locks the row,
     *       records the refund, marks the ticket REFUNDED, and releases its seats.</li>
     *   <li>anything else (CANCELLED, REFUNDED, EXPIRED) &rarr; 409.</li>
     * </ul>
     *
     * @param ticketId         ticket to cancel
     * @param requesterId      authenticated caller
     * @param requesterIsAdmin whether the caller has the ADMIN role
     * @throws ResourceNotFoundException when no ticket has that id
     * @throws AccessDeniedException     when the ticket belongs to another user and the caller is
     *                                   not an ADMIN
     * @throws ConflictException         when the ticket is already finished, or the cutoff passed
     */
    public void cancelTicket(Long ticketId, Long requesterId, boolean requesterIsAdmin) {
        // Phase 1: short transaction under row lock. No external Stripe calls here.
        CancelPlan plan = Objects.requireNonNull(transactionTemplate.execute(
                status -> prepareCancellation(ticketId, requesterId, requesterIsAdmin)));

        // Phase 2: external gateway calls run completely outside any DB transaction or row lock.
        if (plan.sessionToExpire() != null) {
            expireQuietly(plan.sessionToExpire());
            return;
        }
        if (!plan.refundRequired()) {
            return;
        }
        RefundDto refund = paymentGateway.refund(
                plan.paymentIntentId(),
                plan.refundAmount(),
                refundKey(plan.paymentIntentId(), plan.refundAmount()));

        // Phase 3: short transaction under row lock to record the refund and release seats.
        transactionTemplate.executeWithoutResult(
                status -> finalizePaidCancellation(plan, refund));
    }

    private CancelPlan prepareCancellation(Long ticketId, Long requesterId, boolean requesterIsAdmin) {
        // Locked: a webhook for this ticket may be arriving at the same time. Whichever transaction
        // gets here second sees the status the first one committed, never a stale PENDING_PAYMENT.
        Ticket ticket = requireOwnedTicketForUpdate(ticketId, requesterId, requesterIsAdmin);
        OffsetDateTime now = OffsetDateTime.now();

        return switch (ticket.getStatus()) {
            case PENDING_PAYMENT -> {
                String sessionId = ticket.getStripeSessionId();
                ticket.markCancelled(now);
                // Only the holds attached to this ticket go; other holds of the user stay.
                seatReservationService.releaseSeatsOfTicket(ticketId);
                seatStreamBroker.publishAfterCommit(ticket.getScheduleId(), "TICKET_CANCELLED", List.of());
                ticketRepository.flush();
                log.info("Cancelled pending ticket {} of user {}", ticketId, ticket.getUserId());
                // The buyer may still have the hosted page open; Phase 2 expires it post-commit.
                yield CancelPlan.expirePendingSession(ticketId, sessionId);
            }
            case PAID -> {
                requireBeforeCutoff(ticket, now);
                if (ticket.getStripePaymentIntentId() == null) {
                    throw new ConflictException(
                            ("Ticket %d is paid but carries no payment reference yet; "
                                    + "please retry in a moment").formatted(ticketId));
                }
                BigDecimal remaining = ticket.getTotalPrice().subtract(refundedSoFar(ticketId));
                if (remaining.signum() <= 0) {
                    ticket.markRefunded(now);
                    seatReservationService.releaseSeatsOfTicket(ticketId);
                    seatStreamBroker.publishAfterCommit(ticket.getScheduleId(), "TICKET_REFUNDED", List.of());
                    ticketRepository.flush();
                    incrementRefundedCounter();
                    log.info("Refunded ticket {} of user {} ({} {}, refund already fully refunded)",
                            ticketId, ticket.getUserId(), ticket.getTotalPrice(), ticket.getCurrency());
                    yield CancelPlan.completed();
                }
                yield CancelPlan.refundPaidTicket(
                        ticket.getId(),
                        ticket.getUserId(),
                        ticket.getStripePaymentIntentId(),
                        remaining,
                        ticket.getTotalPrice(),
                        ticket.getCurrency());
            }
            default -> throw new ConflictException(
                    "Ticket %d is already %s and cannot be cancelled".formatted(ticketId, ticket.getStatus()));
        };
    }

    private void finalizePaidCancellation(CancelPlan plan, RefundDto refund) {
        Ticket ticket = ticketRepository.findByIdForUpdate(plan.ticketId())
                .orElseThrow(() -> new ResourceNotFoundException("Ticket", plan.ticketId()));
        if (ticket.getStatus() == TicketStatus.REFUNDED) {
            // A charge.refunded webhook or concurrent cancellation already finalized the refund.
            seatReservationService.releaseSeatsOfTicket(ticket.getId());
            ticketRepository.flush();
            return;
        }
        if (ticket.getStatus() != TicketStatus.PAID) {
            throw new ConflictException(
                    "Ticket %d is already %s and cannot be cancelled".formatted(ticket.getId(), ticket.getStatus()));
        }
        OffsetDateTime now = OffsetDateTime.now();
        BigDecimal remaining = ticket.getTotalPrice().subtract(refundedSoFar(ticket.getId()));
        BigDecimal amountToRecord = remaining.signum() > 0 ? remaining.min(plan.refundAmount()) : BigDecimal.ZERO;
        recordRefund(ticket, amountToRecord, now);
        ticket.markRefunded(now);
        seatReservationService.releaseSeatsOfTicket(ticket.getId());
        seatStreamBroker.publishAfterCommit(ticket.getScheduleId(), "TICKET_REFUNDED", List.of());
        ticketRepository.flush();
        incrementRefundedCounter();
        log.info("Refunded ticket {} of user {} ({} {}, refund {})",
                ticket.getId(), ticket.getUserId(), ticket.getTotalPrice(), ticket.getCurrency(),
                refund == null ? "already fully refunded" : refund.refundId());
    }

    private record CancelPlan(
            Long ticketId,
            Long userId,
            String sessionToExpire,
            boolean refundRequired,
            String paymentIntentId,
            BigDecimal refundAmount,
            BigDecimal totalPrice,
            String currency
    ) {
        static CancelPlan completed() {
            return new CancelPlan(null, null, null, false, null, null, null, null);
        }

        static CancelPlan expirePendingSession(Long ticketId, String sessionId) {
            return new CancelPlan(ticketId, null, sessionId, false, null, null, null, null);
        }

        static CancelPlan refundPaidTicket(Long ticketId, Long userId, String paymentIntentId,
                                           BigDecimal refundAmount, BigDecimal totalPrice, String currency) {
            return new CancelPlan(ticketId, userId, null, true, paymentIntentId, refundAmount, totalPrice, currency);
        }
    }

    private void requireBeforeCutoff(Ticket ticket, OffsetDateTime now) {
        OffsetDateTime start = scheduleService.getStartTime(ticket.getScheduleId());
        OffsetDateTime cutoff = start.minusHours(cancellationCutoffHours);
        if (!now.isBefore(cutoff)) {
            throw new ConflictException(
                    ("Ticket %d can no longer be cancelled: the cancellation cutoff of %d hour(s) before the "
                            + "showtime passed at %s (the showtime starts at %s)")
                            .formatted(ticket.getId(), cancellationCutoffHours, format(cutoff), format(start)));
        }
    }

    // --- webhook state machine -----------------------------------------------------------------

    /**
     * Applies one verified payment event. Safe to call repeatedly with the same event: each
     * transition only fires from its expected source status, so a Stripe redelivery is a no-op.
     * Compensating refunds execute outside database transactions and row locks using a multi-phase
     * {@link TransactionTemplate} flow.
     *
     * @param event verified event
     * @return a short description of what happened, for the endpoint's log and answer
     */
    public String applyPaymentEvent(PaymentEvent event) {
        return switch (event.type()) {
            case PaymentEvent.CHECKOUT_SESSION_COMPLETED,
                 PaymentEvent.CHECKOUT_SESSION_ASYNC_PAYMENT_SUCCEEDED -> applyCompleted(event);
            case PaymentEvent.CHECKOUT_SESSION_EXPIRED ->
                    Objects.requireNonNull(transactionTemplate.execute(
                            status -> applyTerminal(event, TicketStatus.EXPIRED, "session expired")));
            case PaymentEvent.CHECKOUT_SESSION_ASYNC_PAYMENT_FAILED ->
                    Objects.requireNonNull(transactionTemplate.execute(
                            status -> applyTerminal(event, TicketStatus.CANCELLED, "payment failed")));
            // A card decline can be retried on the same hosted Checkout page. Do not release its
            // seats until the session expires or a terminal async failure is reported.
            case PaymentEvent.PAYMENT_INTENT_PAYMENT_FAILED -> "ignored: payment attempt can be retried";
            case PaymentEvent.CHARGE_REFUNDED ->
                    Objects.requireNonNull(transactionTemplate.execute(status -> applyRefunded(event)));
            default -> {
                log.debug("Ignoring unhandled payment event type {} ({})", event.type(), event.id());
                yield "ignored: unhandled event type " + event.type();
            }
        };
    }

    private String applyCompleted(PaymentEvent event) {
        // Phase 1: short transaction under row lock. Confirms the ticket in the happy path or
        // produces a CompensatingRefundPlan without making any external gateway call inside the lock.
        CompletedDecision decision = Objects.requireNonNull(transactionTemplate.execute(
                status -> evaluateOrConfirmCompleted(event)));
        if (decision.refundPlan() == null) {
            return decision.result();
        }
        return refundPaymentWithoutSeats(decision.refundPlan(), event);
    }

    private CompletedDecision evaluateOrConfirmCompleted(PaymentEvent event) {
        Optional<Ticket> found = findTicketOf(event);
        if (found.isEmpty()) {
            return CompletedDecision.done(notFound(event));
        }
        Ticket ticket = found.get();
        if (ticket.getStatus() == TicketStatus.PAID) {
            // Redelivery of an event that was already applied.
            log.debug("Ticket {} is already PAID; event {} changes nothing", ticket.getId(), event.id());
            return CompletedDecision.done("ignored: ticket %d is already PAID".formatted(ticket.getId()));
        }
        if (ticket.getStatus() == TicketStatus.REFUNDED) {
            // The money was already given back; a late completed event must not refund it again.
            log.debug("Ticket {} is already REFUNDED; event {} changes nothing", ticket.getId(), event.id());
            return CompletedDecision.done("ignored: ticket %d is already REFUNDED".formatted(ticket.getId()));
        }
        if (ticket.getStatus().isFinal()) {
            // The buyer cancelled or the session expired, but a payment still landed. Most likely
            // the checkout page was open when the cancellation happened. The money cannot buy a
            // ticket, so it is refunded automatically instead of being kept or left for a human.
            if (!"paid".equalsIgnoreCase(event.paymentStatus())) {
                log.info("Ticket {} is {} and event {} is not paid; nothing to refund",
                        ticket.getId(), ticket.getStatus(), event.id());
                return CompletedDecision.done("ignored: ticket %d is %s and the payment is not completed"
                        .formatted(ticket.getId(), ticket.getStatus()));
            }
            log.warn("Payment succeeded for {} ticket {}; refunding it automatically (event {})",
                    ticket.getStatus(), ticket.getId(), event.id());
            return prepareCompensatingRefund(ticket, event,
                    "the ticket was already " + ticket.getStatus(), null);
        }

        // checkout.session.completed can arrive for delayed methods while the session is still
        // unpaid; only Stripe's "paid" value means the money is actually there.
        if (!"paid".equalsIgnoreCase(event.paymentStatus())) {
            log.warn("Event {} reports payment_status={} for ticket {}; leaving it PENDING_PAYMENT",
                    event.id(), event.paymentStatus(), ticket.getId());
            return CompletedDecision.done(
                    "ignored: payment not completed (payment_status=%s)".formatted(event.paymentStatus()));
        }

        // Never let an event for one Checkout Session pay a different session's ticket. The ticket
        // id in metadata is a lookup hint, not proof that this session belongs to it.
        if (event.sessionId() != null
                && ticket.getStripeSessionId() != null
                && !event.sessionId().equals(ticket.getStripeSessionId())) {
            log.error("Event {} is for session {} but ticket {} was opened with session {}; ignoring it",
                    event.id(), event.sessionId(), ticket.getId(), ticket.getStripeSessionId());
            return CompletedDecision.done("ignored: session %s does not match ticket %d"
                    .formatted(event.sessionId(), ticket.getId()));
        }

        // The amount and currency must be exactly what this ticket was priced at. A mismatch means
        // the payment cannot buy this ticket, so a captured charge is refunded rather than kept.
        if (event.amountTotal() != null && event.currency() != null) {
            long expectedAmount = toMinorUnits(ticket.getTotalPrice(), ticket.getCurrency());
            if (event.amountTotal() != expectedAmount
                    || !event.currency().equalsIgnoreCase(ticket.getCurrency())) {
                log.error("Event {} paid {} {} but ticket {} costs {} {}; refunding the payment",
                        event.id(), event.amountTotal(), event.currency(),
                        ticket.getId(), ticket.getTotalPrice(), ticket.getCurrency());
                if (event.paymentIntentId() == null) {
                    return CompletedDecision.done(manualFollowUp(ticket, event, "amount/currency mismatch"));
                }
                return prepareCompensatingRefund(ticket, event, "amount/currency mismatch",
                        fromMinorUnits(event.amountTotal(), event.currency()));
            }
        }

        // A paid ticket needs its payment intent: without it the buyer could never be refunded.
        if (event.paymentIntentId() == null) {
            return CompletedDecision.done(manualFollowUp(ticket, event, "no payment intent id"));
        }

        // Are ALL the seats this ticket was priced for still held? Asked before anything is written,
        // so the ticket is never left PAID on a payment this server cannot fully deliver. Checking
        // instead of catching the ConflictException of confirmSeatsOfTicket is deliberate: an
        // exception crossing that inner @Transactional boundary would mark the whole transaction
        // rollback-only, and the compensating refund below could then not be committed at all.
        List<SeatReservationDto> attached = seatReservationService.listReservationsOfTicket(ticket.getId());
        List<SeatReservationDto> live = seatReservationService.listLiveHeldSeatsOfTicket(ticket.getId());
        if (attached.isEmpty() || live.size() != attached.size()) {
            return prepareCompensatingRefund(ticket, event, "the seat holds are gone", null);
        }

        ensureTicketCode(ticket);
        ticket.markPaid(event.paymentIntentId(), OffsetDateTime.now());
        if (ticket.getStripeSessionId() == null && event.sessionId() != null) {
            // Only fill a missing reference; never overwrite the session this ticket was opened
            // with, because that is what binds the next event to the right ticket.
            ticket.setStripeSessionId(event.sessionId());
        }
        ticketRepository.flush();
        seatReservationService.confirmSeatsOfTicket(ticket.getId());
        seatStreamBroker.publishAfterCommit(ticket.getScheduleId(), "PAYMENT_CONFIRMED", List.of());
        if (ticketsPaidCounter != null) {
            ticketsPaidCounter.increment();
        }
        log.info("Ticket {} is PAID and its seats are CONFIRMED (event {})", ticket.getId(), event.id());
        return CompletedDecision.done("applied: ticket %d is PAID".formatted(ticket.getId()));
    }

    private CompletedDecision prepareCompensatingRefund(Ticket ticket, PaymentEvent event, String reason,
                                                        BigDecimal amountOverride) {
        String paymentIntentId = event.paymentIntentId() != null
                ? event.paymentIntentId()
                : ticket.getStripePaymentIntentId();
        if (paymentIntentId == null) {
            return CompletedDecision.done(manualFollowUp(ticket, event, reason + " and no payment intent id"));
        }
        BigDecimal refundAmount = amountOverride != null
                ? amountOverride
                : event.amountTotal() != null && event.currency() != null
                        ? fromMinorUnits(event.amountTotal(), event.currency())
                        : ticket.getTotalPrice();
        return CompletedDecision.needsRefund(new CompensatingRefundPlan(
                ticket.getId(), paymentIntentId, refundAmount, reason));
    }

    /**
     * Safety net for money that arrives when the ticket cannot be delivered — the seats are gone,
     * the ticket was already cancelled or expired, or the amount/currency does not match.
     *
     * <p><strong>Runs outside database transactions and row locks:</strong> Phase 2 requests the
     * idempotent refund from {@link PaymentGateway}; Phase 3 opens a short transaction under row
     * lock to record the refund, flip the ticket to {@code REFUNDED}, and release any seats.
     *
     * <p>The refund call is deliberately not caught: a
     * {@link com.example.moviereservation.common.ServiceUnavailableException} propagates so the
     * webhook answers 5xx and Stripe redelivers later with the exact same idempotency key.
     */
    private String refundPaymentWithoutSeats(CompensatingRefundPlan plan, PaymentEvent event) {
        // Phase 2: external refund call outside any DB transaction or row lock.
        // The key is stable per payment and amount: if Stripe succeeded but Phase 3 failed,
        // the redelivered event asks for the same refund and Stripe returns the original one
        // instead of moving the money a second time.
        RefundDto refund = paymentGateway.refund(
                plan.paymentIntentId(),
                plan.refundAmount(),
                refundKey(plan.paymentIntentId(), plan.refundAmount()));

        // Phase 3: short transaction under row lock to persist the refund and release seats.
        return Objects.requireNonNull(transactionTemplate.execute(
                status -> finalizeCompensatingRefund(plan, event, refund)));
    }

    private String finalizeCompensatingRefund(CompensatingRefundPlan plan, PaymentEvent event, RefundDto refund) {
        Optional<Ticket> found = ticketRepository.findByIdForUpdate(plan.ticketId());
        if (found.isEmpty()) {
            return notFound(event);
        }
        Ticket ticket = found.get();
        if (ticket.getStatus() == TicketStatus.REFUNDED
                && refundedSoFar(ticket.getId()).compareTo(plan.refundAmount()) >= 0) {
            return "ignored: ticket %d is already REFUNDED".formatted(ticket.getId());
        }
        ticket.setStripePaymentIntentId(plan.paymentIntentId());
        if (ticket.getStripeSessionId() == null && event.sessionId() != null) {
            ticket.setStripeSessionId(event.sessionId());
        }
        OffsetDateTime now = OffsetDateTime.now();
        // Compensating refunds can occur before the normal PAID transition. Preserve the capture
        // timestamp for historical gross reporting when the amount/currency match this ticket.
        if (event.currency() != null && event.currency().equalsIgnoreCase(ticket.getCurrency())
                && plan.refundAmount().compareTo(ticket.getTotalPrice()) == 0) {
            ticket.recordCapturedAt(now);
        }
        BigDecimal delta = plan.refundAmount().subtract(refundedSoFar(ticket.getId()));
        if (delta.signum() > 0) {
            recordRefund(ticket, delta, now);
        }
        ticket.markRefunded(now);
        releaseEverythingOf(ticket);
        seatStreamBroker.publishAfterCommit(ticket.getScheduleId(), "TICKET_REFUNDED", List.of());
        ticketRepository.flush();
        incrementRefundedCounter();
        log.warn("Ticket {} cannot be delivered ({}); refunded {} {} in full (refund {}, event {})",
                ticket.getId(), plan.reason(), plan.refundAmount(), ticket.getCurrency(),
                refund.refundId(), event.id());
        return ("refunded: ticket %d cannot be delivered (%s), so the payment was refunded in full")
                .formatted(ticket.getId(), plan.reason());
    }

    private record CompensatingRefundPlan(
            Long ticketId,
            String paymentIntentId,
            BigDecimal refundAmount,
            String reason
    ) {
    }

    private record CompletedDecision(
            String result,
            CompensatingRefundPlan refundPlan
    ) {
        static CompletedDecision done(String result) {
            return new CompletedDecision(result, null);
        }

        static CompletedDecision needsRefund(CompensatingRefundPlan plan) {
            return new CompletedDecision(null, plan);
        }
    }

    private String manualFollowUp(Ticket ticket, PaymentEvent event, String reason) {
        log.error("Payment event {} completed ticket {} but {}; the charge cannot be refunded automatically, "
                        + "manual follow-up needed (ticket left {})",
                event.id(), ticket.getId(), reason, ticket.getStatus());
        return ("manual-follow-up: ticket %d cannot be delivered (%s) and carries no payment intent id; "
                + "it was left %s and has to be refunded by hand")
                .formatted(ticket.getId(), reason, ticket.getStatus());
    }

    private String applyTerminal(PaymentEvent event, TicketStatus target, String reason) {
        Optional<Ticket> found = findTicketOf(event);
        if (found.isEmpty()) {
            return notFound(event);
        }
        Ticket ticket = found.get();
        if (!ticket.getStatus().isPending()) {
            log.debug("Ticket {} is {}; event {} ({}) changes nothing", ticket.getId(), ticket.getStatus(),
                    event.id(), event.type());
            return "ignored: ticket %d is %s".formatted(ticket.getId(), ticket.getStatus());
        }
        OffsetDateTime now = OffsetDateTime.now();
        if (target == TicketStatus.EXPIRED) {
            ticket.markExpired(now);
        } else {
            ticket.markCancelled(now);
        }
        releaseEverythingOf(ticket);
        seatStreamBroker.publishAfterCommit(
                ticket.getScheduleId(),
                target == TicketStatus.EXPIRED ? "TICKET_EXPIRED" : "TICKET_CANCELLED",
                List.of());
        ticketRepository.flush();
        log.info("Ticket {} is {} ({}, event {})", ticket.getId(), target, reason, event.id());
        return "applied: ticket %d is %s".formatted(ticket.getId(), target);
    }

    private String applyRefunded(PaymentEvent event) {
        Optional<Ticket> found = findTicketOf(event);
        if (found.isEmpty()) {
            return notFound(event);
        }
        Ticket ticket = found.get();
        if (ticket.getStatus() != TicketStatus.PAID && ticket.getStatus() != TicketStatus.REFUNDED) {
            log.warn("Refund event {} for ticket {} which is {}", event.id(), ticket.getId(), ticket.getStatus());
            return "ignored: ticket %d is %s".formatted(ticket.getId(), ticket.getStatus());
        }
        if (event.currency() != null && !event.currency().equalsIgnoreCase(ticket.getCurrency())) {
            log.error("Refund event {} currency {} differs from ticket {} currency {}",
                    event.id(), event.currency(), ticket.getId(), ticket.getCurrency());
            return "ignored: refund currency mismatch";
        }
        BigDecimal cumulative = event.amountRefunded() == null
                ? ticket.getTotalPrice()
                : fromMinorUnits(event.amountRefunded(), ticket.getCurrency());
        BigDecimal delta = cumulative.subtract(refundedSoFar(ticket.getId()));
        if (delta.signum() <= 0) {
            return "ignored: refund already recorded for ticket %d".formatted(ticket.getId());
        }
        OffsetDateTime now = OffsetDateTime.now();
        recordRefund(ticket, delta, now);
        if (event.amount() != null && event.amountRefunded() != null
                && event.amountRefunded() < event.amount()) {
            log.info("Partial refund for ticket {} ({}/{} minor units); ticket stays PAID",
                    ticket.getId(), event.amountRefunded(), event.amount());
            return "applied: partial refund for ticket %d, still PAID".formatted(ticket.getId());
        }
        ticket.markRefunded(now);
        releaseEverythingOf(ticket);
        seatStreamBroker.publishAfterCommit(ticket.getScheduleId(), "TICKET_REFUNDED", List.of());
        ticketRepository.flush();
        incrementRefundedCounter();
        log.info("Ticket {} is REFUNDED and its seats are released (event {})", ticket.getId(), event.id());
        return "applied: ticket %d is REFUNDED".formatted(ticket.getId());
    }

    private void incrementRefundedCounter() {
        if (ticketsRefundedCounter != null) {
            ticketsRefundedCounter.increment();
        }
    }

    private BigDecimal refundedSoFar(Long ticketId) {
        BigDecimal amount = refundRepository.sumForTicket(ticketId);
        return amount == null ? BigDecimal.ZERO : amount;
    }

    private void recordRefund(Ticket ticket, BigDecimal amount, OffsetDateTime now) {
        if (amount.signum() > 0) {
            refundRepository.saveAndFlush(new TicketRefund(ticket.getId(), amount, now));
        }
    }

    /** Frees the seats attached to this ticket; the buyer's other holds are not this ticket's. */
    private void releaseEverythingOf(Ticket ticket) {
        seatReservationService.releaseSeatsOfTicket(ticket.getId());
    }

    private String notFound(PaymentEvent event) {
        // Answering 2xx anyway: a delivery this server cannot match (another environment's data,
        // a ticket that was purged) must not make Stripe retry forever.
        log.warn("No ticket matches payment event {} ({}, session={}, paymentIntent={})",
                event.id(), event.type(), event.sessionId(), event.paymentIntentId());
        return "ignored: no ticket matches event " + event.id();
    }

    /**
     * ticket id from the event, else the unique session id, else the payment intent. Every lookup
     * takes a row lock, so a redelivery racing the first delivery waits for it and then sees the
     * resulting status instead of applying the same transition twice.
     */
    private Optional<Ticket> findTicketOf(PaymentEvent event) {
        if (event.ticketId() != null) {
            Optional<Ticket> byId = ticketRepository.findByIdForUpdate(event.ticketId());
            if (byId.isPresent()) {
                return byId;
            }
        }
        if (event.sessionId() != null) {
            Optional<Ticket> bySession = ticketRepository.findByStripeSessionIdForUpdate(event.sessionId());
            if (bySession.isPresent()) {
                return bySession;
            }
        }
        if (event.paymentIntentId() != null) {
            return ticketRepository.findByStripePaymentIntentIdForUpdate(event.paymentIntentId())
                    .stream().findFirst();
        }
        return Optional.empty();
    }

    // --- internals -----------------------------------------------------------------------------

    private Ticket requireOwnedTicket(Long ticketId, Long requesterId, boolean requesterIsAdmin) {
        Ticket ticket = ticketRepository.findById(ticketId)
                .orElseThrow(() -> new ResourceNotFoundException("Ticket", ticketId));
        if (!requesterIsAdmin && !ticket.isOwnedBy(requesterId)) {
            throw new AccessDeniedException("Ticket %d belongs to another user".formatted(ticketId));
        }
        return ticket;
    }

    private Ticket requireOwnedTicketForUpdate(Long ticketId, Long requesterId, boolean requesterIsAdmin) {
        Ticket ticket = ticketRepository.findByIdForUpdate(ticketId)
                .orElseThrow(() -> new ResourceNotFoundException("Ticket", ticketId));
        if (!requesterIsAdmin && !ticket.isOwnedBy(requesterId)) {
            throw new AccessDeniedException("Ticket %d belongs to another user".formatted(ticketId));
        }
        return ticket;
    }

    /**
     * Stable transaction-scoped lock key for one buyer's checkout in one schedule. Collisions only
     * make two unrelated checkouts wait for each other; they never mix data.
     */
    private static long checkoutLockKey(Long userId, Long scheduleId) {
        return (userId << 32) ^ scheduleId;
    }

    /**
     * Idempotency key for one refund request, stable across retries of the same refund.
     *
     * <p>It is derived from the Stripe payment intent (globally unique within the Stripe account)
     * and the amount, never from the local ticket id. Ticket ids restart in every database, so a
     * ticket-based key collides with an earlier, different refund whenever a database is reset or
     * restored, or several environments share one Stripe account; Stripe then refuses the refund.
     * Including the amount keeps two genuinely different refunds of one payment apart.
     */
    static String refundKey(String paymentIntentId, BigDecimal amount) {
        return "refund-%s-%s".formatted(paymentIntentId, amount.stripTrailingZeros().toPlainString());
    }

    /** Best-effort expiry used after a checkout or cancellation transaction has committed. */
    private void expireQuietly(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        try {
            paymentGateway.expireCheckoutSession(sessionId);
        } catch (RuntimeException ex) {
            log.warn("Checkout Session {} could not be expired; a late payment will be refunded by the webhook",
                    sessionId, ex);
        }
    }

    /** Converts a major-unit amount to Stripe's minor unit for that ticket's currency. */
    private static long toMinorUnits(BigDecimal amount, String currencyCode) {
        return amount.setScale(fractionDigitsOf(currencyCode), RoundingMode.HALF_UP)
                .movePointRight(fractionDigitsOf(currencyCode))
                .longValueExact();
    }

    /** Converts a Stripe minor-unit amount back to the major unit used by tickets. */
    private static BigDecimal fromMinorUnits(long amount, String currencyCode) {
        return BigDecimal.valueOf(amount)
                .movePointLeft(fractionDigitsOf(currencyCode))
                .setScale(2, RoundingMode.HALF_UP);
    }

    private static int fractionDigitsOf(String currencyCode) {
        int fractionDigits;
        try {
            fractionDigits = Currency.getInstance(currencyCode.toUpperCase()).getDefaultFractionDigits();
        } catch (IllegalArgumentException ex) {
            fractionDigits = 2;
        }
        return fractionDigits < 0 ? 2 : fractionDigits;
    }

    /**
     * Package-private so {@link ReportService} can present the admin ticket list with exactly the
     * same shape (and the same seat resolution) as {@code /api/tickets/me}, instead of growing a
     * second, drifting mapping for admins.
     */
    TicketDto toDto(Ticket ticket) {
        ScheduleDto schedule = scheduleService.getScheduleById(ticket.getScheduleId());
        Map<Long, SeatDto> seats = seatsOfSchedule(ticket.getScheduleId());
        return toDto(ticket, schedule, seats, reservationsOf(ticket));
    }

    /** Page-level mapping: one reservation query plus one schedule/seat-grid lookup per distinct show. */
    List<TicketDto> toDtos(List<Ticket> tickets) {
        if (tickets.isEmpty()) {
            return List.of();
        }
        Map<Long, List<SeatReservationDto>> reservations = seatReservationService.listReservationsOfTickets(
                tickets.stream().map(Ticket::getId).toList());
        Map<Long, ScheduleDto> schedules = new HashMap<>();
        Map<Long, Map<Long, SeatDto>> seatGrids = new HashMap<>();
        return tickets.stream().map(ticket -> {
            ScheduleDto schedule = schedules.computeIfAbsent(ticket.getScheduleId(), scheduleService::getScheduleById);
            Map<Long, SeatDto> seats = seatGrids.computeIfAbsent(schedule.theater().id(),
                    this::seatsOfTheater);
            return toDto(ticket, schedule, seats, reservations.getOrDefault(ticket.getId(), List.of()));
        }).toList();
    }

    private TicketDto toDto(Ticket ticket, ScheduleDto schedule, Map<Long, SeatDto> seats,
                            List<SeatReservationDto> reservations) {
        List<TicketSeatDto> ticketSeats = reservations.stream()
                .map(reservation -> toSeatDto(reservation, seats.get(reservation.seatId())))
                .toList();
        return new TicketDto(
                ticket.getId(),
                ticket.getUserId(),
                ticket.getScheduleId(),
                schedule.movie().title(),
                schedule.startTime(),
                ticket.getStatus(),
                ticket.getTotalPrice(),
                ticket.getCurrency(),
                ticketSeats.size(),
                ticketSeats,
                ticket.getCreatedAt(),
                ticket.getPaidAt(),
                ticket.getCancelledAt(),
                ticket.getTicketCode(),
                ticket.getCheckedInAt());
    }

    /** The seats a ticket shows: the rows attached to it at checkout ({@code ticket_id}). */
    private List<SeatReservationDto> reservationsOf(Ticket ticket) {
        return seatReservationService.listReservationsOfTicket(ticket.getId());
    }

    private static TicketSeatDto toSeatDto(SeatReservationDto reservation, SeatDto seat) {
        return new TicketSeatDto(
                reservation.id(),
                reservation.seatId(),
                seat == null ? null : seat.rowLabel(),
                seat == null ? 0 : seat.seatNumber(),
                seat == null ? null : seat.type(),
                reservation.price(),
                reservation.status());
    }

    private List<CheckoutLineItem> lineItems(List<SeatReservationDto> held,
                                             Map<Long, SeatDto> seats,
                                             ScheduleDto schedule) {
        List<CheckoutLineItem> items = new ArrayList<>(held.size());
        for (SeatReservationDto reservation : held) {
            SeatDto seat = seats.get(reservation.seatId());
            String label = seat == null
                    ? "Seat #" + reservation.seatId()
                    : "Seat %s%d (%s)".formatted(seat.rowLabel(), seat.seatNumber(), seat.type());
            items.add(new CheckoutLineItem(
                    label,
                    "%s - %s, %s".formatted(schedule.movie().title(), schedule.theater().name(),
                            format(schedule.startTime())),
                    reservation.price()));
        }
        return items;
    }

    private Map<Long, SeatDto> seatsOfSchedule(Long scheduleId) {
        return seatsOfTheater(scheduleService.getTheaterId(scheduleId));
    }

    private Map<Long, SeatDto> seatsOfTheater(Long theaterId) {
        Map<Long, SeatDto> seats = new LinkedHashMap<>();
        for (SeatDto seat : theaterService.listSeats(theaterId)) {
            seats.put(seat.id(), seat);
        }
        return seats;
    }

    private static String format(OffsetDateTime value) {
        return DateTimeFormatter.ISO_INSTANT.format(value);
    }
}
