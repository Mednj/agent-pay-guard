package dev.agentpay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import dev.agentpay.core.Keys;
import dev.agentpay.web.AgentAuth;
import dev.agentpay.web.Http.Request;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;

public class AgentAuthTest {
    private static final String BODY = "{\"max_amount_cents\":3000}";

    private final TestClock clock = new TestClock();
    private final KeyPair key = Keys.generate("Ed25519");
    private final AgentAuth auth = new AgentAuth(Map.of("shopper", key.getPublic()), clock);

    private KeyPair signer = key;
    private String agent = "shopper";
    private String nonce = "0123456789abcdef";
    private long life = 60;
    private String tag = "agent-payer-auth";

    private Request signed(String method, String path, String body) throws Exception {
        long now = clock.instant().getEpochSecond();
        boolean hasBody = !body.isEmpty();
        String digest = "sha-256=:" + Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8))) + ":";
        String params = "(\"@method\" \"@authority\" \"@path\"" + (hasBody ? " \"content-digest\"" : "") + ");created=" + now
                + ";expires=" + (now + life) + ";keyid=\"" + agent + "\";alg=\"ed25519\";nonce=\"" + nonce + "\";tag=\"" + tag + "\"";
        String base = "\"@method\": " + method + "\n\"@authority\": 127.0.0.1:8080\n\"@path\": " + path + "\n"
                + (hasBody ? "\"content-digest\": " + digest + "\n" : "") + "\"@signature-params\": " + params;
        Signature signature = Signature.getInstance("Ed25519");
        signature.initSign(signer.getPrivate());
        signature.update(base.getBytes(StandardCharsets.UTF_8));
        Map<String, String> headers = new HashMap<>(Map.of("host", "127.0.0.1:8080", "signature-input", "sig1=" + params,
                "signature", "sig1=:" + Base64.getEncoder().encodeToString(signature.sign()) + ":"));
        if (hasBody) {
            headers.put("content-digest", digest);
        }
        return new Request(method, path, Map.of(), headers, body);
    }

    private void assertRefused(String reason, Request request) {
        assertEquals(reason, assertThrows(AgentAuth.RefusedException.class, () -> auth.verify(request)).getMessage());
    }

    private static Request with(Request r, String method, String path, String body, Map<String, String> changes) {
        Map<String, String> headers = new HashMap<>(r.headers());
        headers.putAll(changes);
        return new Request(method, path, r.query(), headers, body);
    }

    @Test
    public void acceptsAProperRequestOnce() throws Exception {
        Request request = signed("POST", "/agent/proposals", BODY);
        assertEquals("shopper", auth.verify(request));
        assertRefused("This request was already used", request);
    }

    @Test
    public void refusesChangedRequests() throws Exception {
        Request r = signed("POST", "/agent/proposals", BODY);
        assertRefused("The body does not match its digest",
                with(r, "POST", r.path(), BODY.replace("3000", "9000"), Map.of()));
        assertRefused("Bad signature", with(r, "POST", "/agent/other", BODY, Map.of()));
        assertRefused("Bad signature", with(r, "PUT", r.path(), BODY, Map.of()));
        assertRefused("Bad signature", with(r, "POST", r.path(), BODY, Map.of("host", "localhost:8080")));
        assertRefused("The signature does not cover this kind of request", with(r, "POST", r.path(), "", Map.of()));
        assertEquals("a forgery cannot burn the nonce", "shopper", auth.verify(r));
    }

    @Test
    public void refusesOtherKeysAndUnknownAgents() throws Exception {
        signer = Keys.generate("Ed25519");
        assertRefused("Bad signature", signed("POST", "/agent/proposals", BODY));
        agent = "stranger";
        assertRefused("Unknown agent", signed("POST", "/agent/proposals", BODY));
        assertRefused("Missing or unsupported signature", new Request("GET", "/", Map.of(), Map.of(), ""));
    }

    @Test
    public void refusesOldAndLongLivedSignatures() throws Exception {
        life = 481;
        assertRefused("The signature has expired or lives too long", signed("POST", "/agent/proposals", BODY));
        life = 60;
        Request request = signed("POST", "/agent/proposals", BODY);
        clock.advance(Duration.ofSeconds(60));
        assertRefused("The signature has expired or lives too long", request);
    }

    @Test
    public void aBrowsingSignatureCannotPropose() throws Exception {
        tag = "agent-browser-auth";
        assertRefused("The signature does not cover this kind of request", signed("POST", "/agent/proposals", BODY));
        assertEquals("shopper", auth.verify(signed("GET", "/agent/limits", "")));
    }
}
