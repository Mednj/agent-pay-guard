package dev.agentpay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.agentpay.gateway.PaymentGateway;
import dev.agentpay.gateway.PaymentGateway.Paid;
import dev.agentpay.gateway.PaymentGateway.Refused;
import dev.agentpay.gateway.PaymentGateway.Unknown;
import dev.agentpay.gateway.StripeGateway;
import dev.agentpay.web.Http;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Runs against a local imitation of Stripe that remembers idempotency keys and enforces token limits. */
public class SharedPaymentTokenTest {
    private static final String TOKENS = "/v1/test_helpers/shared_payment/granted_tokens";
    private static final String PAYMENTS = "/v1/payment_intents";

    private record Call(String path, Map<String, String> form, String key, String version) {}

    private final List<Call> calls = new ArrayList<>();
    private final Map<String, Integer> limits = new HashMap<>();
    private final Map<String, String> answers = new HashMap<>();
    private int tokenStatus = 200;
    private boolean loseFirstPaymentAnswer;
    private int charged;
    private HttpServer server;

    @Before
    public void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::answer);
        server.start();
    }

    @After
    public void stop() {
        server.stop(0);
    }

    private synchronized void answer(HttpExchange exchange) throws IOException {
        Map<String, String> form = Http.parseForm(
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        Call call = new Call(exchange.getRequestURI().getPath(), form,
                exchange.getRequestHeaders().getFirst("Idempotency-Key"),
                exchange.getRequestHeaders().getFirst("Stripe-Version"));
        calls.add(call);
        if (call.path().equals(TOKENS) && tokenStatus != 200) {
            send(exchange, tokenStatus, "{\"error\":{\"code\":\"not_enabled\"}}");
            return;
        }
        String body = answers.computeIfAbsent(call.key(), key -> process(call));
        if (call.path().equals(PAYMENTS) && loseFirstPaymentAnswer) {
            loseFirstPaymentAnswer = false;
            send(exchange, 500, "{}");
            return;
        }
        send(exchange, body.contains("error") ? 400 : 200, body);
    }

    private String process(Call call) {
        if (call.path().equals(TOKENS)) {
            String id = "spt_" + (limits.size() + 1);
            limits.put(id, Integer.parseInt(call.form().get("usage_limits[max_amount]")));
            return "{\"id\":\"" + id + "\"}";
        }
        Integer limit = limits.remove(call.form().get("payment_method_data[shared_payment_granted_token]"));
        if (limit == null || Integer.parseInt(call.form().get("amount")) > limit) {
            return "{\"error\":{\"code\":\"token_unusable\"}}";
        }
        charged++;
        return "{\"id\":\"pi_1\",\"status\":\"succeeded\"}";
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private StripeGateway gateway(StripeGateway.Mode mode) {
        return new StripeGateway(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), "sk_test_x",
                "pm_card_visa", mode, Duration.ofSeconds(2));
    }

    private PaymentGateway.Result charge() {
        return gateway(StripeGateway.Mode.SHARED_TOKEN).charge(new PaymentGateway.Charge(
                "mnd_1", 2799, "eur", "Orbit", "pur_1", "5816", Instant.ofEpochSecond(1_800_000_000)));
    }

    @Test
    public void tokenIsCappedAtTheExactPriceForOneHour() {
        assertEquals(new Paid("pi_1"), charge());
        Call token = calls.get(0);
        assertEquals(TOKENS, token.path());
        assertEquals("2799", token.form().get("usage_limits[max_amount]"));
        assertEquals("eur", token.form().get("usage_limits[currency]"));
        assertEquals("1800003600", token.form().get("usage_limits[expires_at]"));
        assertEquals("2026-09-30.preview", token.version());
    }

    @Test
    public void paymentCarriesTheTokenAndNeverTheCard() {
        charge();
        Call payment = calls.get(1);
        assertEquals(PAYMENTS, payment.path());
        assertEquals("spt_1", payment.form().get("payment_method_data[shared_payment_granted_token]"));
        assertFalse(payment.form().containsKey("payment_method"));
        assertNotEquals("each request needs its own key", calls.get(0).key(), payment.key());
    }

    @Test
    public void retryAfterALostAnswerChargesOnce() {
        loseFirstPaymentAnswer = true;
        assertTrue(charge() instanceof Unknown);
        assertEquals(new Paid("pi_1"), charge());
        assertEquals(1, charged);
        assertEquals("token request repeated exactly", calls.get(0), calls.get(2));
        assertEquals("payment request repeated exactly", calls.get(1), calls.get(3));
    }

    @Test
    public void noTokenMeansNoPaymentRequest() {
        tokenStatus = 400;
        assertEquals(new Refused("not_enabled", "Stripe did not issue the payment token", true), charge());
        tokenStatus = 500;
        assertTrue(charge() instanceof Unknown);
        assertTrue(calls.stream().noneMatch(c -> c.path().equals(PAYMENTS)));
    }

    @Test
    public void modesHaveDifferentNames() {
        assertNotEquals(gateway(StripeGateway.Mode.CARD).name(), gateway(StripeGateway.Mode.SHARED_TOKEN).name());
    }
}
