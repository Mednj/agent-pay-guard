package dev.agentpay.shop;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.agentpay.core.Json;
import dev.agentpay.core.Quote;
import dev.agentpay.web.Http;
import dev.agentpay.web.Http.Request;
import dev.agentpay.web.Http.Response;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** A demo merchant with invented games. It signs its quotes with its own key, like a real one would. */
public final class FakeShop implements Http.Handler {
    public static final String ID = "demo-games";
    public static final String NAME = "Demo Games";
    private static final Duration QUOTE_LIFE = Duration.ofMinutes(5);

    private record Product(String sku, String title, String description, long amount) {}

    private final Map<String, Product> products = new LinkedHashMap<>();
    private final Map<String, String> orders = new ConcurrentHashMap<>();
    private final KeyPair key;
    private final Clock clock;

    public FakeShop(KeyPair key, Clock clock) {
        this.key = key;
        this.clock = clock;
        add(new Product("ps5-orbit", "Orbit Salvage (PS5)", "Space rescue missions for one or two players.", 27_99));
        add(new Product("ps5-lantern", "Lantern Keep (PS5)", "Defend a mountain castle through one long winter.", 49_99));
        add(new Product("ps5-tidal", "Tidal Racer (PS5)", "Arcade boat racing with 24 tracks.", 19_99));
        add(new Product("ps5-ember", "Ember Protocol, Deluxe (PS5)", "Tactical stealth. Includes two expansions.", 119_99));
    }

    private void add(Product product) {
        products.put(product.sku(), product);
    }

    @Override
    public synchronized Response handle(Request request) {
        String route = request.method() + " " + request.path();
        if (route.equals("GET /products")) {
            return search(request.query().getOrDefault("q", ""));
        }
        if (route.startsWith("GET /products/")) {
            Product p = products.get(request.path().substring("/products/".length()));
            return p == null ? Response.error(404, "Unknown product") : Response.json(200, describe(p));
        }
        return switch (route) {
            case "POST /quotes" -> quote(Json.readObject(request.body()));
            case "POST /orders" -> order(Json.readObject(request.body()));
            case "POST /demo/price" -> changePrice(Json.readObject(request.body()));
            default -> Response.error(404, "Not found");
        };
    }

    private Response search(String query) {
        ObjectNode body = Json.object().put("merchant", ID);
        ArrayNode items = body.putArray("products");
        String[] words = query.toLowerCase(Locale.ROOT).strip().split("\\s+");
        for (Product p : products.values()) {
            String text = (p.title() + " " + p.description()).toLowerCase(Locale.ROOT);
            boolean matches = true;
            for (String word : words) {
                matches &= text.contains(word);
            }
            if (matches) {
                items.add(describe(p));
            }
        }
        return Response.json(200, body);
    }

    private Response quote(ObjectNode body) {
        Product p = products.get(Json.text(body, "sku"));
        if (p == null) {
            return Response.error(404, "Unknown product");
        }
        Quote quote = new Quote("quo_" + UUID.randomUUID(), ID, p.sku(), p.title(), p.amount(), "eur",
                clock.instant().plus(QUOTE_LIFE));
        return Response.json(200, Json.object().put("quote", quote.sign(key.getPrivate())));
    }

    private Response order(ObjectNode body) {
        Json.text(body, "payment");
        String order = orders.computeIfAbsent(Json.text(body, "quote_id"),
                id -> "ORD-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT));
        return Response.json(200, Json.object().put("order", order));
    }

    /** Demo only: lets you simulate a price drop. */
    private Response changePrice(ObjectNode body) {
        Product p = products.get(Json.text(body, "sku"));
        long amount = Json.wholeNumber(body, "amount_cents");
        if (p == null || amount <= 0) {
            return Response.error(400, "Unknown product or invalid price");
        }
        add(new Product(p.sku(), p.title(), p.description(), amount));
        return Response.json(200, describe(products.get(p.sku())));
    }

    private static ObjectNode describe(Product p) {
        return Json.object().put("sku", p.sku()).put("title", p.title()).put("description", p.description())
                .put("amount_cents", p.amount()).put("currency", "eur");
    }
}
