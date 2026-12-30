package dev.agentpay.gateway;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Chooses the provider for each payment, in order of preference. Every provider has its own limits, separate from
 * the user's. A provider that keeps failing is skipped for a while (circuit breaker).
 */
public final class PaymentSwitch {
    private static final int FAILURES_TO_OPEN = 3;
    private static final Duration OPEN_TIME = Duration.ofMinutes(1);

    public record Route(PaymentGateway gateway, long maxAmount, long maxPerDay, Set<String> currencies) {
        public String name() {
            return gateway.name();
        }
    }

    /** Why a route was taken or skipped. Down means that the same request may work later. */
    public record Option(Route route, boolean usable, boolean down, String detail) {}

    private static final class Health {
        private int failures;
        private Instant openUntil = Instant.MIN;
    }

    private final List<Route> routes;
    private final Clock clock;
    private final Map<String, Health> health = new HashMap<>();

    public PaymentSwitch(List<Route> routes, Clock clock) {
        this.routes = List.copyOf(routes);
        this.clock = clock;
        routes.forEach(r -> health.put(r.name(), new Health()));
    }

    public List<Route> routes() {
        return routes;
    }

    public Optional<Route> find(String name) {
        return routes.stream().filter(r -> r.name().equals(name)).findFirst();
    }

    /** Looks at the routes in order and stops at the first usable one. */
    public synchronized List<Option> evaluate(long amount, String currency, Map<String, Long> usedToday, Set<String> tried) {
        List<Option> options = new ArrayList<>();
        for (Route r : routes) {
            Option option = evaluate(r, amount, currency, usedToday.getOrDefault(r.name(), 0L), tried);
            options.add(option);
            if (option.usable()) {
                break;
            }
        }
        return options;
    }

    private Option evaluate(Route r, long amount, String currency, long used, Set<String> tried) {
        if (tried.contains(r.name())) {
            return new Option(r, false, false, "Already tried for this payment");
        }
        if (!r.currencies().contains(currency)) {
            return new Option(r, false, false, "Does not accept " + currency);
        }
        if (amount > r.maxAmount()) {
            return new Option(r, false, false, "Above this provider's limit per payment");
        }
        if (amount > r.maxPerDay() - used) {
            return new Option(r, false, true, "Above this provider's daily volume");
        }
        if (isDown(r.name())) {
            return new Option(r, false, true, "Skipped for a minute after repeated failures");
        }
        return new Option(r, true, false, "Available");
    }

    public synchronized boolean isDown(String name) {
        return clock.instant().isBefore(health.get(name).openUntil);
    }

    /** A bank decline is a healthy answer. Only technical failures count against a provider. */
    public synchronized void report(String name, PaymentGateway.Result result) {
        Health h = health.get(name);
        boolean failed = result instanceof PaymentGateway.Unknown
                || result instanceof PaymentGateway.Refused refused && refused.technical();
        h.failures = failed ? h.failures + 1 : 0;
        if (h.failures >= FAILURES_TO_OPEN) {
            h.failures = 0;
            h.openUntil = clock.instant().plus(OPEN_TIME);
        }
    }
}
