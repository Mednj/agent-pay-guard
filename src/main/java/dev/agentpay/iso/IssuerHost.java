package dev.agentpay.iso;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * A simulated issuing bank that speaks ISO 8583 over TCP. It keeps its own card limits, which know nothing about the
 * Guard's. Balances live in memory and start again with the program.
 */
public final class IssuerHost implements AutoCloseable {
    private static final long MAX_PER_TRANSACTION = 200_00;
    private static final long MAX_PER_DAY = 400_00;
    private static final int MAX_COUNT_PER_DAY = 10;
    /** Quasi-cash, stored value and gambling. */
    private static final Set<String> BLOCKED_MCCS = Set.of("6051", "6540", "7995");
    private static final Map<String, String> MEANINGS = Map.ofEntries(
            Map.entry("00", "Approved"), Map.entry("12", "Invalid transaction"), Map.entry("13", "Invalid amount"),
            Map.entry("14", "Invalid card number"), Map.entry("30", "Format error"),
            Map.entry("51", "Insufficient funds"), Map.entry("54", "Expired card"),
            Map.entry("57", "Transaction not permitted to cardholder"), Map.entry("61", "Exceeds amount limit"),
            Map.entry("62", "Restricted card"), Map.entry("65", "Exceeds frequency limit"),
            Map.entry("91", "Issuer or switch inoperative"), Map.entry("94", "Duplicate transmission"),
            Map.entry("96", "System malfunction"));

    /** Failures that the demo and the tests can switch on. */
    public enum Fault {
        NONE,
        /** Approves the payment, but the answer never arrives. The reversal works. */
        LOSE_ANSWER,
        /** Same, and the reversals get no answer either. */
        SILENT,
        /** Answers 91 to every payment. */
        DOWN
    }

    private record Entry(String pan, long amount, Instant at, String code, String authorization, boolean reversed) {}

    private final Map<String, Entry> ledger = new HashMap<>();
    private final ServerSocket server;
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final CountDownLatch stopped = new CountDownLatch(1);
    private final Clock clock;
    private Fault fault = Fault.NONE;
    private int authorizations = 100_000;

    public IssuerHost(int port, Clock clock) throws IOException {
        this.clock = clock;
        server = new ServerSocket();
        server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
        threads.execute(this::listen);
    }

    public InetSocketAddress address() {
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), server.getLocalPort());
    }

    public synchronized void setFault(Fault fault) {
        this.fault = fault;
    }

    public static String meaning(String code) {
        return MEANINGS.getOrDefault(code, "Declined");
    }

    /** What a card has really been charged, for tests. */
    public synchronized long charged(TestCard card) {
        return charged(card.pan, Instant.MIN);
    }

    private void listen() {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                threads.execute(() -> serve(socket));
            } catch (IOException e) {
                // Closed, or one bad connection.
            }
        }
        stopped.countDown();
    }

    private void serve(Socket socket) {
        try (socket; IsoChannel channel = new IsoChannel(socket)) {
            socket.setSoTimeout(30_000);
            while (true) {
                IsoMessage answer = handle(channel.receive());
                if (answer != null) {
                    channel.send(answer);
                }
            }
        } catch (EOFException e) {
            // The caller hung up, which is how every exchange ends.
        } catch (IOException e) {
            System.err.println("Card host: " + e.getMessage());
        }
    }

    /** Returns null to stay silent. */
    private synchronized IsoMessage handle(IsoMessage request) {
        return switch (request.type()) {
            case "0200", "0201" -> {
                if (fault == Fault.DOWN) {
                    yield answer(request, "0210", "91");
                }
                IsoMessage answer = pay(request);
                yield fault == Fault.LOSE_ANSWER || fault == Fault.SILENT ? null : answer;
            }
            case "0400", "0401" -> fault == Fault.SILENT ? null : reverse(request);
            case "0800" -> answer(request, "0810", "00");
            default -> answer(request, request.type().substring(0, 2) + "10", "12");
        };
    }

    private IsoMessage pay(IsoMessage request) {
        for (int required : new int[] {2, 4, 7, 11, 14, 18, 37, 49}) {
            if (request.get(required) == null) {
                return answer(request, "0210", "30");
            }
        }
        String key = key(request);
        Entry known = ledger.get(key);
        if (known == null) {
            long amount = Long.parseLong(request.get(4));
            String code = decide(request, amount);
            known = new Entry(request.get(2), amount, clock.instant(), code,
                    code.equals("00") ? Integer.toString(++authorizations) : null, false);
            ledger.put(key, known);
        } else if (known.reversed()) {
            // The reversal overtook the request, or this is a late repeat. Never charge it.
            return answer(request, "0210", "94");
        }
        // A repeat gets the first answer again.
        IsoMessage answer = answer(request, "0210", known.code());
        return known.authorization() == null ? answer : answer.set(38, known.authorization());
    }

    private String decide(IsoMessage request, long amount) {
        String pan = request.get(2);
        TestCard card = null;
        for (TestCard candidate : TestCard.values()) {
            card = candidate.pan.equals(pan) ? candidate : card;
        }
        Instant dayAgo = clock.instant().minus(Duration.ofHours(24));
        if (card == null) {
            return "14";
        }
        if (card.blocked) {
            return "62";
        }
        String month = DateTimeFormatter.ofPattern("yyMM").withZone(ZoneOffset.UTC).format(clock.instant());
        if (!card.expiry.equals(request.get(14)) || card.expiry.compareTo(month) < 0) {
            return "54";
        }
        if (amount <= 0) {
            return "13";
        }
        if (BLOCKED_MCCS.contains(request.get(18))) {
            return "57";
        }
        if (amount > MAX_PER_TRANSACTION || amount > MAX_PER_DAY - charged(pan, dayAgo)) {
            return "61";
        }
        if (approved(pan, dayAgo).size() >= MAX_COUNT_PER_DAY) {
            return "65";
        }
        return amount > card.balance - charged(pan, Instant.MIN) ? "51" : "00";
    }

    private IsoMessage reverse(IsoMessage request) {
        String key = key(request);
        Entry e = ledger.get(key);
        // An unknown payment is remembered as reversed too, in case it arrives late.
        ledger.put(key, e == null
                ? new Entry(request.get(2), 0, clock.instant(), "94", null, true)
                : new Entry(e.pan(), e.amount(), e.at(), e.code(), e.authorization(), true));
        return answer(request, "0410", "00");
    }

    private List<Entry> approved(String pan, Instant since) {
        List<Entry> entries = new ArrayList<>();
        for (Entry e : ledger.values()) {
            if (e.pan().equals(pan) && e.code().equals("00") && !e.reversed() && e.at().isAfter(since)) {
                entries.add(e);
            }
        }
        return entries;
    }

    private long charged(String pan, Instant since) {
        return approved(pan, since).stream().mapToLong(Entry::amount).sum();
    }

    /** Card, trace number, transmission time and reference identify a transaction. */
    private static String key(IsoMessage m) {
        return m.get(2) + "/" + m.get(11) + "/" + m.get(7) + "/" + m.get(37);
    }

    private static IsoMessage answer(IsoMessage request, String type, String code) {
        return new IsoMessage(type).copy(request, 2, 3, 4, 7, 11, 32, 37, 42, 49, 70, 90).set(39, code);
    }

    /** Returns once the port is really closed. Until the listener stops, the system can still accept a connection. */
    @Override
    public void close() throws IOException {
        server.close();
        try {
            if (!stopped.await(5, TimeUnit.SECONDS)) {
                throw new IOException("The card host did not stop");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        threads.shutdownNow();
    }
}
