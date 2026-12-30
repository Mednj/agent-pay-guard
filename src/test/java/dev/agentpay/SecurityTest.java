package dev.agentpay;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import dev.agentpay.core.EventLog;
import dev.agentpay.core.Json;
import dev.agentpay.core.Jws;
import dev.agentpay.core.Keys;
import dev.agentpay.core.Mandate;
import dev.agentpay.core.Quote;
import dev.agentpay.web.ApprovalCode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SecurityTest {
    @Rule public final TemporaryFolder folder = new TemporaryFolder();

    private final KeyPair key = Keys.generate();
    private final Mandate mandate = new Mandate("m", "p", "shop", "sku", "Title", 100, "eur", Instant.ofEpochSecond(99));

    private static String base64(String text) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private void assertInvalid(String token) {
        assertThrows(Jws.InvalidJwsException.class, () -> Mandate.verify(token, key.getPublic()));
    }

    @Test
    public void mandateRoundTrip() throws Exception {
        assertEquals(mandate, Mandate.verify(mandate.sign(key.getPrivate()), key.getPublic()));
    }

    @Test
    public void rejectsForgedMandates() {
        String token = mandate.sign(key.getPrivate());
        String[] parts = token.split("\\.");
        String claims = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8);
        String richer = base64(claims.replace("\"max_amount\":100", "\"max_amount\":99999"));
        assertInvalid(parts[0] + "." + richer + "." + parts[2]);
        assertInvalid(base64("{\"alg\":\"none\",\"typ\":\"payment-mandate+jwt\"}") + "." + parts[1] + ".");
        assertInvalid(parts[0] + "." + parts[1] + "."
                + Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[64]));
        assertInvalid(mandate.sign(Keys.generate().getPrivate()));
        assertInvalid(null);
        assertInvalid("a.b.c");
    }

    @Test
    public void quoteCannotPassAsMandate() {
        Quote quote = new Quote("q", "shop", "sku", "Title", 100, "eur", Instant.ofEpochSecond(99));
        assertInvalid(quote.sign(key.getPrivate()));
    }

    @Test
    public void auditLogDetectsEditsAndRemovedLines() throws Exception {
        Path file = folder.getRoot().toPath().resolve("log");
        try (EventLog log = new EventLog(file)) {
            for (int i = 0; i < 3; i++) {
                log.append(Json.object().put("n", i));
            }
        }
        String content = Files.readString(file);
        Files.writeString(file, content.replace("\"n\":1", "\"n\":9"));
        assertThrows(IOException.class, () -> new EventLog(file));
        String[] lines = content.split("\n");
        Files.writeString(file, lines[0] + "\n" + lines[2] + "\n");
        assertThrows(IOException.class, () -> new EventLog(file));
    }

    @Test
    public void auditLogSurvivesACutLastLineAndRefusesASecondWriter() throws Exception {
        Path file = folder.getRoot().toPath().resolve("log");
        try (EventLog log = new EventLog(file)) {
            log.append(Json.object().put("title", "Été"));
        }
        Files.writeString(file, Files.readString(file) + "abc\t{\"cut");
        try (EventLog log = new EventLog(file)) {
            assertEquals(1, log.history().size());
            log.append(Json.object().put("n", 2));
            assertThrows(IOException.class, () -> new EventLog(file));
        }
        try (EventLog log = new EventLog(file)) {
            assertEquals(2, log.history().size());
        }
    }

    @Test
    public void approvalCodeLocksAfterFiveFailures() {
        ApprovalCode code = new ApprovalCode("GOODCODE", Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        assertEquals(ApprovalCode.Check.OK, code.check(" GOODCODE "));
        for (int i = 0; i < 5; i++) {
            assertEquals(ApprovalCode.Check.WRONG, code.check(i == 0 ? null : "bad"));
        }
        assertEquals(ApprovalCode.Check.LOCKED, code.check("GOODCODE"));
        assertFalse(ApprovalCode.random().equals(ApprovalCode.random()));
        assertTrue(ApprovalCode.random().length() >= 8);
    }

    @Test
    public void amountsMustBeWholeNumbers() {
        for (String bad : new String[] {"{\"a\":29.99}", "{\"a\":\"2999\"}", "{\"a\":1e400}", "{}"}) {
            assertThrows(IllegalArgumentException.class, () -> Json.wholeNumber(Json.readObject(bad), "a"));
        }
    }
}
