package dev.agentpay;

import dev.agentpay.core.EventLog;
import dev.agentpay.core.Json;
import dev.agentpay.core.Keys;
import dev.agentpay.core.Policy;
import dev.agentpay.core.PurchaseService;
import dev.agentpay.gateway.PaymentSwitch;
import dev.agentpay.gateway.StripeGateway;
import dev.agentpay.iso.IsoGateway;
import dev.agentpay.iso.IsoTrace;
import dev.agentpay.iso.IssuerHost;
import dev.agentpay.iso.TestCard;
import dev.agentpay.shop.Catalogue;
import dev.agentpay.shop.Deals;
import dev.agentpay.shop.Shop;
import dev.agentpay.shop.ShopClient;
import dev.agentpay.web.AgentAuth;
import dev.agentpay.web.ApprovalCode;
import dev.agentpay.web.GuardApi;
import dev.agentpay.web.Http;
import dev.agentpay.web.Pages;
import java.io.IOException;
import java.io.Reader;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Starts everything: the shops, the card host and the Payment Guard. All reachable from this computer only. */
public final class App {
    private static final String HOST = "127.0.0.1";
    private static final String AGENT_ID = "shopping-agent";

    private App() {}

    public static void main(String[] args) throws IOException {
        Path data = Path.of(env("GUARD_DATA", "data"));
        int guardPort = number("GUARD_PORT", "8080");
        Clock clock = Clock.systemUTC();
        Policy policy = policy(Path.of(env("GUARD_LIMITS", "limits.properties")));
        Files.createDirectories(data);
        EventLog log = new EventLog(data.resolve("audit.log"));

        List<ShopClient> shops = new ArrayList<>(List.of(
                shop("demo-games", "Demo Games", "5816", number("SHOP_PORT", "8081"), Catalogue.Demo.games(),
                        data.resolve("shop.key"), clock),
                // Sells prepaid cards (MCC 6540), which are as good as cash. The Guard must refuse it.
                shop("quick-credits", "Quick Credits", "6540", number("SHOP2_PORT", "8082"), Catalogue.Demo.credits(),
                        data.resolve("shop2.key"), clock)));
        String dealsUrl = env("DEALS_URL", "");
        if (!dealsUrl.isEmpty()) {
            shops.add(shop("deals-watcher", "Deals Watcher", "5931", number("DEALS_PORT", "8083"),
                    new Deals(URI.create(dealsUrl), env("DEALS_TOKEN", ""), clock), data.resolve("deals.key"), clock));
        }

        IssuerHost issuer = new IssuerHost(number("CARD_HOST_PORT", "8583"), clock);
        IsoTrace isoTrace = new IsoTrace(clock);
        PaymentSwitch paymentSwitch = new PaymentSwitch(routes(issuer, isoTrace), clock);
        PurchaseService service = new PurchaseService(shops, policy, paymentSwitch, log,
                Keys.loadOrCreate(data.resolve("user.key"), "EC"), clock);

        if (env("GUARD_RESET_PASSKEY", "").equals("1")) {
            service.removePasskey();
            System.out.println("Passkey removed. Restart without GUARD_RESET_PASSKEY");
        }
        AgentAuth agentAuth = new AgentAuth(
                Map.of(AGENT_ID, Keys.loadOrCreate(data.resolve("agent.key"), "Ed25519").getPublic()), clock);
        String code = env("GUARD_APPROVAL_CODE", ApprovalCode.random());
        Map<String, String> shopUrls = new LinkedHashMap<>();
        shops.forEach(s -> shopUrls.put(s.id(), s.baseUrl().toString()));
        Http.start(HOST, guardPort, new GuardApi(service, new ApprovalCode(code, clock), agentAuth,
                new Pages(service, paymentSwitch, isoTrace, log), shopUrls, guardPort,
                data.toAbsolutePath().normalize().toString(), clock));
        startDemoControls(number("DEMO_PORT", "8090"), issuer);
        watchPrices(service, number("WATCH_SECONDS", "30"));

        System.out.println("Payment Guard   http://localhost:" + guardPort);
        shopUrls.forEach((id, url) -> System.out.println("Shop            " + url + "/products (" + id + ")"));
        paymentSwitch.routes().forEach(r -> System.out.println("Payments        " + r.name() + " (no real money)"));
        System.out.println("Approval        " + (service.passkey().isPresent() ? "with your passkey" : "with the code below"));
        System.out.println("Approval code   " + (System.getenv("GUARD_APPROVAL_CODE") == null ? code : "from GUARD_APPROVAL_CODE"));
    }

    private static ShopClient shop(String id, String name, String mcc, int port, Catalogue catalogue, Path keyFile,
            Clock clock) throws IOException {
        var key = Keys.loadOrCreate(keyFile, "EC");
        Http.start(HOST, port, new Shop(id, catalogue, key, clock));
        return new ShopClient(id, name, mcc, URI.create("http://" + HOST + ":" + port), key.getPublic());
    }

    /** Stripe first when a key is set, then the card host. Each has its own limits, below what it could take. */
    private static List<PaymentSwitch.Route> routes(IssuerHost issuer, IsoTrace trace) {
        List<PaymentSwitch.Route> routes = new ArrayList<>();
        String key = env("STRIPE_SECRET_KEY", "");
        if (!key.isEmpty()) {
            routes.add(new PaymentSwitch.Route(new StripeGateway(StripeGateway.STRIPE, key,
                    env("STRIPE_TEST_PAYMENT_METHOD", "pm_card_visa"), stripeMode(), Duration.ofSeconds(20)),
                    100_00, 200_00, Set.of("eur")));
        }
        TestCard card = TestCard.valueOf(env("TEST_CARD", "active").toUpperCase(Locale.ROOT).replace('-', '_'));
        routes.add(new PaymentSwitch.Route(
                new IsoGateway(issuer.address(), card, Duration.ofSeconds(2), trace), 150_00, 300_00, Set.of("eur")));
        return routes;
    }

    private static Policy policy(Path file) throws IOException {
        if (!Files.exists(file)) {
            return Policy.DEFAULT;
        }
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file)) {
            properties.load(reader);
        }
        return Policy.DEFAULT.with(properties);
    }

    private static void watchPrices(PurchaseService service, int seconds) {
        var timer = Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, "price-watch");
            thread.setDaemon(true);
            return thread;
        });
        timer.scheduleWithFixedDelay(() -> {
            try {
                service.checkWaiting();
            } catch (RuntimeException e) {
                // An exception would silently cancel every later check.
                System.err.println("Price check failed: " + e);
            }
        }, seconds, seconds, TimeUnit.SECONDS);
    }

    /** Lets the demo break the card host on purpose. */
    private static void startDemoControls(int port, IssuerHost issuer) throws IOException {
        Http.start(HOST, port, request -> {
            if (!request.method().equals("POST") || !request.path().equals("/card-host")) {
                return Http.Response.error(404, "Not found");
            }
            String fault = Json.text(Json.readObject(request.body()), "fault");
            issuer.setFault(IssuerHost.Fault.valueOf(fault));
            return Http.Response.json(200, Json.object().put("fault", fault));
        });
    }

    private static StripeGateway.Mode stripeMode() {
        String mode = env("STRIPE_PAYMENT_MODE", "card");
        return switch (mode) {
            case "card" -> StripeGateway.Mode.CARD;
            case "shared_token" -> StripeGateway.Mode.SHARED_TOKEN;
            default -> throw new IllegalArgumentException("STRIPE_PAYMENT_MODE must be card or shared_token");
        };
    }

    private static int number(String name, String fallback) {
        return Integer.parseInt(env(name, fallback));
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
