package com.example.moviereservation.security;

import java.net.URI;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StagingPaymentGuardTest {

    private static final URI HTTPS_URL = URI.create("https://movies.example.test");

    @Test
    void requiresSandboxCredentialsAndAnHttpsReturnUrl() {
        assertThatCode(() -> new StagingPaymentGuard("sk_test_fixture", "whsec_fixture", HTTPS_URL))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> new StagingPaymentGuard("sk_live_fixture", "whsec_fixture", HTTPS_URL))
                .hasMessageContaining("test-mode key");
        assertThatThrownBy(() -> new StagingPaymentGuard("sk_test_fixture", "", HTTPS_URL))
                .hasMessageContaining("signing secret");
        assertThatThrownBy(() -> new StagingPaymentGuard("sk_test_fixture", "whsec_fixture",
                URI.create("http://movies.example.test"))).hasMessageContaining("HTTPS");
    }
}
