package dev.agentpay.core;

import java.time.Instant;
import java.util.List;

/** State of one purchase after its latest event. Amounts are in cents. The proof is null without a passkey. */
public record Purchase(
        Request request, Status status, String note, String code, String mandate, Passkey.Proof proof,
        Instant expiresAt, Payment payment, List<Check> checks) {

    /** What the agent asked for, completed with the shop's own title and price. */
    public record Request(
            String id, String agentId, String merchantId, String sku, String title, long priceSeen, long maxAmount,
            String currency, String agentReason, Instant proposedAt, long validHours) {}

    /** The latest payment attempt. Attended means that the human had just approved it. */
    public record Payment(
            String quoteId, long amount, Instant startedAt, String route, boolean attended, String reference,
            String orderId) {}

    public enum Status {
        /** Waits for the human. */
        PENDING_APPROVAL,
        /** Approved, no payment attempted yet. */
        APPROVED,
        /** Approved, but the price is too high, or the shop or every provider is down. Checked again regularly. */
        WAITING,
        /** The price is right, but this payment needs the human again. */
        CONFIRMATION_REQUIRED,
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
        /** The agent took its proposal back. */
        WITHDRAWN,
        EXPIRED;

        public boolean isOpen() {
            return this == PENDING_APPROVAL || canStillPay() || this == PAYING || this == PAYMENT_UNKNOWN;
        }

        /** Approved, with no payment in progress. */
        public boolean canStillPay() {
            return this == APPROVED || this == WAITING || this == CONFIRMATION_REQUIRED;
        }

        public boolean countsAsSpent() {
            return this == PAYING || this == PAYMENT_UNKNOWN || this == PAID;
        }
    }

    public String id() {
        return request.id();
    }

    public String merchantId() {
        return request.merchantId();
    }

    public String title() {
        return request.title();
    }

    public long maxAmount() {
        return request.maxAmount();
    }

    public String currency() {
        return request.currency();
    }

    Purchase with(Status newStatus, String newNote, String newCode) {
        return new Purchase(request, newStatus, newNote, newCode, mandate, proof, expiresAt, payment, checks);
    }

    Purchase withMandate(String token, Passkey.Proof newProof, Instant expiry) {
        return new Purchase(request, Status.APPROVED, "", "", token, newProof, expiry, payment, checks);
    }

    Purchase withPayment(Status newStatus, Payment newPayment) {
        return new Purchase(request, newStatus, "", "", mandate, proof, expiresAt, newPayment, checks);
    }

    Purchase withChecks(List<Check> newChecks) {
        return new Purchase(request, status, note, code, mandate, proof, expiresAt, payment, newChecks);
    }

    /** Approvals run out with time, without needing an event. */
    Purchase asOf(Instant now) {
        boolean canExpire = status == Status.PENDING_APPROVAL || status.canStillPay();
        return canExpire && !now.isBefore(expiresAt)
                ? with(Status.EXPIRED, "Not completed in time", Decline.Code.MANDATE_EXPIRED.iso) : this;
    }
}
