package dev.agentpay.core;

import java.util.Locale;

public final class Money {
    private Money() {}

    /** 2999, "eur" gives "29.99 EUR". Only for currencies with cents. */
    public static String format(long cents, String currency) {
        return String.format(Locale.ROOT, "%d.%02d %s", cents / 100, cents % 100, currency.toUpperCase(Locale.ROOT));
    }
}
