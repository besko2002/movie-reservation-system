package com.example.moviereservation.security;

import com.example.moviereservation.common.TooManyRequestsException;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Unit tests for {@link BookingRateLimiter} protecting seat holds and ticket checkouts. */
class BookingRateLimiterTest {

    @Test
    void seatHoldsAreRateLimitedPerUserAndResetAfterWindow() {
        MutableClock clock = new MutableClock();
        BookingRateLimiter limiter = new BookingRateLimiter(2, 10, 2, 10, Duration.ofSeconds(60), clock);

        limiter.checkSeatHold(1L, "10.0.0.1");
        limiter.checkSeatHold(1L, "10.0.0.1");
        assertThatThrownBy(() -> limiter.checkSeatHold(1L, "10.0.0.1"))
                .isInstanceOf(TooManyRequestsException.class);

        // Another user on the same IP is unaffected while under the IP ceiling
        assertThatCode(() -> limiter.checkSeatHold(2L, "10.0.0.1")).doesNotThrowAnyException();

        // Advancing past the window clears user 1's bucket
        clock.advance(Duration.ofSeconds(61));
        assertThatCode(() -> limiter.checkSeatHold(1L, "10.0.0.1")).doesNotThrowAnyException();
    }

    @Test
    void checkoutsAreRateLimitedPerIpAcrossUsers() {
        MutableClock clock = new MutableClock();
        BookingRateLimiter limiter = new BookingRateLimiter(10, 10, 5, 2, Duration.ofSeconds(60), clock);

        limiter.checkCheckout(1L, "203.0.113.5");
        limiter.checkCheckout(2L, "203.0.113.5");
        assertThatThrownBy(() -> limiter.checkCheckout(3L, "203.0.113.5"))
                .isInstanceOf(TooManyRequestsException.class);

        assertThatCode(() -> limiter.checkCheckout(3L, "203.0.113.6")).doesNotThrowAnyException();
    }

    private static final class MutableClock extends Clock {
        private Instant instant = Instant.parse("2026-06-01T12:00:00Z");

        void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return instant; }
    }
}
