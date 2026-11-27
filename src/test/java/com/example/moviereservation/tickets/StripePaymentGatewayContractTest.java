package com.example.moviereservation.tickets;

import com.stripe.StripeClient;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class StripePaymentGatewayContractTest {

    @Test
    void sendsCheckoutAndRefundThroughTheStripeSdkWithStableRequestKeys() throws Exception {
        var requests = new LinkedBlockingQueue<StripeRequest>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                String form = URLDecoder.decode(new String(exchange.getRequestBody().readAllBytes(),
                        StandardCharsets.UTF_8), StandardCharsets.UTF_8);
                requests.add(new StripeRequest(path, exchange.getRequestMethod(),
                        exchange.getRequestHeaders().getFirst("Idempotency-Key"), form));
                String json = switch (path) {
                    case "/v1/checkout/sessions" -> """
                            {"id":"cs_test_fixture","object":"checkout.session",
                             "url":"https://checkout.stripe.com/fixture","expires_at":1893456000}
                            """;
                    case "/v1/refunds" -> """
                            {"id":"re_fixture","object":"refund","status":"succeeded"}
                            """;
                    default -> null;
                };
                if (json == null) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                byte[] body = json.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var stripe = StripeClient.builder().setApiKey("sk_test_fixture")
                    .setApiBase("http://127.0.0.1:" + server.getAddress().getPort())
                    .setMaxNetworkRetries(0).build();
            var gateway = new StripePaymentGateway(stripe, "USD", "https://movies.example.test/");
            var price = new BigDecimal("12.50");
            var expiry = OffsetDateTime.parse("2030-01-01T00:00:00Z");

            var checkout = gateway.createCheckoutSession(new CheckoutSessionRequest(
                    42L, 7L, 9L, "Premiere", price,
                    List.of(new CheckoutLineItem("Seat A1", "Premiere", price)), expiry), "checkout-42");
            assertThat(checkout.sessionId()).isEqualTo("cs_test_fixture");
            assertThat(checkout.expiresAt()).isEqualTo(expiry);
            var checkoutRequest = requests.poll(1, TimeUnit.SECONDS);
            assertThat(checkoutRequest).isNotNull();
            assertThat(checkoutRequest).extracting(StripeRequest::path, StripeRequest::method, StripeRequest::requestKey)
                    .containsExactly("/v1/checkout/sessions", "POST", "checkout-42");
            assertThat(checkoutRequest.form()).contains(
                    "client_reference_id=42",
                    "expires_at=1893456000",
                    "success_url=https://movies.example.test/payment/success",
                    "cancel_url=https://movies.example.test/payment/cancel",
                    "line_items[0][price_data][unit_amount]=1250");

            var refund = gateway.refund("pi_fixture", price, "refund-42");
            assertThat(refund.refundId()).isEqualTo("re_fixture");
            assertThat(refund.status()).isEqualTo("succeeded");
            var refundRequest = requests.poll(1, TimeUnit.SECONDS);
            assertThat(refundRequest).isNotNull();
            assertThat(refundRequest).extracting(StripeRequest::path, StripeRequest::method, StripeRequest::requestKey)
                    .containsExactly("/v1/refunds", "POST", "refund-42");
            assertThat(refundRequest.form()).contains("payment_intent=pi_fixture", "amount=1250");
        } finally {
            server.stop(0);
        }
    }

    private record StripeRequest(String path, String method, String requestKey, String form) {
    }
}
