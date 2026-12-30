package dev.agentpay.core;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;

/** The merchant's signed offer. The amount paid always comes from here, never from the agent. */
public record Quote(
        String id, String merchantId, String sku, String title, long amount, String currency, Instant expiresAt) {
    private static final String TYPE = "merchant-quote+jwt";

    public String sign(PrivateKey merchantKey) {
        ObjectNode claims = Json.object()
                .put("jti", id)
                .put("iss", merchantId)
                .put("sku", sku)
                .put("title", title)
                .put("amount", amount)
                .put("currency", currency)
                .put("exp", expiresAt.getEpochSecond());
        return Jws.sign(TYPE, claims, merchantKey);
    }

    public static Quote verify(String token, PublicKey merchantKey) throws Jws.InvalidJwsException {
        ObjectNode c = Jws.verify(token, TYPE, merchantKey);
        return new Quote(Json.text(c, "jti"), Json.text(c, "iss"), Json.text(c, "sku"), Json.text(c, "title"),
                Json.wholeNumber(c, "amount"), Json.text(c, "currency"),
                Instant.ofEpochSecond(Json.wholeNumber(c, "exp")));
    }
}
