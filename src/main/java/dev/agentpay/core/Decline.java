package dev.agentpay.core;

/** Why the Guard said no. Codes follow the meaning of ISO 8583 data element 39. */
public record Decline(Code code, String message) {
    public enum Code {
        INVALID_MERCHANT("03", "Invalid merchant"),
        INVALID_AMOUNT("13", "Invalid amount"),
        MANDATE_EXPIRED("54", "Expired"),
        NOT_PERMITTED("57", "Transaction not permitted"),
        AMOUNT_LIMIT("61", "Exceeds amount limit"),
        RESTRICTED("62", "Restricted"),
        SECURITY_VIOLATION("63", "Security violation"),
        FREQUENCY_LIMIT("65", "Exceeds frequency limit"),
        SWITCH_INOPERATIVE("91", "Issuer or switch inoperative"),
        NO_ROUTE("92", "Unable to route"),
        DUPLICATE("94", "Duplicate transmission"),
        STEP_UP("1A", "Additional customer authentication required");

        public final String iso;
        public final String meaning;

        Code(String iso, String meaning) {
            this.iso = iso;
            this.meaning = meaning;
        }
    }
}
