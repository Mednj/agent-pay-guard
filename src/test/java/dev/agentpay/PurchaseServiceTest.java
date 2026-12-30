package dev.agentpay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import dev.agentpay.core.Decline;
import dev.agentpay.core.EventLog;
import dev.agentpay.core.Json;
import dev.agentpay.core.Keys;
import dev.agentpay.core.Policy;
import dev.agentpay.core.Purchase;
import dev.agentpay.core.Purchase.Status;
import dev.agentpay.core.PurchaseService;
import dev.agentpay.core.Quote;
import dev.agentpay.gateway.PaymentGateway;
import dev.agentpay.gateway.PaymentGateway.Charge;
import dev.agentpay.gateway.PaymentSwitch;
import java.io.IOException;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.Set;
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

    private static final class TestGateway implements PaymentGateway {
        final List<Charge> charges = Collections.synchronizedList(new ArrayList<>());
        final String name;
        volatile Result next = new Paid("pay_1");

        TestGateway(String name) {
            this.name = name;
        }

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
    private final TestGateway gateway = new TestGateway("test");
    private final TestGateway second = new TestGateway("second");
    private Policy policy = Policy.DEFAULT;
    private List<PaymentSwitch.Route> routes = List.of(route(gateway, 1_000_00));
    private PaymentSwitch paymentSwitch;
    private final KeyPair userKey = Keys.generate();
    private EventLog log;
    private PurchaseService service;

    @Before
    public void start() throws IOException {
        Path file = folder.getRoot().toPath().resolve("audit.log");
        log = new EventLog(file);
        paymentSwitch = new PaymentSwitch(routes, clock);
        service = new PurchaseService(List.of(shop), policy, paymentSwitch, log, userKey, clock);
    }

    private static PaymentSwitch.Route route(PaymentGateway gateway, long maxAmount) {
        return new PaymentSwitch.Route(gateway, maxAmount, 1_000_00, Set.of("eur"));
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
        PurchaseService.Proposal proposal = service.propose("agent", "shop", sku, max, 48, "because");
        assertTrue(proposal.decline().toString(), proposal.decline().isEmpty());
        return proposal.purchase().id();
    }

    private Decline.Code refused(String merchant, long max, long hours) throws Exception {
        return service.propose("agent", merchant, "x" + max + hours, max, hours, "").decline().orElseThrow().code();
    }

    // ---- Normal life ---------------------------------------------------------------------------------------

    @Test
    public void paysTheQuotedPriceNotTheMaximum() throws Exception {
        Purchase p = service.approve(propose("game", 30_00));
        assertEquals(Status.PAID, p.status());
        assertEquals("order-q1", p.payment().orderId());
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
        gateway.next = new PaymentGateway.Refused("card_declined", "no", false);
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
        assertEquals(null, p.payment().orderId());
        shop.ordersDown = false;
        assertEquals("order-q1", service.retry(id).payment().orderId());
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
                service.propose("agent", "shop", "game", 90_00, 48, "").decline().orElseThrow().code());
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
        assertEquals(code.iso, p.code());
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
        assertEquals("94", second.code());
        assertEquals(1, gateway.charges.size());
    }

    // ---- Budget --------------------------------------------------------------------------------------------

    @Test
    public void enforcesDailyAndThirtyDayBudgets() throws Exception {
        shop.price = 100_00;
        assertEquals(Status.PAID, service.approve(propose("a", 100_00)).status());
        shop.price = 50_01;
        assertEquals("61", service.approve(propose("b", 60_00)).code());
        shop.price = 50_00;
        assertEquals("exactly at the daily limit", Status.PAID, service.approve(propose("c", 60_00)).status());
        clock.advance(Duration.ofHours(25));
        shop.price = 100_00;
        assertEquals(Status.PAID, service.approve(propose("d", 100_00)).status());
        clock.advance(Duration.ofHours(25));
        shop.price = 50_01;
        assertEquals("250 already spent this month", "61", service.approve(propose("e", 60_00)).code());
        clock.advance(Duration.ofDays(31));
        assertEquals(Status.PAID, service.approve(propose("f", 60_00)).status());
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
        routes = List.of(route(second, 1_000_00));
        restart();
        assertThrows("never in another provider", PurchaseService.ConflictException.class, () -> service.retry(id));
        routes = List.of(route(gateway, 1_000_00));
        restart();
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

    // ---- Merchant categories and configuration -------------------------------------------------------------

    @Test
    public void refusesForbiddenMerchantCategories() throws Exception {
        shop.mcc = "6540";
        assertEquals(Decline.Code.NOT_PERMITTED, refused("shop", 10_00, 24));
        shop.mcc = "5816";
        String id = propose("game", 30_00);
        shop.mcc = "7995";
        assertEquals("checked again at payment time", "57", service.approve(id).code());
        assertTrue(gateway.charges.isEmpty());
    }

    @Test
    public void limitsCanBeConfiguredButNotMistyped() throws Exception {
        Properties p = new Properties();
        p.setProperty("max_per_purchase_cents", "2000");
        policy = Policy.DEFAULT.with(p);
        restart();
        assertEquals(Decline.Code.AMOUNT_LIMIT, refused("shop", 20_01, 24));
        p.setProperty("max_per_purchse_cents", "1");
        assertThrows(IllegalArgumentException.class, () -> Policy.DEFAULT.with(p));
        Properties negative = new Properties();
        negative.setProperty("max_per_day_cents", "-1");
        assertThrows(IllegalArgumentException.class, () -> Policy.DEFAULT.with(negative));
    }

    // ---- Buying without the human --------------------------------------------------------------------------

    private String waiting(String sku, long max) throws Exception {
        shop.price = max + 1;
        String id = propose(sku, max);
        assertEquals(Status.WAITING, service.approve(id).status());
        return id;
    }

    private Status status(String id) {
        return service.find(id).orElseThrow().status();
    }

    @Test
    public void buysByItselfWhenThePriceDrops() throws Exception {
        String id = waiting("game", 30_00);
        service.checkWaiting();
        assertEquals(Status.WAITING, status(id));
        shop.price = 29_00;
        service.checkWaiting();
        service.checkWaiting();
        assertEquals(Status.PAID, status(id));
        assertEquals("once", 1, gateway.charges.size());
    }

    @Test
    public void anUnchangedPriceDoesNotFillTheLog() throws Exception {
        waiting("game", 30_00);
        int before = log.size();
        for (int i = 0; i < 100; i++) {
            service.checkWaiting();
        }
        assertEquals(before, log.size());
    }

    @Test
    public void asksTheHumanAgainAboveTheUnattendedAmount() throws Exception {
        String id = waiting("game", 60_00);
        shop.price = 50_01;
        service.checkWaiting();
        assertEquals(Status.CONFIRMATION_REQUIRED, status(id));
        assertEquals("1A", service.find(id).orElseThrow().code());
        service.checkWaiting();
        assertTrue("the timer never pays it", gateway.charges.isEmpty());
        assertEquals(Status.PAID, service.retry(id).status());
    }

    @Test
    public void asksTheHumanAgainAfterTheUnattendedTotal() throws Exception {
        String a = waiting("a", 50_00);
        String b = waiting("b", 50_00);
        shop.price = 45_00;
        service.checkWaiting();
        assertEquals(Status.PAID, status(a));
        assertEquals("90 is above the running total of 80", Status.CONFIRMATION_REQUIRED, status(b));
        clock.advance(Duration.ofSeconds(1));
        assertEquals("confirming resets the counter", Status.PAID, service.retry(b).status());
        assertEquals(0, service.usage().unattendedSinceApproval());
    }

    @Test
    public void asksTheHumanAgainWhenThePriceIsTooGoodToBeTrue() throws Exception {
        String id = waiting("game", 30_00);
        shop.price = 2_00;
        service.checkWaiting();
        assertEquals(Status.CONFIRMATION_REQUIRED, status(id));
    }

    @Test
    public void frozenAgentCanNeitherProposeNorBuyLater() throws Exception {
        String id = waiting("game", 30_00);
        service.setFrozen(true);
        restart();
        assertTrue("survives a restart", service.isFrozen());
        shop.price = 20_00;
        service.checkWaiting();
        assertEquals(Status.WAITING, status(id));
        assertEquals(Decline.Code.RESTRICTED, refused("shop", 10_00, 24));
        service.setFrozen(false);
        service.checkWaiting();
        assertEquals(Status.PAID, status(id));
    }

    @Test
    public void agentCanOnlyWithdrawWhatNobodyApproved() throws Exception {
        String id = propose("game", 30_00);
        assertEquals(Status.WITHDRAWN, service.withdraw(id).status());
        String approved = waiting("other", 30_00);
        assertThrows(PurchaseService.ConflictException.class, () -> service.withdraw(approved));
    }

    // ---- Switch --------------------------------------------------------------------------------------------

    private void twoProviders(long firstLimit) throws IOException {
        routes = List.of(route(gateway, firstLimit), route(second, 1_000_00));
        restart();
    }

    @Test
    public void movesToTheNextProviderOnlyWhenNothingWasCharged() throws Exception {
        twoProviders(1_000_00);
        gateway.next = new PaymentGateway.Refused("91", "down", true);
        Purchase p = service.approve(propose("a", 30_00));
        assertEquals(Status.PAID, p.status());
        assertEquals("second", p.payment().route());

        gateway.next = new PaymentGateway.Unknown("timeout");
        assertEquals("the money may be gone", Status.PAYMENT_UNKNOWN, service.approve(propose("b", 30_00)).status());
        gateway.next = new PaymentGateway.Refused("51", "no money", false);
        assertEquals("a bank decline is final", Status.PAYMENT_FAILED, service.approve(propose("c", 30_00)).status());
        assertEquals(1, second.charges.size());
    }

    @Test
    public void respectsProviderLimits() throws Exception {
        twoProviders(20_00);
        assertEquals("second", service.approve(propose("a", 30_00)).payment().route());
        routes = List.of(route(gateway, 20_00));
        restart();
        assertEquals("92", service.approve(propose("b", 30_00)).code());
    }

    @Test
    public void skipsAProviderThatKeepsFailing() throws Exception {
        twoProviders(1_000_00);
        for (int i = 0; i < 3; i++) {
            paymentSwitch.report("test", new PaymentGateway.Refused("91", "down", true));
        }
        assertTrue(paymentSwitch.isDown("test"));
        service.approve(propose("a", 30_00));
        assertTrue(gateway.charges.isEmpty());
        clock.advance(Duration.ofMinutes(2));
        service.approve(propose("b", 30_00));
        assertEquals("tried again after a minute", 1, gateway.charges.size());
    }

    @Test
    public void waitsWhenEveryProviderIsDown() throws Exception {
        for (int i = 0; i < 3; i++) {
            paymentSwitch.report("test", new PaymentGateway.Unknown("timeout"));
        }
        String id = propose("game", 30_00);
        assertEquals(Status.WAITING, service.approve(id).status());
        clock.advance(Duration.ofMinutes(2));
        service.checkWaiting();
        assertEquals(Status.PAID, status(id));
    }

    // ---- Upgrades ------------------------------------------------------------------------------------------

    @Test
    public void readsTheLogOfTheFirstVersion() throws Exception {
        long at = clock.millis();
        for (String line : new String[] {
            "{'at':1,'type':'PROPOSED','purchase':'p1','merchant':'shop','sku':'s','title':'T','price_seen':2799,"
                    + "'max_amount':3000,'currency':'eur','valid_hours':24,'approve_before':9999999999,'agent_reason':''}",
            "{'at':1,'type':'APPROVED','purchase':'p1','mandate':'x','expires_at':9999999999}",
            "{'at':1,'type':'PAYMENT_STARTED','purchase':'p1','quote':'q','amount':2799,'via':'simulator'}",
            "{'at':1,'type':'PAID','purchase':'p1','payment':'sim_1'}",
            "{'at':1,'type':'ORDER_CONFIRMED','purchase':'p1','order':'ORD-1'}"}) {
            log.append(Json.readObject(line.replace("'at':1", "'at':" + at).replace('\'', '"')));
        }
        restart();
        Purchase p = service.find("p1").orElseThrow();
        assertEquals(Status.PAID, p.status());
        assertEquals("ORD-1", p.payment().orderId());
        assertEquals("still counts", 27_99, service.usage().spentLast30Days());
    }
}
