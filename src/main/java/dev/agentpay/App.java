package dev.agentpay;

import dev.agentpay.core.EventLog;
import dev.agentpay.core.Keys;
import dev.agentpay.core.Policy;
import dev.agentpay.core.PurchaseService;
import dev.agentpay.gateway.PaymentGateway;
import dev.agentpay.gateway.SimulatedGateway;
import dev.agentpay.gateway.StripeGateway;
import dev.agentpay.shop.FakeShop;
import dev.agentpay.shop.ShopClient;
import dev.agentpay.web.ApprovalCode;
import dev.agentpay.web.GuardApi;
import dev.agentpay.web.Http;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Starts the fake shop and the Payment Guard, both reachable from this computer only. */
public final class App {
    private static final String HOST = "127.0.0.1";

    private App() {}

    public static void main(String[] args) throws IOException {
        Path data = Path.of(env("GUARD_DATA", "data"));
        int guardPort = Integer.parseInt(env("GUARD_PORT", "8080"));
        int shopPort = Integer.parseInt(env("SHOP_PORT", "8081"));
        Clock clock = Clock.systemUTC();
        Files.createDirectories(data);
        EventLog log = new EventLog(data.resolve("audit.log"));

        KeyPair shopKey = Keys.loadOrCreate(data.resolve("shop.key"));
        Http.start(HOST, shopPort, new FakeShop(shopKey, clock));
        ShopClient shop = new ShopClient(FakeShop.ID, FakeShop.NAME,
                URI.create("http://" + HOST + ":" + shopPort), shopKey.getPublic());

        PaymentGateway gateway = gateway();
        PurchaseService service = new PurchaseService(List.of(shop), Policy.DEFAULT, gateway, log,
                Keys.loadOrCreate(data.resolve("user.key")), clock);

        String code = env("GUARD_APPROVAL_CODE", ApprovalCode.random());
        String url = "http://" + HOST + ":" + guardPort;
        Http.start(HOST, guardPort, new GuardApi(service, new ApprovalCode(code, clock),
                agentToken(data.resolve("agent.token")), url, Map.of(FakeShop.ID, FakeShop.NAME)));

        System.out.println("Payment Guard   " + url);
        System.out.println("Fake shop       http://" + HOST + ":" + shopPort + "/products");
        System.out.println("Payments        " + gateway.name() + " (no real money)");
        System.out.println("Approval code   " + (System.getenv("GUARD_APPROVAL_CODE") == null ? code : "from GUARD_APPROVAL_CODE"));
    }

    private static PaymentGateway gateway() {
        String key = env("STRIPE_SECRET_KEY", "");
        return key.isEmpty() ? new SimulatedGateway() : new StripeGateway(StripeGateway.STRIPE, key,
                env("STRIPE_TEST_PAYMENT_METHOD", "pm_card_visa"), stripeMode(), Duration.ofSeconds(20));
    }

    private static StripeGateway.Mode stripeMode() {
        String mode = env("STRIPE_PAYMENT_MODE", "card");
        return switch (mode) {
            case "card" -> StripeGateway.Mode.CARD;
            case "shared_token" -> StripeGateway.Mode.SHARED_TOKEN;
            default -> throw new IllegalArgumentException("STRIPE_PAYMENT_MODE must be card or shared_token");
        };
    }

    private static String agentToken(Path file) throws IOException {
        if (!Files.exists(file)) {
            Keys.writeSecret(file, UUID.randomUUID().toString() + UUID.randomUUID());
        }
        return Files.readString(file).strip();
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
