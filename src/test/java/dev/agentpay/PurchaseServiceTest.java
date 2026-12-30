package dev.agentpay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import dev.agentpay.core.Decline;
import dev.agentpay.core.EventLog;
import dev.agentpay.core.Keys;
import dev.agentpay.core.Policy;
import dev.agentpay.core.Purchase;
import dev.agentpay.core.Purchase.Status;
import dev.agentpay.core.PurchaseService;
import dev.agentpay.core.Quote;
import dev.agentpay.gateway.PaymentGateway;
import dev.agentpay.gateway.PaymentGateway.Charge;
import java.io.IOException;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.UnaryOperator;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class PurchaseServiceTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private static final class TestClock extends Clock {
        private volatile Instant now = Instant.parse("2027-01-05T10:00:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    private static final class TestGateway implements PaymentGateway {
        final List<Charge> charges = Collections.synchronizedList(new ArrayList<>());
        String name = "test";
        volatile Result next = new Paid("pay_1");

        @Override
        public String name() {
            return name;
        }

        @Override
        public Result charge(Charge charge) {
            charges.add(charge);
            if (next == null) {
                throw new IllegalStateException("simulated crash");
            }
            return next;
        }
    }

    private final TestClock clock = new TestClock();
    private final TestShop shop = new TestShop(clock);
    private final TestGateway gateway = new TestGateway();
    private final KeyPair userKey = Keys.generate();
    private EventLog log;
    private PurchaseService service;

    @Before
    public void start() throws IOException {
        Path file = folder.getRoot().toPath().resolve("audit.log");
        log = new EventLog(file);
        service = new PurchaseService(List.of(shop), Policy.DEFAULT, gateway, log, userKey, clock);
    }

    @After
    public void stop() throws IOException {
        log.close();
    }

    private void restart() throws IOException {
        stop();
        start();
    }

    private String propose(String sku, long max) throws Exception {
        PurchaseService.Proposal proposal = service.propose("shop", sku, max, 48, "because");
        assertTrue(proposal.decline().toString(), proposal.decline().isEmpty());
        return proposal.purchase().id();
    }

    private Decline.Code refused(String merchant, long max, long hours) throws Exception {
        return service.propose(merchant, "x" + max + hours, max, hours, "").decline().orElseThrow().code();
    }

    // ---- Normal life ---------------------------------------------------------------------------------------

    @Test
    public void paysTheQuotedPriceNotTheMaximum() throws Exception {
        Purchase p = service.approve(propose("game", 30_00));
        assertEquals(Status.PAID, p.status());
        assertEquals("order-q1", p.orderId());
        assertEquals(25_00, gateway.charges.get(0).amount());
    }

    @Test
    public void proposingNeverPays() throws Exception {
        propose("game", 30_00);
        assertTrue(gateway.charges.isEmpty());
    }

    @Test
    public void rejectedPurchaseCannotBeApproved() throws Exception {
        String id = propose("game", 30_00);
        service.reject(id);
        assertThrows(PurchaseService.ConflictException.class, () -> service.approve(id));
        assertTrue(gateway.charges.isEmpty());
    }

    @Test
    public void waitsWhilePriceIsTooHighThenBuys() throws Exception {
        shop.price = 40_00;
        String id = propose("game", 30_00);
        assertEquals(Status.WAITING, service.approve(id).status());
        assertTrue(gateway.charges.isEmpty());
        shop.price = 30_00;
        assertEquals(Status.PAID, service.retry(id).status());
        assertEquals(30_00, gateway.charges.get(0).amount());
    }

    @Test
    public void waitsWhenShopIsDown() throws Exception {
        shop.down = true;
        String id = propose("game", 30_00);
        assertEquals(Status.WAITING, service.approve(id).status());
        shop.down = false;
        assertEquals(Status.PAID, service.retry(id).status());
    }

    @Test
    public void approvalAndPendingProposalExpire() throws Exception {
        String pending = propose("a", 30_00);
        shop.price = 40_00;
        String waiting = propose("b", 30_00);
        service.approve(waiting);
        clock.advance(Duration.ofHours(24));
        assertEquals(Status.EXPIRED, service.find(pending).orElseThrow().status());
        assertEquals(Status.WAITING, service.find(waiting).orElseThrow().status());
        clock.advance(Duration.ofHours(24));
        assertThrows(PurchaseService.ConflictException.class, () -> service.retry(waiting));
        assertTrue(gateway.charges.isEmpty());
    }

    @Test
    public void bankRefusalIsFinalAndNotCountedAsSpent() throws Exception {
        gateway.next = new PaymentGateway.Refused("card_declined", "no");
        for (int i = 0; i < 4; i++) {
            assertEquals(Status.PAYMENT_FAILED, service.approve(propose("g" + i, 100_00)).status());
        }
        gateway.next = new PaymentGateway.Paid("pay");
        assertEquals(Status.PAID, service.approve(propose("ok", 100_00)).status());
    }

    @Test
    public void missedOrderIsSentAgainWithoutPayingTwice() throws Exception {
        shop.ordersDown = true;
        String id = propose("game", 30_00);
        Purchase p = service.approve(id);
        assertEquals(Status.PAID, p.status());
        assertEquals(null, p.orderId());
        shop.ordersDown = false;
        assertEquals("order-q1", service.retry(id).orderId());
        assertEquals(1, gateway.charges.size());
    }

    // ---- Proposal rules ------------------------------------------------------------------------------------

    @Test
    public void refusesBadProposals() throws Exception {
        assertEquals(Decline.Code.INVALID_MERCHANT, refused("evil", 10_00, 24));
        assertEquals(Decline.Code.INVALID_AMOUNT, refused("shop", 0, 24));
        assertEquals(Decline.Code.INVALID_AMOUNT, refused("shop", -5, 24));
        assertEquals(Decline.Code.AMOUNT_LIMIT, refused("shop", 100_01, 24));
        assertEquals(Decline.Code.AMOUNT_LIMIT, refused("shop", Long.MAX_VALUE, 24));
        assertEquals(Decline.Code.MANDATE_EXPIRED, refused("shop", 10_00, 0));
        assertEquals(Decline.Code.MANDATE_EXPIRED, refused("shop", 10_00, 721));
        assertEquals(Decline.Code.MANDATE_EXPIRED, refused("shop", 10_00, Long.MAX_VALUE));
    }

    @Test
    public void repeatedProposalReturnsTheSamePurchase() throws Exception {
        String id = propose("game", 30_00);
        assertEquals(id, propose("game", 30_00));
        assertEquals(Decline.Code.DUPLICATE,
                service.propose("shop", "game", 90_00, 48, "").decline().orElseThrow().code());
    }

    @Test
    public void agentCannotFloodTheHuman() throws Exception {
        for (int i = 0; i < 5; i++) {
            propose("g" + i, 10_00);
        }
        assertEquals(Decline.Code.FREQUENCY_LIMIT, refused("shop", 10_00, 24));
        for (int i = 0; i < 24; i++) {
            refused("shop", 10_00, 24);
        }
        int logged = service.list().size();
        assertEquals(Decline.Code.FREQUENCY_LIMIT, refused("shop", 10_00, 24));
        assertEquals("past the hourly limit nothing is stored", logged, service.list().size());
    }

    // ---- Dishonest quotes ----------------------------------------------------------------------------------

    private void assertDeclined(Decline.Code code, UnaryOperator<Quote> tamper) throws Exception {
        shop.tamper = tamper;
        Purchase p = service.approve(propose("game", 30_00));
        assertEquals(Status.DECLINED, p.status());
        assertTrue(p.note(), p.note().contains("(code " + code.iso + ")"));
        assertTrue(gateway.charges.isEmpty());
    }

    private static Quote quote(Quote q, String merchant, String sku, String title, long amount, String currency) {
        return new Quote(q.id(), merchant, sku, title, amount, currency, q.expiresAt());
    }

    @Test
    public void refusesSwappedMerchantProductTitleCurrencyAndAmount() throws Exception {
        assertDeclined(Decline.Code.INVALID_MERCHANT, q -> quote(q, "evil", q.sku(), q.title(), 25_00, "eur"));
        assertDeclined(Decline.Code.SECURITY_VIOLATION, q -> quote(q, "shop", "gift-card", q.title(), 25_00, "eur"));
        assertDeclined(Decline.Code.SECURITY_VIOLATION, q -> quote(q, "shop", q.sku(), "Gift card", 25_00, "eur"));
        assertDeclined(Decline.Code.INVALID_AMOUNT, q -> quote(q, "shop", q.sku(), q.title(), 25_00, "usd"));
        assertDeclined(Decline.Code.INVALID_AMOUNT, q -> quote(q, "shop", q.sku(), q.title(), -1, "eur"));
        assertDeclined(Decline.Code.SECURITY_VIOLATION, q -> new Quote(q.id(), "shop", q.sku(), q.title(), 25_00,
                "eur", clock.instant()));
    }

    @Test
    public void refusesQuoteSignedByAnotherKey() throws Exception {
        shop.signingKey = Keys.generate();
        assertDeclined(Decline.Code.SECURITY_VIOLATION, q -> q);
    }

    @Test
    public void refusesReplayedQuote() throws Exception {
        shop.tamper = q -> new Quote("same", "shop", "game", "Title of game", 25_00, "eur", q.expiresAt());
        assertEquals(Status.PAID, service.approve(propose("game", 30_00)).status());
        Purchase second = service.approve(propose("game", 30_00));
        assertEquals(Status.DECLINED, second.status());
        assertTrue(second.note().contains("94"));
        assertEquals(1, gateway.charges.size());
    }

    // ---- Budget --------------------------------------------------------------------------------------------

    @Test
    public void enforcesThirtyDayBudget() throws Exception {
        shop.price = 100_00;
        assertEquals(Status.PAID, service.approve(propose("a", 100_00)).status());
        shop.price = 50_01;
        assertEquals(Status.DECLINED, service.approve(propose("b", 60_00)).status());
        shop.price = 50_00;
        assertEquals(Status.PAID, service.approve(propose("c", 60_00)).status());
        clock.advance(Duration.ofDays(31));
        assertEquals(Status.PAID, service.approve(propose("d", 60_00)).status());
    }

    @Test
    public void enforcesDailyCount() throws Exception {
        shop.price = 1_00;
        for (int i = 0; i < 3; i++) {
            assertEquals(Status.PAID, service.approve(propose("g" + i, 2_00)).status());
        }
        assertEquals(Status.DECLINED, service.approve(propose("g3", 2_00)).status());
    }

    @Test
    public void simultaneousApprovalsCannotOverspend() throws Exception {
        shop.price = 60_00;
        List<Callable<Purchase>> approvals = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            String id = propose("g" + i, 60_00);
            approvals.add(() -> service.approve(id));
        }
        ExecutorService threads = Executors.newFixedThreadPool(5);
        try {
            for (var future : threads.invokeAll(approvals)) {
                future.get();
            }
        } finally {
            threads.shutdown();
        }
        assertEquals("two times 60 fits in 150, three times does not", 2, gateway.charges.size());
    }

    // ---- Unclear payments ----------------------------------------------------------------------------------

    @Test
    public void unclearPaymentCountsAsSpentAndIsRetriedWithTheSameKey() throws Exception {
        shop.price = 100_00;
        gateway.next = new PaymentGateway.Unknown("timeout");
        String id = propose("a", 100_00);
        assertEquals(Status.PAYMENT_UNKNOWN, service.approve(id).status());
        shop.price = 60_00;
        assertEquals(Status.DECLINED, service.approve(propose("b", 60_00)).status());

        gateway.next = new PaymentGateway.Paid("pay");
        assertEquals(Status.PAID, service.retry(id).status());
        assertEquals(2, gateway.charges.size());
        assertEquals("same key and same amount", gateway.charges.get(0), gateway.charges.get(1));
    }

    @Test
    public void crashDuringPaymentIsRecoveredAfterRestart() throws Exception {
        gateway.next = null;
        String id = propose("game", 30_00);
        assertThrows(IllegalStateException.class, () -> service.approve(id));
        restart();
        assertEquals(Status.PAYMENT_UNKNOWN, service.find(id).orElseThrow().status());
        gateway.next = new PaymentGateway.Paid("pay");
        assertEquals(Status.PAID, service.retry(id).status());
        assertEquals(gateway.charges.get(0).idempotencyKey(), gateway.charges.get(1).idempotencyKey());
    }

    @Test
    public void refusesUnsafeRetries() throws Exception {
        gateway.next = new PaymentGateway.Unknown("timeout");
        String id = propose("game", 30_00);
        service.approve(id);
        gateway.name = "other";
        assertThrows(PurchaseService.ConflictException.class, () -> service.retry(id));
        gateway.name = "test";
        clock.advance(Duration.ofHours(24));
        assertThrows(PurchaseService.ConflictException.class, () -> service.retry(id));
        assertEquals(1, gateway.charges.size());
    }

    @Test
    public void stateSurvivesRestart() throws Exception {
        String paid = propose("a", 30_00);
        service.approve(paid);
        propose("b", 30_00);
        List<Purchase> before = service.list();
        restart();
        assertEquals(before, service.list());
        assertNotEquals(0, before.size());
    }
}
