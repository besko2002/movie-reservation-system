package com.example.moviereservation.tickets;

import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** Unit tests for HMAC-SHA256 QR pass signing and constant-time verification. */
class TicketPassServiceTest {

    private static final String SECRET = "test-pass-secret-0123456789abcdef0123456789";

    @Test
    void signAndVerifyRoundTripSucceeds() {
        TicketPassService service = new TicketPassService(SECRET, "unused-jwt-secret");
        String code = service.generateTicketCode();
        assertThat(code).startsWith("CB-").hasSize(15);

        String payload = service.signPayload(42L, code);
        assertThat(payload).startsWith("v1.42." + code + ".");

        Optional<TicketPassService.VerifiedPassPayload> verified = service.verifySignedPayload(payload);
        assertThat(verified).isPresent();
        assertThat(verified.get().ticketId()).isEqualTo(42L);
        assertThat(verified.get().ticketCode()).isEqualTo(code);

        String verificationCode = service.verificationCode(42L, code);
        assertThat(verificationCode).matches("[0-9A-F]{4}-[0-9A-F]{4}");
        assertThat(service.verificationCode(42L, code)).isEqualTo(verificationCode);
    }

    @Test
    void tamperedPayloadOrWrongSecretIsRejected() {
        TicketPassService service = new TicketPassService(SECRET, "jwt-secret");
        TicketPassService otherSecretService = new TicketPassService("different-secret-0123456789abcdef", "jwt-secret");

        String valid = service.signPayload(7L, "CB-AABBCCDDEEFF");
        String[] parts = valid.split("\\.");

        // Tampered ticketId
        assertThat(service.verifySignedPayload("v1.8." + parts[2] + "." + parts[3])).isEmpty();
        // Tampered ticketCode
        assertThat(service.verifySignedPayload("v1.7.CB-000000000000." + parts[3])).isEmpty();
        // Tampered HMAC
        String flippedSig = (parts[3].charAt(0) == 'A' ? "B" : "A") + parts[3].substring(1);
        assertThat(service.verifySignedPayload("v1.7." + parts[2] + "." + flippedSig)).isEmpty();
        // Wrong version / malformed
        assertThat(service.verifySignedPayload("v2.7." + parts[2] + "." + parts[3])).isEmpty();
        assertThat(service.verifySignedPayload("not-a-pass")).isEmpty();
        assertThat(service.verifySignedPayload(null)).isEmpty();
        // Verified with different secret
        assertThat(otherSecretService.verifySignedPayload(valid)).isEmpty();
    }
}
