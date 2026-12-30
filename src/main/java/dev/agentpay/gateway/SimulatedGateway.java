package dev.agentpay.gateway;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Offline stand-in used when no Stripe key is set. Same idempotency behaviour, no network, no money. */
public final class SimulatedGateway implements PaymentGateway {
    private final Map<String, Result> results = new ConcurrentHashMap<>();

    @Override
    public String name() {
        return "simulator";
    }

    @Override
    public Result charge(Charge charge) {
        return results.computeIfAbsent(charge.idempotencyKey(), key -> new Paid("sim_" + key));
    }
}
