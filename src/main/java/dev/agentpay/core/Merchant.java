package dev.agentpay.core;

import java.security.PublicKey;

/** A shop the Guard may pay. Anything not registered is refused. */
public interface Merchant {
    record Listing(String sku, String title, long amount, String currency) {}

    /** The shop could not be reached or gave an unusable answer. Nothing was paid. */
    final class UnavailableException extends Exception {
        private static final long serialVersionUID = 1L;

        public UnavailableException(String message) {
            super(message);
        }
    }

    String id();

    String name();

    /** Merchant category code (ISO 18245), as registered with the Guard. The shop cannot change it. */
    String mcc();

    PublicKey publicKey();

    Listing listing(String sku) throws UnavailableException;

    /** Returns the signed quote as a token. The caller must verify it. */
    String requestQuote(String sku) throws UnavailableException;

    /** Tells the shop that a quote is paid. Must be safe to repeat. Returns the order number. */
    String confirmOrder(String quoteId, String paymentReference) throws UnavailableException;
}
