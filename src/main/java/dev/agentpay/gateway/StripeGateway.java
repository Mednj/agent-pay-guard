package dev.agentpay.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.agentpay.core.Json;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;

/** Creates and confirms a PaymentIntent in a Stripe sandbox. Live keys are refused at start-up. */
public final class StripeGateway implements PaymentGateway {
    public static final URI STRIPE = URI.create("https://api.stripe.com");

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final URI baseUrl;
    private final String secretKey;
    private final String testPaymentMethod;
    private final Duration timeout;

    public StripeGateway(URI baseUrl, String secretKey, String testPaymentMethod, Duration timeout) {
        if (!secretKey.startsWith("sk_test_") && !secretKey.startsWith("rk_test_")) {
            throw new IllegalArgumentException("Only Stripe sandbox keys (sk_test_ or rk_test_) are accepted");
        }
        this.baseUrl = baseUrl;
        this.secretKey = secretKey;
        this.testPaymentMethod = testPaymentMethod;
        this.timeout = timeout;
    }

    @Override
    public String name() {
        return "Stripe sandbox";
    }

    @Override
    public Result charge(Charge charge) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("amount", Long.toString(charge.amount()));
        form.put("currency", charge.currency());
        form.put("payment_method", testPaymentMethod);
        form.put("payment_method_types[]", "card");
        form.put("confirm", "true");
        // Nobody is present to pass 3D Secure, so a payment that asks for it must fail, not stay half open.
        form.put("error_on_requires_action", "true");
        form.put("description", charge.description());
        form.put("metadata[purchase_id]", charge.purchaseId());

        HttpRequest request = HttpRequest.newBuilder(baseUrl.resolve("/v1/payment_intents"))
                .timeout(timeout)
                .header("Authorization", "Bearer " + secretKey)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Idempotency-Key", charge.idempotencyKey())
                .POST(HttpRequest.BodyPublishers.ofString(encode(form)))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return interpret(response.statusCode(), Json.readObject(response.body()));
        } catch (IOException | IllegalArgumentException e) {
            return new Unknown("No clear answer from Stripe");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Unknown("Interrupted while waiting for Stripe");
        }
    }

    private static Result interpret(int status, ObjectNode body) {
        if (status == 200) {
            String state = body.path("status").asText();
            return switch (state) {
                case "succeeded" -> new Paid(body.path("id").asText());
                case "requires_payment_method", "requires_action", "canceled" ->
                        new Refused(state, "Stripe did not complete the payment");
                default -> new Unknown("Stripe has not finished the payment");
            };
        }
        JsonNode error = body.path("error");
        // Only these say something about the charge itself. A revoked key (401), a rate limit (429), a reused key
        // (409 or idempotency_error) or a server error says nothing about an earlier attempt that timed out.
        boolean definite = status == 400 || status == 402 || status == 404;
        if (!definite || "idempotency_error".equals(error.path("type").asText())) {
            return new Unknown("Stripe answered HTTP " + status);
        }
        String code = error.path("decline_code").asText(error.path("code").asText("http_" + status));
        return new Refused(code, status == 402 ? "The bank refused the payment" : "Stripe rejected the request");
    }

    private static String encode(Map<String, String> form) {
        return form.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }
}
