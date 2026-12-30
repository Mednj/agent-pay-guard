package dev.agentpay.gateway;

import java.time.Instant;

/** The only door to money. Only PurchaseService calls it, and only after the policy said yes. */
public interface PaymentGateway {
    /** Identical on every retry, startedAt included: a provider only recognises an exact repeat. */
    record Charge(String idempotencyKey, long amount, String currency, String description, String purchaseId,
            Instant startedAt) {}

    sealed interface Result permits Paid, Refused, Unknown {}

    record Paid(String reference) implements Result {}

    /** A definite no: nothing was charged. */
    record Refused(String code, String message) implements Result {}

    /** Timeout or server error: the charge may or may not exist. Retry with the same idempotency key. */
    record Unknown(String message) implements Result {}

    String name();

    Result charge(Charge charge);
}
