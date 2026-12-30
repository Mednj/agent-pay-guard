package dev.agentpay;

import dev.agentpay.core.Keys;
import dev.agentpay.core.Merchant;
import dev.agentpay.core.Quote;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.util.function.UnaryOperator;

/** A merchant that a test can turn dishonest. */
final class TestShop implements Merchant {
    final KeyPair key = Keys.generate();
    private final Clock clock;
    String mcc = "5816";
    long price = 25_00;
    boolean down;
    boolean ordersDown;
    KeyPair signingKey = key;
    UnaryOperator<Quote> tamper = q -> q;
    private int counter;

    TestShop(Clock clock) {
        this.clock = clock;
    }

    @Override
    public String id() {
        return "shop";
    }

    @Override
    public String name() {
        return "Shop";
    }

    @Override
    public String mcc() {
        return mcc;
    }

    @Override
    public PublicKey publicKey() {
        return key.getPublic();
    }

    @Override
    public Listing listing(String sku) {
        return new Listing(sku, "Title of " + sku, price, "eur");
    }

    @Override
    public String requestQuote(String sku) throws UnavailableException {
        if (down) {
            throw new UnavailableException("down");
        }
        Quote quote = new Quote("q" + ++counter, "shop", sku, "Title of " + sku, price, "eur",
                clock.instant().plus(Duration.ofMinutes(5)));
        return tamper.apply(quote).sign(signingKey.getPrivate());
    }

    @Override
    public String confirmOrder(String quoteId, String paymentReference) throws UnavailableException {
        if (ordersDown) {
            throw new UnavailableException("down");
        }
        return "order-" + quoteId;
    }
}
