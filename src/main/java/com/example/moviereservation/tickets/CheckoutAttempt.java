package com.example.moviereservation.tickets;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.OffsetDateTime;

/**
 * One persisted request to the payment provider for a ticket.
 *
 * <p>It exists because provider calls must not run inside the checkout transaction: the row is
 * committed first, the provider is called with {@link #idempotencyKey}, and a short second
 * transaction stores the session id. If the provider times out after creating a session, the retry
 * sends the same key and the same {@link #requestPayload} and receives the original session.
 */
@Entity
@Table(name = "checkout_attempts")
class CheckoutAttempt {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "ticket_id", nullable = false)
    private Long ticketId;

    @Column(name = "idempotency_key", nullable = false, unique = true, length = 255)
    private String idempotencyKey;

    /** Serialized {@link CheckoutSessionRequest}; never rebuilt from mutable seats or prices. */
    @Column(name = "request_payload", nullable = false, columnDefinition = "text")
    private String requestPayload;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private CheckoutAttemptStatus status;

    @Column(name = "provider_session_id", length = 255)
    private String providerSessionId;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected CheckoutAttempt() {
        // for JPA
    }

    CheckoutAttempt(Long ticketId, String idempotencyKey, String requestPayload) {
        this.ticketId = ticketId;
        this.idempotencyKey = idempotencyKey;
        this.requestPayload = requestPayload;
        this.status = CheckoutAttemptStatus.PENDING;
    }

    @PrePersist
    void onCreate() {
        OffsetDateTime now = OffsetDateTime.now();
        if (createdAt == null) {
            createdAt = now;
        }
        updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = OffsetDateTime.now();
    }

    void markSucceeded(String sessionId) {
        this.status = CheckoutAttemptStatus.SUCCEEDED;
        this.providerSessionId = sessionId;
    }

    void markAbandoned() {
        this.status = CheckoutAttemptStatus.ABANDONED;
    }

    Long getId() {
        return id;
    }

    Long getTicketId() {
        return ticketId;
    }

    String getIdempotencyKey() {
        return idempotencyKey;
    }

    String getRequestPayload() {
        return requestPayload;
    }

    CheckoutAttemptStatus getStatus() {
        return status;
    }

    String getProviderSessionId() {
        return providerSessionId;
    }
}
