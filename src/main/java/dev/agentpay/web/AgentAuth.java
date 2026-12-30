package dev.agentpay.web;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Verifies that a request comes from a known agent, with HTTP Message Signatures (RFC 9421) and Ed25519. The profile
 * follows Visa's Trusted Agent Protocol: a tag that says browse or pay, a nonce, and at most eight minutes of life.
 * It also covers the method and the body, which a payment proposal needs.
 */
public final class AgentAuth {
    private static final Duration MAX_LIFE = Duration.ofMinutes(8);
    private static final Duration CLOCK_SKEW = Duration.ofSeconds(30);
    /** The parameters are matched exactly, in this order. A stricter parser leaves less to get wrong. */
    private static final Pattern INPUT = Pattern.compile("sig1=(\\(\"@method\" \"@authority\" \"@path\"( \"content-digest\")?\\)"
            + ";created=(\\d{1,12});expires=(\\d{1,12});keyid=\"([\\w.-]{1,64})\";alg=\"ed25519\""
            + ";nonce=\"([\\w-]{16,64})\";tag=\"(agent-browser-auth|agent-payer-auth)\")");
    private static final Pattern SIGNATURE = Pattern.compile("sig1=:([A-Za-z0-9+/=]{88}):");

    private final Map<String, PublicKey> agents;
    private final Clock clock;
    private final Map<String, Instant> seenNonces = new LinkedHashMap<>();

    /** Why a request was refused. The text is safe to send back. */
    public static final class RefusedException extends Exception {
        private static final long serialVersionUID = 1L;

        RefusedException(String message) {
            super(message);
        }
    }

    public AgentAuth(Map<String, PublicKey> agents, Clock clock) {
        this.agents = Map.copyOf(agents);
        this.clock = clock;
    }

    /** Returns the agent's id. Every signature works once. */
    public String verify(Http.Request request) throws RefusedException {
        Matcher input = INPUT.matcher(header(request, "Signature-Input"));
        Matcher signature = SIGNATURE.matcher(header(request, "Signature"));
        if (!input.matches() || !signature.matches()) {
            throw new RefusedException("Missing or unsupported signature");
        }
        boolean hasBody = !request.body().isEmpty();
        boolean digestSigned = input.group(2) != null;
        String tag = input.group(7);
        if (hasBody != digestSigned || !tag.equals(request.method().equals("GET") ? "agent-browser-auth" : "agent-payer-auth")) {
            throw new RefusedException("The signature does not cover this kind of request");
        }
        Instant now = clock.instant();
        Instant created = Instant.ofEpochSecond(Long.parseLong(input.group(3)));
        Instant expires = Instant.ofEpochSecond(Long.parseLong(input.group(4)));
        if (created.isAfter(now.plus(CLOCK_SKEW)) || !now.isBefore(expires)
                || Duration.between(created, expires).compareTo(MAX_LIFE) > 0) {
            throw new RefusedException("The signature has expired or lives too long");
        }
        String agent = input.group(5);
        PublicKey key = agents.get(agent);
        if (key == null) {
            throw new RefusedException("Unknown agent");
        }
        StringBuilder base = new StringBuilder()
                .append("\"@method\": ").append(request.method()).append('\n')
                .append("\"@authority\": ").append(header(request, "Host").toLowerCase(java.util.Locale.ROOT)).append('\n')
                .append("\"@path\": ").append(request.path()).append('\n');
        if (hasBody) {
            String digest = header(request, "Content-Digest");
            if (!digest.equals(digest(request.body()))) {
                throw new RefusedException("The body does not match its digest");
            }
            base.append("\"content-digest\": ").append(digest).append('\n');
        }
        base.append("\"@signature-params\": ").append(input.group(1));
        try {
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key);
            verifier.update(base.toString().getBytes(StandardCharsets.UTF_8));
            if (!verifier.verify(Base64.getDecoder().decode(signature.group(1)))) {
                throw new RefusedException("Bad signature");
            }
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new RefusedException("Bad signature");
        }
        // Checked last, so that a forged request cannot burn the nonce of a real one.
        if (!remember(agent + "/" + input.group(6), expires, now)) {
            throw new RefusedException("This request was already used");
        }
        return agent;
    }

    static String digest(String body) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8));
            return "sha-256=:" + Base64.getEncoder().encodeToString(hash) + ":";
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private synchronized boolean remember(String nonce, Instant expires, Instant now) {
        for (Iterator<Instant> i = seenNonces.values().iterator(); i.hasNext();) {
            if (!now.isBefore(i.next())) {
                i.remove();
            }
        }
        return seenNonces.putIfAbsent(nonce, expires) == null;
    }

    private static String header(Http.Request request, String name) {
        String value = request.header(name);
        return value == null ? "" : value;
    }
}
