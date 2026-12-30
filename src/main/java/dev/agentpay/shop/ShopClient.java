package dev.agentpay.shop;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.agentpay.core.Json;
import dev.agentpay.core.Merchant;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Duration;

/** The Guard's view of the shop, over HTTP. Nothing it returns is trusted before a signature check. */
public final class ShopClient implements Merchant {
    private static final int MAX_TITLE_LENGTH = 200;

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final String id;
    private final String name;
    private final String mcc;
    private final URI baseUrl;
    private final PublicKey publicKey;

    public ShopClient(String id, String name, String mcc, URI baseUrl, PublicKey publicKey) {
        this.id = id;
        this.name = name;
        this.mcc = mcc;
        this.baseUrl = baseUrl;
        this.publicKey = publicKey;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public String mcc() {
        return mcc;
    }

    public URI baseUrl() {
        return baseUrl;
    }

    @Override
    public PublicKey publicKey() {
        return publicKey;
    }

    @Override
    public Listing listing(String sku) throws UnavailableException {
        String path = "/products/" + URLEncoder.encode(sku, StandardCharsets.UTF_8);
        ObjectNode body = send(HttpRequest.newBuilder(baseUrl.resolve(path)).GET());
        try {
            Listing listing = new Listing(sku, Json.text(body, "title"), Json.wholeNumber(body, "amount_cents"),
                    Json.text(body, "currency"));
            if (listing.title().length() <= MAX_TITLE_LENGTH && listing.amount() > 0) {
                return listing;
            }
        } catch (IllegalArgumentException e) {
            // Falls through.
        }
        throw new UnavailableException("The shop gave an unusable answer");
    }

    @Override
    public String requestQuote(String sku) throws UnavailableException {
        return field(post("/quotes", Json.object().put("sku", sku)), "quote");
    }

    @Override
    public String confirmOrder(String quoteId, String paymentReference) throws UnavailableException {
        return field(post("/orders", Json.object().put("quote_id", quoteId).put("payment", paymentReference)), "order");
    }

    private ObjectNode post(String path, ObjectNode body) throws UnavailableException {
        return send(HttpRequest.newBuilder(baseUrl.resolve(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.write(body))));
    }

    private static String field(ObjectNode body, String name) throws UnavailableException {
        try {
            return Json.text(body, name);
        } catch (IllegalArgumentException e) {
            throw new UnavailableException("The shop gave an unusable answer");
        }
    }

    private ObjectNode send(HttpRequest.Builder request) throws UnavailableException {
        try {
            HttpResponse<String> response = http.send(
                    request.timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                throw new UnavailableException("The shop does not have this product");
            }
            if (response.statusCode() == 200) {
                return Json.readObject(response.body());
            }
        } catch (IOException | IllegalArgumentException e) {
            // Falls through.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        throw new UnavailableException("The shop did not answer");
    }
}
