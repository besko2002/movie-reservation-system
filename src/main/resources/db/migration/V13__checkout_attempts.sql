-- V13: persisted payment-provider checkout attempts (checkout outside the booking lock).
--
-- The row is written and committed before the provider call, so a timeout or lost response can be
-- retried with the same idempotency key and the same request payload instead of opening a second
-- payable page. Only the tickets module reads this table.
CREATE TABLE checkout_attempts (
    id                  BIGSERIAL PRIMARY KEY,
    ticket_id           BIGINT       NOT NULL REFERENCES tickets(id) ON DELETE CASCADE,
    idempotency_key     VARCHAR(255) NOT NULL UNIQUE,
    -- Serialized CheckoutSessionRequest: stable ticket/user/schedule/prices/line items/expiry.
    request_payload     TEXT         NOT NULL,
    status              VARCHAR(20)  NOT NULL CHECK (status IN ('PENDING', 'SUCCEEDED', 'ABANDONED')),
    provider_session_id VARCHAR(255),
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE INDEX idx_checkout_attempts_ticket ON checkout_attempts (ticket_id);
