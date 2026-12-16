package com.example.moviereservation.users;

/**
 * Public client configuration returned by {@code GET /api/auth/config}: authentication
 * capabilities plus booking policy limits so the frontend never hardcodes backend rules.
 */
public record AuthConfigResponse(
        String googleClientId,
        boolean passwordResetEnabled,
        int maxSeatsPerUser,
        int cancellationCutoffHours,
        String currency,
        int holdDurationMinutes
) {
}
