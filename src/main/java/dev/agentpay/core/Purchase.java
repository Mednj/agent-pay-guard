package dev.agentpay.core;

import java.time.Instant;

/** State of one purchase after its latest event. Amounts are in cents. */
public record Purchase(
        String id, String merchantId, String sku, String title, long priceSeen, long maxAmount, String currency,
        String agentReason, Instant proposedAt, Instant expiresAt, long validHours,
        Status status, String note, String mandate, String quoteId, long amount, Instant paymentStartedAt,
        String gateway, String paymentReference, String orderId) {

    public enum Status {
        /** Waits for the human. */
        PENDING_APPROVAL,
        /** Approved, no payment attempted yet. */
        APPROVED,
        /** Approved, but the price is too high or the shop did not answer. */
        WAITING,
        PAYING,
        /** No clear answer from the payment provider. Counts as spent until it is resolved. */
        PAYMENT_UNKNOWN,
        PAID,
        /** The bank or the payment provider said no. */
        PAYMENT_FAILED,
        /** The Guard's rules said no. */
        DECLINED,
        /** The human said no. */
        REJECTED,
        EXPIRED;

        public boolean isOpen() {
            return this == PENDING_APPROVAL || this == APPROVED || this == WAITING
                    || this == PAYING || this == PAYMENT_UNKNOWN;
        }

        public boolean countsAsSpent() {
            return this == PAYING || this == PAYMENT_UNKNOWN || this == PAID;
        }
    }

    Purchase with(Status newStatus, String newNote) {
        return new Purchase(id, merchantId, sku, title, priceSeen, maxAmount, currency, agentReason, proposedAt,
                expiresAt, validHours, newStatus, newNote, mandate, quoteId, amount, paymentStartedAt,
                gateway, paymentReference, orderId);
    }

    Purchase withMandate(String token, Instant expiry) {
        return new Purchase(id, merchantId, sku, title, priceSeen, maxAmount, currency, agentReason, proposedAt,
                expiry, validHours, Status.APPROVED, "", token, quoteId, amount, paymentStartedAt,
                gateway, paymentReference, orderId);
    }

    Purchase withPayment(String quote, long quotedAmount, Instant startedAt, String via) {
        return new Purchase(id, merchantId, sku, title, priceSeen, maxAmount, currency, agentReason, proposedAt,
                expiresAt, validHours, Status.PAYING, "", mandate, quote, quotedAmount, startedAt,
                via, paymentReference, orderId);
    }

    Purchase withResult(String reference, String order) {
        return new Purchase(id, merchantId, sku, title, priceSeen, maxAmount, currency, agentReason, proposedAt,
                expiresAt, validHours, Status.PAID, "", mandate, quoteId, amount, paymentStartedAt,
                gateway, reference, order);
    }

    /** Approvals run out with time, without needing an event. */
    Purchase asOf(Instant now) {
        boolean canExpire = status == Status.PENDING_APPROVAL || status == Status.APPROVED || status == Status.WAITING;
        return canExpire && !now.isBefore(expiresAt) ? with(Status.EXPIRED, "Not completed in time") : this;
    }
}
