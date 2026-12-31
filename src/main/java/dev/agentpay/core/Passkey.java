package dev.agentpay.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;

/**
 * The human's passkey (WebAuthn), for example Windows Hello. The private key never leaves the authenticator.
 *
 * <p>It signs a challenge that is the hash of a statement. For an approval, the statement is the mandate itself:
 * change the product, the shop, the maximum or the expiry, and the signature no longer matches.
 */
public record Passkey(String credentialId, PublicKey publicKey, String origin) {
    private static final int USER_PRESENT = 0x01;
    private static final int USER_VERIFIED = 0x04;
    private static final int HAS_CREDENTIAL = 0x40;
    /** Hash of the site (32 bytes), flags (1), counter (4). The counter stays at zero on many authenticators. */
    private static final int HEADER_BYTES = 37;
    private static final int AAGUID_BYTES = 16;

    /** What the browser returns when the human uses the passkey. All in base64url. */
    public record Proof(String authenticatorData, String clientData, String signature) {
        ObjectNode write() {
            return Json.object().put("authenticator_data", authenticatorData).put("client_data", clientData)
                    .put("signature", signature);
        }

        static Proof read(JsonNode node) {
            return node.isObject() ? new Proof(Json.text(node, "authenticator_data"), Json.text(node, "client_data"),
                    Json.text(node, "signature")) : null;
        }
    }

    public static final class InvalidPasskeyException extends Exception {
        private static final long serialVersionUID = 1L;

        InvalidPasskeyException(String message) {
            super(message);
        }
    }

    public static byte[] challenge(String statement) {
        return sha256(statement.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Accepts a new passkey. There is no attestation, so this does not prove which device made it. What protects
     * this step is that only someone with the approval code gets a challenge.
     */
    public static Passkey register(String credentialId, String publicKey, String authenticatorData, String clientData,
            byte[] challenge, String origin) throws InvalidPasskeyException {
        try {
            byte[] data = decode(authenticatorData);
            checkClientData(decode(clientData), "webauthn.create", challenge, origin);
            checkAuthenticatorData(data, origin);
            byte[] id = decode(credentialId);
            int idStart = HEADER_BYTES + AAGUID_BYTES + 2;
            if ((data[32] & HAS_CREDENTIAL) == 0 || data.length < idStart + id.length || id.length == 0
                    || !Arrays.equals(id, Arrays.copyOfRange(data, idStart, idStart + id.length))) {
                throw new InvalidPasskeyException("The passkey does not match its description");
            }
            return new Passkey(credentialId, readKey(decode(publicKey)), origin);
        } catch (IllegalArgumentException e) {
            throw new InvalidPasskeyException("Malformed passkey");
        }
    }

    /** Checks that the human used this passkey, with a PIN or biometrics, for exactly this challenge on this site. */
    public void verify(Proof proof, byte[] challenge) throws InvalidPasskeyException {
        try {
            byte[] data = decode(proof.authenticatorData());
            byte[] client = decode(proof.clientData());
            byte[] signature = decode(proof.signature());
            checkClientData(client, "webauthn.get", challenge, origin);
            checkAuthenticatorData(data, origin);
            boolean elliptic = publicKey instanceof ECPublicKey;
            Signature verifier = Signature.getInstance(elliptic ? "SHA256withECDSA" : "SHA256withRSA");
            verifier.initVerify(publicKey);
            verifier.update(data);
            verifier.update(sha256(client));
            if (elliptic && !positive(signature) || !verifier.verify(signature)) {
                throw new InvalidPasskeyException("Bad passkey signature");
            }
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new InvalidPasskeyException("Malformed passkey signature");
        }
    }

    ObjectNode write(ObjectNode event) {
        return event.put("credential", credentialId).put("origin", origin)
                .put("public_key", encode(publicKey.getEncoded()));
    }

    static Passkey read(JsonNode event) {
        try {
            return new Passkey(Json.text(event, "credential"), readKey(decode(Json.text(event, "public_key"))),
                    Json.text(event, "origin"));
        } catch (InvalidPasskeyException e) {
            throw new IllegalStateException("Unusable passkey in the audit log", e);
        }
    }

    private static void checkClientData(byte[] json, String type, byte[] challenge, String origin)
            throws InvalidPasskeyException {
        ObjectNode client = Json.readObject(new String(json, StandardCharsets.UTF_8));
        if (!type.equals(client.path("type").asText())) {
            throw new InvalidPasskeyException("Not the expected passkey operation");
        }
        if (!MessageDigest.isEqual(challenge, decode(client.path("challenge").asText()))) {
            throw new InvalidPasskeyException("The passkey signed something else");
        }
        // The browser fills this in. Another page, even on another port of this computer, cannot fake it.
        if (!origin.equals(client.path("origin").asText()) || client.path("crossOrigin").asBoolean(false)) {
            throw new InvalidPasskeyException("The passkey was used on another site");
        }
    }

    private static void checkAuthenticatorData(byte[] data, String origin) throws InvalidPasskeyException {
        byte[] site = sha256(URI.create(origin).getHost().getBytes(StandardCharsets.UTF_8));
        if (data.length < HEADER_BYTES || !Arrays.equals(site, Arrays.copyOf(data, site.length))) {
            throw new InvalidPasskeyException("The passkey belongs to another site");
        }
        int needed = USER_PRESENT | USER_VERIFIED;
        if ((data[32] & needed) != needed) {
            throw new InvalidPasskeyException("The passkey did not check a PIN or biometrics");
        }
    }

    /** Windows Hello often makes RSA keys, other authenticators P-256. */
    private static PublicKey readKey(byte[] encoded) throws InvalidPasskeyException {
        for (String algorithm : new String[] {"EC", "RSA"}) {
            try {
                PublicKey key = KeyFactory.getInstance(algorithm).generatePublic(new X509EncodedKeySpec(encoded));
                if (key instanceof ECPublicKey ec && ec.getParams().getOrder().bitLength() == 256
                        || key instanceof RSAPublicKey rsa && rsa.getModulus().bitLength() >= 2048) {
                    return key;
                }
            } catch (GeneralSecurityException e) {
                // Not this type of key.
            }
        }
        throw new InvalidPasskeyException("Unsupported type of passkey");
    }

    /** Rejects r=0 or s=0, which Java 15 to 18 accepted as valid before CVE-2022-21449 was fixed. */
    private static boolean positive(byte[] der) {
        if (der.length < 8 || der[0] != 0x30 || der[2] != 0x02 || der[3] < 1 || der.length < der[3] + 7) {
            return false;
        }
        int s = 4 + der[3];
        if (der[s] != 0x02 || der[s + 1] < 1 || der.length != s + 2 + der[s + 1]) {
            return false;
        }
        return new BigInteger(der, 4, der[3]).signum() > 0 && new BigInteger(der, s + 2, der[s + 1]).signum() > 0;
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static byte[] decode(String text) {
        return Base64.getUrlDecoder().decode(text);
    }
}
