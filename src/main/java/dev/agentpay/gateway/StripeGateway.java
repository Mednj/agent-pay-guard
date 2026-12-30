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

/** Pays with a PaymentIntent in a Stripe sandbox. Live keys are refused at start-up. */
public final class StripeGateway implements PaymentGateway {
    public static final URI STRIPE = URI.create("https://api.stripe.com");

    private static final Duration TOKEN_LIFE = Duration.ofHours(1);

    public enum Mode {
        /** The PaymentIntent names the test card directly. */
        CARD("Stripe sandbox", "2026-12-16.endive"),
        /**
         * A shared payment token is issued first, capped at the exact price and valid for one hour. The
         * PaymentIntent only gets the token, so Stripe enforces the limit too, not just the Guard. This is a
         * preview feature, so it needs a preview version of the API.
         */
        SHARED_TOKEN("Stripe sandbox, shared payment token", "2026-09-30.preview");

        private final String label;
        /** Always sent. Otherwise Stripe uses the account's default version, which differs per account. */
        private final String apiVersion;

        Mode(String label, String apiVersion) {
            this.label = label;
            this.apiVersion = apiVersion;
        }
    }

    private record Answer(int status, ObjectNode body) {}

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final URI baseUrl;
    private final String secretKey;
    private final String testPaymentMethod;
    private final Mode mode;
    private final Duration timeout;

    public StripeGateway(URI baseUrl, String secretKey, String testPaymentMethod, Mode mode, Duration timeout) {
        if (!secretKey.startsWith("sk_test_") && !secretKey.startsWith("rk_test_")) {
            throw new IllegalArgumentException("Only Stripe sandbox keys (sk_test_ or rk_test_) are accepted");
        }
        this.baseUrl = baseUrl;
        this.secretKey = secretKey;
        this.testPaymentMethod = testPaymentMethod;
        this.mode = mode;
        this.timeout = timeout;
    }

    /** Differs per mode, so the Guard never retries a payment in another mode than it started in. */
    @Override
    public String name() {
        return mode.label;
    }

    @Override
    public Result charge(Charge charge) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("amount", Long.toString(charge.amount()));
        form.put("currency", charge.currency());
        try {
            if (mode == Mode.SHARED_TOKEN) {
                Answer grant = issueToken(charge);
                String token = grant.body().path("id").asText();
                if (grant.status() != 200) {
                    return failure(grant, "Stripe did not issue the payment token");
                }
                if (!token.startsWith("spt_")) {
                    return new Unknown("Stripe gave no usable payment token");
                }
                form.put("payment_method_data[shared_payment_granted_token]", token);
            } else {
                form.put("payment_method", testPaymentMethod);
            }
            // Cards only. Without this, Stripe refuses error_on_requires_action.
            form.put("allowed_payment_method_types[]", "card");
            form.put("confirm", "true");
            // Nobody is present to pass 3D Secure, so a payment that asks for it must fail, not stay half open.
            form.put("error_on_requires_action", "true");
            form.put("description", charge.description());
            form.put("metadata[purchase_id]", charge.purchaseId());
            return interpret(post("/v1/payment_intents", form, charge.idempotencyKey()));
        } catch (IOException | IllegalArgumentException e) {
            return new Unknown("No clear answer from Stripe");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Unknown("Interrupted while waiting for Stripe");
        }
    }

    /**
     * Uses Stripe's test helper, which plays the buyer's side. In production, the agent's provider would issue
     * the token from its own account and the shop would charge it.
     */
    private Answer issueToken(Charge charge) throws IOException, InterruptedException {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("payment_method", testPaymentMethod);
        form.put("usage_limits[currency]", charge.currency());
        form.put("usage_limits[max_amount]", Long.toString(charge.amount()));
        form.put("usage_limits[expires_at]", Long.toString(charge.startedAt().plus(TOKEN_LIFE).getEpochSecond()));
        return post("/v1/test_helpers/shared_payment/granted_tokens", form, charge.idempotencyKey() + "-token");
    }

    private Answer post(String path, Map<String, String> form, String idempotencyKey)
            throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(baseUrl.resolve(path))
                .timeout(timeout)
                .header("Authorization", "Bearer " + secretKey)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Idempotency-Key", idempotencyKey)
                .header("Stripe-Version", mode.apiVersion)
                .POST(HttpRequest.BodyPublishers.ofString(encode(form)))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        return new Answer(response.statusCode(), Json.readObject(response.body()));
    }

    private static Result interpret(Answer answer) {
        if (answer.status() != 200) {
            return failure(answer, "Stripe rejected the request");
        }
        String state = answer.body().path("status").asText();
        return switch (state) {
            case "succeeded" -> new Paid(answer.body().path("id").asText());
            case "requires_payment_method", "requires_action", "canceled" ->
                    new Refused(state, "Stripe did not complete the payment", false);
            default -> new Unknown("Stripe has not finished the payment");
        };
    }

    private static Result failure(Answer answer, String message) {
        int status = answer.status();
        JsonNode error = answer.body().path("error");
        // Only these say something about the charge itself. A revoked key (401), a rate limit (429), a reused key
        // (409 or idempotency_error) or a server error says nothing about an earlier attempt that timed out.
        boolean definite = status == 400 || status == 402 || status == 404;
        if (!definite || "idempotency_error".equals(error.path("type").asText())) {
            return new Unknown("Stripe answered HTTP " + status);
        }
        if (status != 402) {
            // A mistake in our request, not a bank decision: only the message says which one.
            System.err.println("Stripe answered HTTP " + status + ": " + error.path("message").asText("no message"));
        }
        String code = error.path("decline_code").asText(error.path("code").asText("http_" + status));
        return new Refused(code, status == 402 ? "The bank refused the payment" : message, status != 402);
    }

    private static String encode(Map<String, String> form) {
        return form.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }
}
