package dev.agentpay.web;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.agentpay.core.Json;
import dev.agentpay.core.Mandate;
import dev.agentpay.core.Passkey;
import dev.agentpay.core.PurchaseService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Hands out challenges and checks the answers. Each challenge works once, for one action, for a few minutes. */
final class PasskeyDesk {
    static final String REGISTER = "register";
    private static final Duration LIFE = Duration.ofMinutes(5);

    private final PurchaseService service;
    private final String origin;
    private final String owner;
    private final Clock clock;
    private final Map<String, Pending> pending = new LinkedHashMap<>() {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Pending> eldest) {
            return size() > 100;
        }
    };

    /** The mandate is present only for an approval. */
    private record Pending(String action, String target, Mandate mandate, byte[] challenge, Instant expires) {}

    PasskeyDesk(PurchaseService service, String origin, String owner, Clock clock) {
        this.service = service;
        this.origin = origin;
        this.owner = owner;
        this.clock = clock;
    }

    /** The caller has checked the approval code. */
    ObjectNode startRegistration() {
        // The same id for the same data folder, so that registering again replaces the old passkey on the device.
        return Json.object().put("challenge", issue(REGISTER, "", null, statement(REGISTER, "")))
                .put("user", Passkey.encode(Passkey.challenge("agent-pay-guard:" + owner))).put("name", owner);
    }

    void finishRegistration(Map<String, String> form) throws Passkey.InvalidPasskeyException {
        Pending p = take(form, REGISTER, "");
        service.addPasskey(Passkey.register(field(form, "credential"), field(form, "public_key"),
                field(form, "authenticator_data"), field(form, "client_data"), p.challenge(), origin));
    }

    ObjectNode start(String action, String target) {
        Passkey passkey = service.passkey().orElseThrow(() -> new IllegalArgumentException("No passkey yet"));
        Mandate mandate = action.equals("approve") ? service.draftMandate(target) : null;
        String statement = mandate == null ? statement(action, target) : mandate.statement();
        return Json.object().put("challenge", issue(action, target, mandate, statement))
                .put("credential", passkey.credentialId());
    }

    /** Null mandate for anything but an approval. */
    record Signed(Mandate mandate, Passkey.Proof proof) {}

    Signed finish(String action, String target, Map<String, String> form) throws Passkey.InvalidPasskeyException {
        Pending p = take(form, action, target);
        var proof = new Passkey.Proof(field(form, "authenticator_data"), field(form, "client_data"),
                field(form, "signature"));
        service.passkey().orElseThrow(() -> new IllegalArgumentException("No passkey yet")).verify(proof, p.challenge());
        return new Signed(p.mandate(), proof);
    }

    private static String statement(String action, String target) {
        return Json.write(Json.object().put("action", action).put("target", target).put("nonce", UUID.randomUUID().toString()));
    }

    private synchronized String issue(String action, String target, Mandate mandate, String statement) {
        byte[] challenge = Passkey.challenge(statement);
        String key = Passkey.encode(challenge);
        pending.put(key, new Pending(action, target, mandate, challenge, clock.instant().plus(LIFE)));
        return key;
    }

    private synchronized Pending take(Map<String, String> form, String action, String target) {
        Pending p = pending.remove(form.getOrDefault("challenge", ""));
        if (p == null || !p.action().equals(action) || !p.target().equals(target) || clock.instant().isAfter(p.expires())) {
            throw new IllegalArgumentException("This request has expired. Try again.");
        }
        return p;
    }

    private static String field(Map<String, String> form, String name) {
        String value = form.get(name);
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("Missing field: " + name);
        }
        return value;
    }
}
