package dev.agentpay.iso;

/** Card numbers that payment providers publish for testing. They belong to nobody. */
public enum TestCard {
    ACTIVE("4111111111111111", "3012", 1_000_00, false),
    LOW_BALANCE("5555555555554444", "3012", 10_00, false),
    BLOCKED("4012888888881881", "3012", 1_000_00, true),
    EXPIRED("378282246310005", "2001", 1_000_00, false);

    final String pan;
    final String expiry;
    final long balance;
    final boolean blocked;

    TestCard(String pan, String expiry, long balance, boolean blocked) {
        this.pan = pan;
        this.expiry = expiry;
        this.balance = balance;
        this.blocked = blocked;
    }
}
