package dev.agentpay.iso;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * An ISO 8583:1987 message in ASCII: message type, bitmap in hexadecimal, then the data elements in order. Only the
 * elements this project uses are defined.
 */
public final class IsoMessage {
    private enum Kind { NUMERIC, TEXT, LLVAR, LLLVAR }

    private record Spec(Kind kind, int length) {}

    private static final Map<Integer, Spec> SPECS = Map.ofEntries(
            Map.entry(2, new Spec(Kind.LLVAR, 19)),     // Primary account number
            Map.entry(3, new Spec(Kind.NUMERIC, 6)),    // Processing code
            Map.entry(4, new Spec(Kind.NUMERIC, 12)),   // Amount, transaction
            Map.entry(7, new Spec(Kind.NUMERIC, 10)),   // Transmission date and time, MMDDhhmmss
            Map.entry(11, new Spec(Kind.NUMERIC, 6)),   // System trace audit number (STAN)
            Map.entry(14, new Spec(Kind.NUMERIC, 4)),   // Expiration date, YYMM
            Map.entry(18, new Spec(Kind.NUMERIC, 4)),   // Merchant category code
            Map.entry(22, new Spec(Kind.NUMERIC, 3)),   // Point of service entry mode
            Map.entry(32, new Spec(Kind.LLVAR, 11)),    // Acquiring institution
            Map.entry(37, new Spec(Kind.TEXT, 12)),     // Retrieval reference number
            Map.entry(38, new Spec(Kind.TEXT, 6)),      // Authorization code
            Map.entry(39, new Spec(Kind.TEXT, 2)),      // Response code
            Map.entry(42, new Spec(Kind.TEXT, 15)),     // Card acceptor identification
            Map.entry(48, new Spec(Kind.LLLVAR, 999)),  // Additional data, private use
            Map.entry(49, new Spec(Kind.NUMERIC, 3)),   // Currency code (ISO 4217)
            Map.entry(70, new Spec(Kind.NUMERIC, 3)),   // Network management code
            Map.entry(90, new Spec(Kind.NUMERIC, 42))); // Original data elements

    private final String type;
    private final SortedMap<Integer, String> fields = new TreeMap<>();

    public IsoMessage(String type) {
        if (!type.matches("\\d{4}")) {
            throw new IllegalArgumentException("Bad message type");
        }
        this.type = type;
    }

    public String type() {
        return type;
    }

    public SortedMap<Integer, String> fields() {
        return Collections.unmodifiableSortedMap(fields);
    }

    /** Null when the element is absent. */
    public String get(int number) {
        return fields.get(number);
    }

    /** Pads numbers with zeros on the left and text with spaces on the right. */
    public IsoMessage set(int number, String value) {
        Spec spec = SPECS.get(number);
        if (spec == null) {
            throw new IllegalArgumentException("Data element " + number + " is not supported");
        }
        boolean numeric = spec.kind == Kind.NUMERIC || spec.kind == Kind.LLVAR;
        if (value.length() > spec.length || !value.matches(numeric ? "\\d+" : "[ -~]*")) {
            throw new IllegalArgumentException("Bad value for data element " + number);
        }
        fields.put(number, switch (spec.kind) {
            case NUMERIC -> "0".repeat(spec.length - value.length()) + value;
            case TEXT -> value + " ".repeat(spec.length - value.length());
            default -> value;
        });
        return this;
    }

    public IsoMessage copy(IsoMessage source, int... numbers) {
        for (int number : numbers) {
            if (source.get(number) != null) {
                fields.put(number, source.get(number));
            }
        }
        return this;
    }

    public byte[] encode() {
        boolean secondary = fields.lastKey() > 64;
        int bits = secondary ? 128 : 64;
        BigInteger bitmap = secondary ? BigInteger.ZERO.setBit(127) : BigInteger.ZERO;
        StringBuilder body = new StringBuilder();
        for (Map.Entry<Integer, String> field : fields.entrySet()) {
            bitmap = bitmap.setBit(bits - field.getKey());
            Kind kind = SPECS.get(field.getKey()).kind;
            int length = field.getValue().length();
            body.append(kind == Kind.LLVAR ? pad(length, 2) : kind == Kind.LLLVAR ? pad(length, 3) : "")
                    .append(field.getValue());
        }
        String hex = bitmap.toString(16).toUpperCase(java.util.Locale.ROOT);
        String text = type + "0".repeat(bits / 4 - hex.length()) + hex + body;
        return text.getBytes(StandardCharsets.US_ASCII);
    }

    /** Refuses anything malformed: unknown elements, wrong lengths, wrong characters or leftover bytes. */
    public static IsoMessage decode(byte[] bytes) {
        String text = new String(bytes, StandardCharsets.US_ASCII);
        try {
            IsoMessage message = new IsoMessage(text.substring(0, 4));
            boolean secondary = Character.digit(text.charAt(4), 16) >= 8;
            int bits = secondary ? 128 : 64;
            int position = 4 + bits / 4;
            BigInteger bitmap = new BigInteger(text.substring(4, position), 16);
            for (int number = 2; number <= bits; number++) {
                if (!bitmap.testBit(bits - number)) {
                    continue;
                }
                Spec spec = SPECS.get(number);
                if (spec == null) {
                    throw new IllegalArgumentException("Data element " + number + " is not supported");
                }
                int length = spec.length;
                int prefix = spec.kind == Kind.LLVAR ? 2 : spec.kind == Kind.LLLVAR ? 3 : 0;
                if (prefix > 0) {
                    length = Integer.parseInt(text.substring(position, position + prefix));
                    position += prefix;
                }
                message.set(number, text.substring(position, position + length));
                position += length;
            }
            if (position != text.length()) {
                throw new IllegalArgumentException("Leftover data");
            }
            return message;
        } catch (IndexOutOfBoundsException | NumberFormatException e) {
            throw new IllegalArgumentException("Malformed ISO 8583 message");
        }
    }

    private static String pad(int number, int width) {
        String text = Integer.toString(number);
        return "0".repeat(width - text.length()) + text;
    }

    /** For logs and screens: only the first six and last four digits of the card number are kept. */
    @Override
    public String toString() {
        StringBuilder text = new StringBuilder(type);
        fields.forEach((number, value) -> {
            String shown = number == 2 && value.length() > 10
                    ? value.substring(0, 6) + "*".repeat(value.length() - 10) + value.substring(value.length() - 4)
                    : value.strip();
            text.append(" | ").append(number).append('=').append(shown);
        });
        return text.toString();
    }
}
