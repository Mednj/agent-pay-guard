package dev.agentpay.core;

/** Why the Guard said no. Codes follow the meaning of ISO 8583 field 39 response codes. */
public record Decline(Code code, String message) {
    public enum Code {
        INVALID_MERCHANT("03"),
        INVALID_AMOUNT("13"),
        MANDATE_EXPIRED("54"),
        AMOUNT_LIMIT("61"),
        SECURITY_VIOLATION("63"),
        FREQUENCY_LIMIT("65"),
        DUPLICATE("94");

        public final String iso;

        Code(String iso) {
            this.iso = iso;
        }
    }
}
