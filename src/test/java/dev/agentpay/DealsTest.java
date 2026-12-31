package dev.agentpay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import dev.agentpay.core.Keys;
import dev.agentpay.core.Merchant;
import dev.agentpay.core.Quote;
import dev.agentpay.shop.Deals;
import dev.agentpay.shop.Shop;
import dev.agentpay.shop.ShopClient;
import dev.agentpay.web.Http;
import java.io.IOException;
import java.net.URI;
import java.security.KeyPair;
import java.time.Duration;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** Runs against a local imitation of the Deals Watcher feed. */
public class DealsTest {
    private static final String LINK = "https://www.vinted.fr/items/7";

    private final TestClock clock = new TestClock();
    private final KeyPair key = Keys.generate();
    private String url = LINK;
    private long price = 21_00;
    private int status = 200;
    private String authorization;
    private Http.Running watcher;
    private Http.Running shop;
    private ShopClient client;

    @Before
    public void start() throws IOException {
        watcher = Http.start("127.0.0.1", 0, request -> {
            authorization = request.header("authorization");
            return new Http.Response(status, "application/json", "{\"deals\":[{\"id\":\"deal-7\",\"title\":\"Astro Bot PS5\","
                    + "\"watch\":\"Astro Bot\",\"source\":\"vinted\",\"condition\":\"used\",\"shipping_known\":false,"
                    + "\"price_cents\":" + price + ",\"url\":\"" + url + "\"}]}");
        });
        Deals deals = new Deals(URI.create("http://127.0.0.1:" + watcher.port()), "secret", clock);
        shop = Http.start("127.0.0.1", 0, new Shop("deals-watcher", deals, key, clock));
        client = new ShopClient("deals-watcher", "Deals Watcher", "5931",
                URI.create("http://127.0.0.1:" + shop.port()), key.getPublic());
    }

    @After
    public void stop() {
        shop.close();
        watcher.close();
    }

    @Test
    public void sellsTheWatchersDealAndReturnsTheOriginalLink() throws Exception {
        Quote quote = Quote.verify(client.requestQuote("deal-7"), key.getPublic());
        assertEquals("Bearer secret", authorization);
        assertEquals(21_00, quote.amount());
        String order = client.confirmOrder(quote.id(), "ref");
        assertTrue(order, order.contains("the seller was not paid") && order.endsWith(LINK));
    }

    @Test
    public void followsPriceChanges() throws Exception {
        assertEquals(21_00, client.listing("deal-7").amount());
        price = 18_00;
        clock.advance(Duration.ofSeconds(11));
        assertEquals(18_00, client.listing("deal-7").amount());
    }

    @Test
    public void neverSellsAtAnOldPriceWhenTheWatcherIsDown() throws Exception {
        client.listing("deal-7");
        status = 500;
        clock.advance(Duration.ofSeconds(11));
        assertThrows(Merchant.UnavailableException.class, () -> client.requestQuote("deal-7"));
    }

    @Test
    public void dropsOffersThatLeadElsewhere() {
        for (String bad : new String[] {"http://www.vinted.fr/1", "https://evil.example/1", "https://www.vinted.fr@evil.example/1",
                "javascript:alert(1)"}) {
            url = bad;
            clock.advance(Duration.ofSeconds(11));
            assertThrows(bad, Merchant.UnavailableException.class, () -> client.listing("deal-7"));
        }
    }
}
