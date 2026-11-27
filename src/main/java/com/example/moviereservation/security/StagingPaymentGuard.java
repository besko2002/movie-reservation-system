package com.example.moviereservation.security;

import java.net.URI;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("staging")
class StagingPaymentGuard {
    StagingPaymentGuard(@Value("${app.stripe.secret-key}") String paymentKey,
                        @Value("${app.stripe.webhook-secret}") String webhookSecret,
                        @Value("${app.base-url}") URI baseUrl) {
        if (!paymentKey.startsWith("sk_test_") && !paymentKey.startsWith("rk_test_")) {
            throw new IllegalStateException("Staging requires a Stripe test-mode key");
        }
        if (!webhookSecret.startsWith("whsec_") || webhookSecret.length() <= "whsec_".length()) {
            throw new IllegalStateException("Staging requires a Stripe webhook signing secret");
        }
        if (!"https".equalsIgnoreCase(baseUrl.getScheme()) || baseUrl.getHost() == null) {
            throw new IllegalStateException("Staging requires a public HTTPS APP_BASE_URL");
        }
    }
}
