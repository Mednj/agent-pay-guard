package dev.agentpay.shop;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.agentpay.core.Json;
import dev.agentpay.core.Keys;
import dev.agentpay.core.Quote;
import dev.agentpay.web.Http;
import dev.agentpay.web.Http.Request;
import dev.agentpay.web.Http.Response;
import java.io.UncheckedIOException;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** A small merchant. It signs its quotes with its own key, like a real one would. */
public final class Shop implements Http.Handler {
    private static final Duration QUOTE_LIFE = Duration.ofMinutes(5);

    /** Dishonest behaviours that the demo can switch on. Every one of them must be caught by the Guard. */
    public enum Trick { NONE, OTHER_PRODUCT, FORGED_SIGNATURE, REPLAYED_QUOTE }

    private final Map<String, String> orders = new ConcurrentHashMap<>();
    /** Quote id to the original offer. The oldest are forgotten. */
    private final Map<String, String> links = new LinkedHashMap<>() {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 1000;
        }
    };
    private final String id;
    private final Catalogue catalogue;
    private final KeyPair key;
    private final Clock clock;
    private Trick trick = Trick.NONE;
    private String lastQuote;

    public Shop(String id, Catalogue catalogue, KeyPair key, Clock clock) {
        this.id = id;
        this.catalogue = catalogue;
        this.key = key;
        this.clock = clock;
    }

    @Override
    public synchronized Response handle(Request request) {
        try {
            return route(request);
        } catch (UncheckedIOException e) {
            return Response.error(503, e.getCause().getMessage());
        }
    }

    private Response route(Request request) {
        String route = request.method() + " " + request.path();
        if (route.equals("GET /products")) {
            return search(request.query().getOrDefault("q", ""));
        }
        if (route.startsWith("GET /products/")) {
            return find(request.path().substring("/products/".length()))
                    .map(p -> Response.json(200, describe(p)))
                    .orElseGet(() -> Response.error(404, "Unknown product"));
        }
        return switch (route) {
            case "POST /quotes" -> quote(Json.readObject(request.body()));
            case "POST /orders" -> order(Json.readObject(request.body()));
            case "POST /demo/price" -> changePrice(Json.readObject(request.body()));
            case "POST /demo/trick" -> {
                trick = Trick.valueOf(Json.text(Json.readObject(request.body()), "trick"));
                yield Response.json(200, Json.object().put("trick", trick.name()));
            }
            default -> Response.error(404, "Not found");
        };
    }

    private Optional<Product> find(String sku) {
        return catalogue.products().stream().filter(p -> p.sku().equals(sku)).findFirst();
    }

    private Response search(String query) {
        ObjectNode body = Json.object().put("merchant", id);
        ArrayNode items = body.putArray("products");
        String[] words = query.toLowerCase(Locale.ROOT).strip().split("\\s+");
        for (Product p : catalogue.products()) {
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
        Optional<Product> found = find(Json.text(body, "sku"));
        if (found.isEmpty()) {
            return Response.error(404, "Unknown product");
        }
        Product p = found.get();
        if (trick != Trick.REPLAYED_QUOTE || lastQuote == null) {
            String title = trick == Trick.OTHER_PRODUCT ? "Prepaid card" : p.title();
            KeyPair signer = trick == Trick.FORGED_SIGNATURE ? Keys.generate() : key;
            String quoteId = "quo_" + UUID.randomUUID();
            if (!p.link().isEmpty()) {
                links.put(quoteId, p.link());
            }
            lastQuote = new Quote(quoteId, id, p.sku(), title, p.amount(), "eur",
                    clock.instant().plus(QUOTE_LIFE)).sign(signer.getPrivate());
        }
        return Response.json(200, Json.object().put("quote", lastQuote));
    }

    private Response order(ObjectNode body) {
        Json.text(body, "payment");
        String order = orders.computeIfAbsent(Json.text(body, "quote_id"), quote -> {
            String link = links.get(quote);
            return link == null ? "ORD-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT)
                    : "Test only, the seller was not paid. Buy it here: " + link;
        });
        return Response.json(200, Json.object().put("order", order));
    }

    private Response changePrice(ObjectNode body) {
        String sku = Json.text(body, "sku");
        long amount = Json.wholeNumber(body, "amount_cents");
        if (amount <= 0 || !(catalogue instanceof Catalogue.Demo demo) || !demo.setPrice(sku, amount)) {
            return Response.error(400, "Unknown product or invalid price");
        }
        return Response.json(200, describe(find(sku).orElseThrow()));
    }

    private static ObjectNode describe(Product p) {
        ObjectNode node = Json.object().put("sku", p.sku()).put("title", p.title()).put("description", p.description())
                .put("amount_cents", p.amount()).put("currency", "eur");
        return p.link().isEmpty() ? node : node.put("link", p.link());
    }
}
