package dev.agentpay.core;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;

/** What the human approved: one product, one merchant, a maximum price, an expiry. Good for one purchase. */
public record Mandate(
        String id, String purchaseId, String merchantId, String sku, String title,
        long maxAmount, String currency, Instant expiresAt) {
    private static final String TYPE = "payment-mandate+jwt";

    public String sign(PrivateKey userKey) {
        return Jws.sign(TYPE, claims(), userKey);
    }

    /** What the human's passkey signs. Rebuilt from the mandate at payment time, so neither can change alone. */
    public String statement() {
        return Json.write(Json.object().put("action", "approve").setAll(claims()));
    }

    private ObjectNode claims() {
        return Json.object()
                .put("jti", id)
                .put("sub", purchaseId)
                .put("aud", merchantId)
                .put("sku", sku)
                .put("title", title)
                .put("max_amount", maxAmount)
                .put("currency", currency)
                .put("exp", expiresAt.getEpochSecond());
    }

    public static Mandate verify(String token, PublicKey userKey) throws Jws.InvalidJwsException {
        ObjectNode c = Jws.verify(token, TYPE, userKey);
        return new Mandate(Json.text(c, "jti"), Json.text(c, "sub"), Json.text(c, "aud"), Json.text(c, "sku"),
                Json.text(c, "title"), Json.wholeNumber(c, "max_amount"), Json.text(c, "currency"),
                Instant.ofEpochSecond(Json.wholeNumber(c, "exp")));
    }
}
