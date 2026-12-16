package com.example.moviereservation.security;

import com.example.moviereservation.common.TooManyRequestsException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-instance rate limiter protecting seat-hold and checkout endpoints against seat-hold griefing
 * and checkout flooding. Uses fixed sliding-start buckets keyed by authenticated user id and remote
 * IP, matching {@code AuthRateLimiter}. For multi-replica deployments, pair with a shared gateway
 * rate limiter.
 */
@Component
public class BookingRateLimiter {

    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private final AtomicLong requests = new AtomicLong();
    private final Clock clock;
    private final int seatHoldsPerUser;
    private final int seatHoldsPerIp;
    private final int checkoutsPerUser;
    private final int checkoutsPerIp;
    private final long windowMillis;

    @Autowired
    public BookingRateLimiter(
            @Value("${app.security.seat-holds-per-user:30}") int seatHoldsPerUser,
            @Value("${app.security.seat-holds-per-ip:300}") int seatHoldsPerIp,
            @Value("${app.security.checkouts-per-user:20}") int checkoutsPerUser,
            @Value("${app.security.checkouts-per-ip:300}") int checkoutsPerIp,
            @Value("${app.security.rate-window-seconds:60}") long windowSeconds) {
        this(seatHoldsPerUser, seatHoldsPerIp, checkoutsPerUser, checkoutsPerIp,
                Duration.ofSeconds(windowSeconds), Clock.systemUTC());
    }

    BookingRateLimiter(int seatHoldsPerUser,
                       int seatHoldsPerIp,
                       int checkoutsPerUser,
                       int checkoutsPerIp,
                       Duration window,
                       Clock clock) {
        if (seatHoldsPerUser < 1 || seatHoldsPerIp < 1
                || checkoutsPerUser < 1 || checkoutsPerIp < 1
                || window.isNegative() || window.isZero()) {
            throw new IllegalArgumentException("Booking rate limits and window must be positive");
        }
        this.seatHoldsPerUser = seatHoldsPerUser;
        this.seatHoldsPerIp = seatHoldsPerIp;
        this.checkoutsPerUser = checkoutsPerUser;
        this.checkoutsPerIp = checkoutsPerIp;
        this.windowMillis = window.toMillis();
        this.clock = clock;
    }

    /** Enforces per-user and per-IP limits on {@code POST /api/seat-reservations}. */
    public void checkSeatHold(Long userId, String ip) {
        String userKey = "hold-user:" + userId;
        String ipKey = "hold-ip:" + normalizeIp(ip);
        checkAndIncrement(userKey, seatHoldsPerUser, ipKey, seatHoldsPerIp,
                "Too many seat reservation attempts; please wait a moment and try again");
    }

    /** Enforces per-user and per-IP limits on {@code POST /api/tickets}. */
    public void checkCheckout(Long userId, String ip) {
        String userKey = "checkout-user:" + userId;
        String ipKey = "checkout-ip:" + normalizeIp(ip);
        checkAndIncrement(userKey, checkoutsPerUser, ipKey, checkoutsPerIp,
                "Too many checkout attempts; please wait a moment and try again");
    }

    private void checkAndIncrement(String userKey, int userLimit,
                                   String ipKey, int ipLimit,
                                   String errorMessage) {
        long now = clock.millis();
        Window userState = increment(userKey, userLimit, now);
        if (userState.count > userLimit) {
            throw new TooManyRequestsException(errorMessage);
        }
        Window ipState = increment(ipKey, ipLimit, now);
        if (ipState.count > ipLimit) {
            throw new TooManyRequestsException(errorMessage);
        }
        if (requests.incrementAndGet() % 128 == 0) {
            windows.entrySet().removeIf(entry -> entry.getValue().startedAt + windowMillis <= now);
        }
    }

    private Window increment(String key, int limit, long now) {
        return windows.compute(key, (unused, old) -> {
            if (old == null || old.startedAt + windowMillis <= now) {
                return new Window(now, 1);
            }
            return new Window(old.startedAt, Math.min(old.count + 1, limit + 1));
        });
    }

    private static String normalizeIp(String ip) {
        return ip == null ? "unknown" : ip.trim();
    }

    private record Window(long startedAt, int count) {
    }
}
