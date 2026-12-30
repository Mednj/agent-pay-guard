package dev.agentpay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.sun.net.httpserver.HttpServer;
import dev.agentpay.gateway.PaymentGateway;
import dev.agentpay.gateway.PaymentGateway.Paid;
import dev.agentpay.gateway.PaymentGateway.Refused;
import dev.agentpay.gateway.PaymentGateway.Unknown;
import dev.agentpay.gateway.StripeGateway;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Runs against a local imitation of Stripe's answers, not against Stripe. */
public class StripeGatewayTest {
    private static final Instant START = Instant.ofEpochSecond(1_800_000_000);

    private HttpServer server;
    private volatile int status;
    private volatile String body;
    private volatile String received;
    private volatile String idempotencyKey;
    private volatile String version;

    @Before
    public void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/payment_intents", exchange -> {
            received = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            idempotencyKey = exchange.getRequestHeaders().getFirst("Idempotency-Key");
            version = exchange.getRequestHeaders().getFirst("Stripe-Version");
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    @After
    public void stop() {
        server.stop(0);
    }

    private PaymentGateway.Result charge(int status, String body) {
        this.status = status;
        this.body = body;
        URI url = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        return new StripeGateway(url, "sk_test_x", "pm_card_visa", StripeGateway.Mode.CARD, Duration.ofSeconds(2))
                .charge(new PaymentGateway.Charge("mnd_1", 2799, "eur", "Orbit & more", "pur_1", "5816", START));
    }

    @Test
    public void sendsTheChargeOnce() {
        assertEquals(new Paid("pi_1"), charge(200, "{\"id\":\"pi_1\",\"status\":\"succeeded\"}"));
        assertEquals("mnd_1", idempotencyKey);
        assertTrue(received, received.startsWith("amount=2799&currency=eur&payment_method=pm_card_visa&"));
        assertTrue(received, received.contains("description=Orbit+%26+more"));
        assertEquals("2026-12-16.endive", version);
        assertTrue(received, received.contains("&allowed_payment_method_types%5B%5D=card&"));
        assertFalse("removed by Stripe in 2026-09-30.endive", received.contains("&payment_method_types"));
    }

    @Test
    public void definiteRefusals() {
        assertEquals("insufficient_funds", ((Refused) charge(402,
                "{\"error\":{\"code\":\"card_declined\",\"decline_code\":\"insufficient_funds\"}}")).code());
        assertTrue(charge(400, "{\"error\":{\"code\":\"parameter_invalid\"}}") instanceof Refused);
        assertTrue(charge(200, "{\"status\":\"requires_payment_method\"}") instanceof Refused);
    }

    @Test
    public void anythingUnclearStaysUnknown() {
        assertTrue(charge(200, "{\"status\":\"processing\"}") instanceof Unknown);
        assertTrue(charge(200, "{}") instanceof Unknown);
        assertTrue(charge(200, "<html>") instanceof Unknown);
        assertTrue(charge(401, "{\"error\":{}}") instanceof Unknown);
        assertTrue(charge(400, "{\"error\":{\"type\":\"idempotency_error\"}}") instanceof Unknown);
        assertTrue(charge(409, "{}") instanceof Unknown);
        assertTrue(charge(500, "{}") instanceof Unknown);
        server.stop(0);
        assertTrue(charge(200, "") instanceof Unknown);
    }

    @Test
    public void refusesLiveKeys() {
        for (String key : new String[] {"sk_live_x", "rk_live_x", "x"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> new StripeGateway(StripeGateway.STRIPE, key, "pm_card_visa", StripeGateway.Mode.CARD, Duration.ofSeconds(1)));
        }
    }
}
