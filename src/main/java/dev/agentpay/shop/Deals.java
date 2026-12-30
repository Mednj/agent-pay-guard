package dev.agentpay.shop;

import com.fasterxml.jackson.databind.JsonNode;
import dev.agentpay.core.Json;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * Real offers found by PS5 Deal Watcher. The Guard only pays test money for them: these sellers cannot be paid
 * through a sandbox, so the buyer gets the original link and finishes there.
 */
public final class Deals implements Catalogue {
    private static final Duration CACHE = Duration.ofSeconds(10);
    private static final Set<String> SITES = Set.of("www.dealabs.com", "dealabs.com", "www.leboncoin.fr", "leboncoin.fr",
            "www.vinted.fr", "vinted.fr", "bons-plans.easycash.fr", "www.easycash.fr");

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final HttpRequest request;
    private final Clock clock;
    private List<Product> latest = List.of();
    private Instant fetchedAt = Instant.MIN;

    public Deals(URI watcher, String token, Clock clock) {
        this.request = HttpRequest.newBuilder(watcher.resolve("/api/deals")).timeout(Duration.ofSeconds(4))
                .header("Authorization", "Bearer " + token).build();
        this.clock = clock;
    }

    /** Fails instead of returning old prices when the watcher does not answer. */
    @Override
    public synchronized Collection<Product> products() {
        Instant now = clock.instant();
        if (now.isAfter(fetchedAt.plus(CACHE))) {
            latest = fetch();
            fetchedAt = now;
        }
        return latest;
    }

    private List<Product> fetch() {
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IOException("PS5 Deal Watcher answered HTTP " + response.statusCode());
            }
            List<Product> products = new ArrayList<>();
            for (JsonNode deal : Json.readObject(response.body()).path("deals")) {
                String link = deal.path("url").asText();
                long amount = deal.path("price_cents").asLong();
                if (amount > 0 && onKnownSite(link)) {
                    products.add(new Product(deal.path("id").asText(), deal.path("title").asText(), describe(deal), amount, link));
                }
            }
            return List.copyOf(products);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (IllegalArgumentException e) {
            throw new UncheckedIOException(new IOException("PS5 Deal Watcher gave an unusable answer", e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UncheckedIOException(new IOException("Interrupted", e));
        }
    }

    private static String describe(JsonNode deal) {
        return deal.path("game").asText() + ". Found on " + deal.path("source").asText() + ", condition "
                + deal.path("condition").asText() + (deal.path("shipping_known").asBoolean() ? "." : ". Shipping cost unknown.");
    }

    private static boolean onKnownSite(String link) {
        try {
            URI uri = URI.create(link);
            return "https".equals(uri.getScheme()) && uri.getUserInfo() == null && uri.getHost() != null
                    && SITES.contains(uri.getHost());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
