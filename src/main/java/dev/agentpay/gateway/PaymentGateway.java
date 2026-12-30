package dev.agentpay.gateway;

import java.time.Instant;

/** One payment provider. Only PurchaseService calls it, and only after every check said yes. */
public interface PaymentGateway {
    /** Identical on every retry, startedAt included: a provider only recognises an exact repeat. */
    record Charge(String idempotencyKey, long amount, String currency, String description, String purchaseId,
            String mcc, Instant startedAt) {}

    sealed interface Result permits Paid, Refused, Unknown {}

    record Paid(String reference) implements Result {}

    /**
     * A definite no: nothing was charged. Technical means that the provider failed rather than the bank declined,
     * so another provider may be tried.
     */
    record Refused(String code, String message, boolean technical) implements Result {}

    /** Timeout or server error: the charge may or may not exist. Retry with the same idempotency key. */
    record Unknown(String message) implements Result {}

    String name();

    Result charge(Charge charge);
}
