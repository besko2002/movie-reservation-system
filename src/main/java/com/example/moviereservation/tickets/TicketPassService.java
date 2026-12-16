package com.example.moviereservation.tickets;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Optional;

/**
 * Cryptographic signing and constant-time verification for digital cinema passes.
 *
 * <p>Payload format: {@code v1.<ticketId>.<ticketCode>.<base64url(HMAC-SHA256)>}. Uses standard
 * JDK {@link Mac} ({@code HmacSHA256}) and {@link MessageDigest#isEqual(byte[], byte[])} so no
 * external cryptography library is required and signature verification runs in constant time.
 */
@Service
public class TicketPassService {

    static final String PAYLOAD_VERSION = "v1";
    private static final String HMAC_ALGORITHM = "HmacSHA256";
    private static final String KEY_DOMAIN = "cinebook-ticket-pass-v1:";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final HexFormat UPPER_HEX = HexFormat.of().withUpperCase();

    private final byte[] signingKey;

    @Autowired
    public TicketPassService(@Value("${app.ticket.pass-secret:}") String passSecret,
                             @Value("${app.jwt.secret}") String jwtSecret) {
        String effectiveSecret = (passSecret != null && !passSecret.isBlank()) ? passSecret : jwtSecret;
        this.signingKey = deriveKey(effectiveSecret);
    }

    /** Generates a unique, human-readable ticket code (48 bits of cryptographic entropy). */
    public String generateTicketCode() {
        byte[] bytes = new byte[6];
        SECURE_RANDOM.nextBytes(bytes);
        return "CB-" + UPPER_HEX.formatHex(bytes);
    }

    /**
     * Generates a signed QR payload of the form {@code v1.<ticketId>.<ticketCode>.<hmac>}.
     */
    public String signPayload(Long ticketId, String ticketCode) {
        if (ticketId == null || ticketCode == null || ticketCode.isBlank()) {
            throw new IllegalArgumentException("ticketId and ticketCode must be provided");
        }
        String normalizedCode = ticketCode.trim().toUpperCase(Locale.ROOT);
        byte[] mac = computeHmac(signingMessage(ticketId, normalizedCode));
        String encodedMac = Base64.getUrlEncoder().withoutPadding().encodeToString(mac);
        return PAYLOAD_VERSION + "." + ticketId + "." + normalizedCode + "." + encodedMac;
    }

    /**
     * Deterministic 8-character verification code ({@code XXXX-XXXX}) derived via HMAC for manual
     * visual verification at the cinema entrance.
     */
    public String verificationCode(Long ticketId, String ticketCode) {
        if (ticketId == null || ticketCode == null || ticketCode.isBlank()) {
            throw new IllegalArgumentException("ticketId and ticketCode must be provided");
        }
        String normalizedCode = ticketCode.trim().toUpperCase(Locale.ROOT);
        byte[] mac = computeHmac("verify:" + ticketId + ":" + normalizedCode);
        String hex = UPPER_HEX.formatHex(mac, 0, 4);
        return hex.substring(0, 4) + "-" + hex.substring(4, 8);
    }

    /**
     * Parses and verifies a signed QR payload in constant time.
     *
     * @param signedPayload raw QR string
     * @return verified {@link VerifiedPassPayload} when well-formed and authentic, otherwise empty
     */
    public Optional<VerifiedPassPayload> verifySignedPayload(String signedPayload) {
        if (signedPayload == null || signedPayload.isBlank()) {
            return Optional.empty();
        }
        String[] parts = signedPayload.trim().split("\\.");
        if (parts.length != 4 || !PAYLOAD_VERSION.equals(parts[0])) {
            return Optional.empty();
        }
        Long ticketId;
        try {
            ticketId = Long.parseLong(parts[1]);
        } catch (NumberFormatException ex) {
            return Optional.empty();
        }
        String ticketCode = parts[2].trim().toUpperCase(Locale.ROOT);
        if (ticketId <= 0 || ticketCode.isBlank()) {
            return Optional.empty();
        }
        byte[] providedMac;
        try {
            providedMac = Base64.getUrlDecoder().decode(parts[3]);
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
        byte[] expectedMac = computeHmac(signingMessage(ticketId, ticketCode));
        if (!MessageDigest.isEqual(expectedMac, providedMac)) {
            return Optional.empty();
        }
        return Optional.of(new VerifiedPassPayload(ticketId, ticketCode));
    }

    private static String signingMessage(Long ticketId, String ticketCode) {
        return PAYLOAD_VERSION + "." + ticketId + "." + ticketCode;
    }

    private byte[] computeHmac(String message) {
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(signingKey, HMAC_ALGORITHM));
            return mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Could not compute HMAC-SHA256 for ticket pass", ex);
        }
    }

    private static byte[] deriveKey(String secret) {
        if (secret == null || secret.isBlank()) {
            throw new IllegalStateException("A signing secret is required for TicketPassService");
        }
        try {
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            return sha256.digest((KEY_DOMAIN + secret).getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }

    /** Verified ticket identifier and code extracted from an authentic signed pass payload. */
    public record VerifiedPassPayload(Long ticketId, String ticketCode) {
    }
}
