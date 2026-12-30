package dev.agentpay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import dev.agentpay.gateway.PaymentGateway;
import dev.agentpay.gateway.PaymentGateway.Charge;
import dev.agentpay.gateway.PaymentGateway.Paid;
import dev.agentpay.gateway.PaymentGateway.Refused;
import dev.agentpay.gateway.PaymentGateway.Unknown;
import dev.agentpay.iso.IsoGateway;
import dev.agentpay.iso.IsoMessage;
import dev.agentpay.iso.IsoTrace;
import dev.agentpay.iso.IssuerHost;
import dev.agentpay.iso.IssuerHost.Fault;
import dev.agentpay.iso.TestCard;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class IsoTest {
    private final TestClock clock = new TestClock();
    private final IsoTrace trace = new IsoTrace(clock);
    private IssuerHost host;

    @Before
    public void start() throws IOException {
        host = new IssuerHost(0, clock);
    }

    @After
    public void stop() throws IOException {
        host.close();
    }

    private PaymentGateway.Result pay(TestCard card, String key, long amount, String mcc) {
        return new IsoGateway(host.address(), card, Duration.ofMillis(300), trace)
                .charge(new Charge(key, amount, "eur", "Game", "pur", mcc, clock.instant()));
    }

    private String code(TestCard card, String key, long amount, String mcc) {
        return ((Refused) pay(card, key, amount, mcc)).code();
    }

    private List<String> sentTypes() {
        return trace.lines().stream().filter(IsoTrace.Line::sent).map(l -> l.text().substring(0, 4)).toList();
    }

    // ---- Message format ------------------------------------------------------------------------------------

    @Test
    public void encodesTheExactBytes() {
        IsoMessage m = new IsoMessage("0800").set(7, "0105100000").set(11, "1").set(70, "301");
        // Bits 1, 7, 11 in the first bitmap, 70 in the second.
        assertEquals("0800" + "8220000000000000" + "0400000000000000" + "0105100000" + "000001" + "301",
                new String(m.encode(), StandardCharsets.US_ASCII));
    }

    @Test
    public void decodesWhatItEncodes() {
        IsoMessage m = new IsoMessage("0200").set(2, "4111111111111111").set(4, "2799").set(38, "A1").set(48, "X=1")
                .set(90, "1".repeat(42));
        IsoMessage copy = IsoMessage.decode(m.encode());
        assertEquals(m.type(), copy.type());
        assertEquals(m.fields(), copy.fields());
        assertEquals("000000002799", copy.get(4));
    }

    @Test
    public void refusesMalformedMessages() {
        for (String bad : new String[] {"", "0200", "02x0" + "0".repeat(16), "0200" + "Z".repeat(16),
            "0200" + "1000000000000000" + "00000000279",      // amount cut short
            "0200" + "1000000000000000" + "000000002799" + "9", // leftover
            "0200" + "0800000000000000" + "1",                  // element 5 is not supported
            "0200" + "4000000000000000" + "99411"}) {           // length says 99
            assertThrows(bad, IllegalArgumentException.class,
                    () -> IsoMessage.decode(bad.getBytes(StandardCharsets.US_ASCII)));
        }
        assertThrows(IllegalArgumentException.class, () -> new IsoMessage("0200").set(4, "-5"));
        assertThrows(IllegalArgumentException.class, () -> new IsoMessage("0200").set(4, "1".repeat(13)));
    }

    @Test
    public void neverShowsTheCardNumber() {
        pay(TestCard.ACTIVE, "k", 10_00, "5816");
        assertFalse(trace.lines().isEmpty());
        for (IsoTrace.Line line : trace.lines()) {
            assertFalse(line.text(), line.text().contains("4111111111111111"));
        }
        assertTrue(trace.lines().get(0).text().contains("411111******1111"));
    }

    // ---- Issuer decisions ----------------------------------------------------------------------------------

    @Test
    public void approvesAndDeclinesLikeAnIssuer() {
        assertTrue(pay(TestCard.ACTIVE, "ok", 27_99, "5816") instanceof Paid);
        assertEquals("51", code(TestCard.LOW_BALANCE, "a", 10_01, "5816"));
        assertEquals("62", code(TestCard.BLOCKED, "b", 10_00, "5816"));
        assertEquals("54", code(TestCard.EXPIRED, "c", 10_00, "5816"));
        assertEquals("57", code(TestCard.ACTIVE, "d", 10_00, "6540"));
        assertEquals("61", code(TestCard.ACTIVE, "e", 200_01, "5816"));
        assertEquals(27_99, host.charged(TestCard.ACTIVE));
    }

    @Test
    public void enforcesTheCardsDailyLimits() {
        pay(TestCard.ACTIVE, "a", 200_00, "5816");
        pay(TestCard.ACTIVE, "b", 200_00, "5816");
        assertEquals("61", code(TestCard.ACTIVE, "c", 1, "5816"));
        clock.advance(Duration.ofHours(25));
        for (int i = 0; i < 10; i++) {
            assertTrue(pay(TestCard.ACTIVE, "n" + i, 1_00, "5816") instanceof Paid);
        }
        assertEquals("65", code(TestCard.ACTIVE, "last", 1_00, "5816"));
    }

    // ---- Repeats, timeouts and reversals -------------------------------------------------------------------

    @Test
    public void aRepeatGetsTheSameAnswerAndOneCharge() {
        PaymentGateway.Result first = pay(TestCard.ACTIVE, "same", 27_99, "5816");
        assertEquals(first, pay(TestCard.ACTIVE, "same", 27_99, "5816"));
        assertEquals(27_99, host.charged(TestCard.ACTIVE));
    }

    @Test
    public void aLostAnswerIsReversed() {
        host.setFault(Fault.LOSE_ANSWER);
        Refused refused = (Refused) pay(TestCard.ACTIVE, "k", 27_99, "5816");
        assertTrue("another provider may be tried", refused.technical());
        assertEquals(List.of("0200", "0400"), sentTypes());
        assertEquals("the money came back", 0, host.charged(TestCard.ACTIVE));
        host.setFault(Fault.NONE);
        assertEquals("a late repeat is never charged", "94", code(TestCard.ACTIVE, "k", 27_99, "5816"));
        assertEquals(0, host.charged(TestCard.ACTIVE));
    }

    @Test
    public void withoutAConfirmedReversalTheResultIsUnknown() {
        host.setFault(Fault.SILENT);
        assertTrue(pay(TestCard.ACTIVE, "k", 27_99, "5816") instanceof Unknown);
        assertEquals(List.of("0200", "0400", "0401", "0401"), sentTypes());
        host.setFault(Fault.NONE);
        assertTrue("the retry finds the original payment", pay(TestCard.ACTIVE, "k", 27_99, "5816") instanceof Paid);
        assertEquals(27_99, host.charged(TestCard.ACTIVE));
    }

    @Test
    public void unreachableOrDownHostIsATechnicalRefusal() throws IOException {
        host.setFault(Fault.DOWN);
        assertEquals(new Refused("91", "Issuer or switch inoperative", true), pay(TestCard.ACTIVE, "a", 1_00, "5816"));
        host.close();
        assertEquals("91", code(TestCard.ACTIVE, "b", 1_00, "5816"));
        assertTrue("nothing to reverse", sentTypes().stream().noneMatch("0400"::equals));
    }
}
