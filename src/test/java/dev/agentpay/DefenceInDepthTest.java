package dev.agentpay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.agentpay.core.Check;
import dev.agentpay.core.Mandate;
import dev.agentpay.core.Policy;
import dev.agentpay.core.Quote;
import dev.agentpay.gateway.PaymentGateway;
import dev.agentpay.gateway.PaymentGateway.Charge;
import dev.agentpay.gateway.PaymentSwitch;
import dev.agentpay.iso.IsoGateway;
import dev.agentpay.iso.IsoMessage;
import dev.agentpay.iso.IsoTrace;
import dev.agentpay.iso.TestCard;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

/** Rules that an earlier check normally makes unreachable. They must still hold on their own. */
public class DefenceInDepthTest {
    private final TestClock clock = new TestClock();

    private Quote quote(long amount) {
        return new Quote("q", "shop", "game", "Game", amount, "eur", clock.instant().plusSeconds(60));
    }

    private static boolean passed(List<Check> checks, String rule) {
        return checks.stream().filter(c -> c.rule().equals(rule)).findFirst().orElseThrow().passed();
    }

    @Test
    public void anExpiredMandateNeverPasses() {
        Mandate mandate = new Mandate("m", "p", "shop", "game", "Game", 30_00, "eur", clock.instant());
        assertFalse(passed(Policy.DEFAULT.binding(mandate, quote(25_00), clock.instant()), "not-expired"));
        assertTrue(passed(Policy.DEFAULT.binding(mandate, quote(25_00), clock.instant().minusSeconds(1)), "not-expired"));
    }

    @Test
    public void theLimitPerPurchaseIsCheckedAgainAtPayment() {
        var nothingSpent = new Policy.Usage(0, 0, 0, 0, false);
        assertTrue(passed(Policy.DEFAULT.spending(quote(100_00), "5816", nothingSpent), "per-purchase"));
        assertFalse(passed(Policy.DEFAULT.spending(quote(100_01), "5816", nothingSpent), "per-purchase"));
    }

    @Test
    public void aProvidersDailyVolumeIncludesWhatItAlreadyTook() {
        PaymentGateway gateway = new PaymentGateway() {
            @Override
            public String name() {
                return "test";
            }

            @Override
            public Result charge(Charge charge) {
                return new Paid("x");
            }
        };
        PaymentSwitch paymentSwitch = new PaymentSwitch(
                List.of(new PaymentSwitch.Route(gateway, 100_00, 150_00, Set.of("eur"))), clock);
        assertTrue(paymentSwitch.evaluate(50_00, "eur", Map.of("test", 100_00L), Set.of()).get(0).usable());
        assertFalse(paymentSwitch.evaluate(50_01, "eur", Map.of("test", 100_00L), Set.of()).get(0).usable());
    }

    @Test
    public void anApprovalForAnotherRequestIsNotAccepted() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread host = new Thread(() -> {
                try {
                    while (true) {
                        answerWithAnotherTraceNumber(server.accept());
                    }
                } catch (java.io.IOException e) {
                    // The test is over.
                }
            });
            host.setDaemon(true);
            host.start();
            var gateway = new IsoGateway(new InetSocketAddress(server.getInetAddress(), server.getLocalPort()),
                    TestCard.ACTIVE, Duration.ofMillis(300), new IsoTrace(clock));
            var result = gateway.charge(new Charge("key", 10_00, "eur", "Game", "pur", "5816", clock.instant()));
            assertEquals(PaymentGateway.Unknown.class, result.getClass());
        }
    }

    private static void answerWithAnotherTraceNumber(Socket socket) throws java.io.IOException {
        try (socket) {
            byte[] bytes = new byte[new DataInputStream(socket.getInputStream()).readUnsignedShort()];
            new DataInputStream(socket.getInputStream()).readFully(bytes);
            IsoMessage request = IsoMessage.decode(bytes);
            long other = (Long.parseLong(request.get(11)) + 1) % 1_000_000;
            byte[] answer = new IsoMessage(request.type().substring(0, 2) + "10").copy(request, 2, 3, 4, 7, 32, 37, 42, 49)
                    .set(11, Long.toString(other)).set(38, "100001").set(39, "00").encode();
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeShort(answer.length);
            out.write(answer);
            out.flush();
        }
    }
}
