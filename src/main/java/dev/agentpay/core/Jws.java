package dev.agentpay.core;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Base64;

/** Compact JWS signed with ES256 (ECDSA P-256), the signature family AP2 mandates also use. */
public final class Jws {
    private static final String ALGORITHM = "SHA256withECDSAinP1363Format";
    private static final int SIGNATURE_BYTES = 64;

    private Jws() {}

    public static final class InvalidJwsException extends Exception {
        private static final long serialVersionUID = 1L;

        InvalidJwsException(String message) {
            super(message);
        }
    }

    public static String sign(String type, ObjectNode claims, PrivateKey key) {
        ObjectNode header = Json.object().put("alg", "ES256").put("typ", type);
        String input = encode(utf8(Json.write(header))) + "." + encode(utf8(Json.write(claims)));
        try {
            Signature signer = Signature.getInstance(ALGORITHM);
            signer.initSign(key);
            signer.update(utf8(input));
            return input + "." + encode(signer.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot sign", e);
        }
    }

    /**
     * Verifies the signature and returns the claims. The algorithm is fixed, and the type must match, so
     * that a quote can never be presented as a mandate or the reverse.
     */
    public static ObjectNode verify(String token, String expectedType, PublicKey key) throws InvalidJwsException {
        String[] parts = token == null ? new String[0] : token.split("\\.", -1);
        if (parts.length != 3) {
            throw new InvalidJwsException("Not a signed token");
        }
        try {
            ObjectNode header = Json.readObject(decode(parts[0]));
            if (!"ES256".equals(header.path("alg").asText()) || !expectedType.equals(header.path("typ").asText())) {
                throw new InvalidJwsException("Unexpected token type or algorithm");
            }
            byte[] signature = Base64.getUrlDecoder().decode(parts[2]);
            Signature verifier = Signature.getInstance(ALGORITHM);
            verifier.initVerify(key);
            verifier.update(utf8(parts[0] + "." + parts[1]));
            if (!wellFormed(signature) || !verifier.verify(signature)) {
                throw new InvalidJwsException("Bad signature");
            }
            return Json.readObject(decode(parts[1]));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new InvalidJwsException("Malformed token");
        }
    }

    /** Rejects r=0 or s=0, which Java 15 to 18 accepted as valid before CVE-2022-21449 was fixed. */
    private static boolean wellFormed(byte[] signature) {
        if (signature.length != SIGNATURE_BYTES) {
            return false;
        }
        int r = 0;
        int s = 0;
        for (int i = 0; i < SIGNATURE_BYTES / 2; i++) {
            r |= signature[i];
            s |= signature[i + SIGNATURE_BYTES / 2];
        }
        return r != 0 && s != 0;
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String decode(String part) {
        return new String(Base64.getUrlDecoder().decode(part), StandardCharsets.UTF_8);
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
