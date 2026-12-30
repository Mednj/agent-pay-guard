package dev.agentpay.iso;

import dev.agentpay.gateway.PaymentGateway;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Pays through a card host that speaks ISO 8583. Sends a 0200 financial request, which authorizes and captures in
 * one message. When no answer comes, it sends a 0400 reversal, as a card switch would.
 */
public final class IsoGateway implements PaymentGateway {
    private static final DateTimeFormatter TRANSMISSION =
            DateTimeFormatter.ofPattern("MMddHHmmss").withZone(ZoneOffset.UTC);
    private static final String ACQUIRER = "00000000001";
    private static final String EUR = "978";
    private static final int REVERSAL_ATTEMPTS = 3;

    private final InetSocketAddress host;
    private final TestCard card;
    private final Duration timeout;
    private final IsoTrace trace;

    public IsoGateway(InetSocketAddress host, TestCard card, Duration timeout, IsoTrace trace) {
        this.host = host;
        this.card = card;
        this.timeout = timeout;
        this.trace = trace;
    }

    @Override
    public String name() {
        return "ISO 8583 card host";
    }

    @Override
    public Result charge(Charge charge) {
        if (!charge.currency().equals("eur")) {
            return new Refused("12", "Only euros are supported", true);
        }
        IsoMessage request = request(charge);
        IsoMessage response;
        try {
            response = exchange(request);
        } catch (java.net.ConnectException e) {
            // Nothing was sent, so there is nothing to reverse.
            return new Refused("91", "The card host is unreachable", true);
        } catch (IOException e) {
            return reverse(request);
        }
        String code = response.get(39);
        return "00".equals(code)
                ? new Paid("RRN " + request.get(37) + " AUTH " + response.get(38))
                : new Refused(code, IssuerHost.meaning(code), code.equals("91") || code.equals("96"));
    }

    /** Asks the host to undo a payment that got no answer, whether or not the host ever saw it. */
    private Result reverse(IsoMessage original) {
        for (int attempt = 0; attempt < REVERSAL_ATTEMPTS; attempt++) {
            // 0401 marks a repeat, so that the host knows it may already have done it.
            IsoMessage reversal = new IsoMessage(attempt == 0 ? "0400" : "0401")
                    .copy(original, 2, 3, 4, 7, 11, 18, 32, 37, 42, 49)
                    .set(90, original.type() + original.get(11) + original.get(7)
                            + "0".repeat(11 - ACQUIRER.length()) + ACQUIRER + "0".repeat(11));
            try {
                if ("00".equals(exchange(reversal).get(39))) {
                    return new Refused("91", "No answer from the card host. The payment was reversed", true);
                }
            } catch (IOException e) {
                // Try again: only a confirmed reversal proves that nothing was charged.
            }
        }
        return new Unknown("No answer from the card host, and the reversal is not confirmed");
    }

    private IsoMessage request(Charge charge) {
        // Derived from the idempotency key, so a retry carries the same references and the host recognises it.
        long number = fingerprint(charge.idempotencyKey());
        return new IsoMessage("0200")
                .set(2, card.pan)
                .set(3, "000000")
                .set(4, Long.toString(charge.amount()))
                .set(7, TRANSMISSION.format(charge.startedAt()))
                .set(11, Long.toString(number % 1_000_000))
                .set(14, card.expiry)
                .set(18, charge.mcc())
                .set(22, "812")
                .set(32, ACQUIRER)
                .set(37, String.format("%012d", number % 1_000_000_000_000L))
                .set(42, "AGENTPAYGUARD")
                .set(48, "AGENT=1;MANDATE=" + charge.idempotencyKey())
                .set(49, EUR);
    }

    private IsoMessage exchange(IsoMessage message) throws IOException {
        trace.add(true, message.toString());
        try {
            IsoMessage answer = send(message);
            trace.add(false, answer.toString());
            return answer;
        } catch (IOException e) {
            trace.add(false, "No answer (" + message.type() + ")");
            throw e;
        }
    }

    private IsoMessage send(IsoMessage message) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(host, (int) timeout.toMillis());
            socket.setSoTimeout((int) timeout.toMillis());
            try (IsoChannel channel = new IsoChannel(socket)) {
                channel.send(message);
                IsoMessage answer = channel.receive();
                // The answer must be for this request: same trace number, and the matching response type.
                String expected = message.type().substring(0, 2) + "10";
                if (!expected.equals(answer.type()) || !message.get(11).equals(answer.get(11)) || answer.get(39) == null) {
                    throw new IOException("Answer to another request");
                }
                return answer;
            }
        }
    }

    private static long fingerprint(String key) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            return new java.math.BigInteger(1, hash).mod(java.math.BigInteger.valueOf(1_000_000_000_000L)).longValue();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
