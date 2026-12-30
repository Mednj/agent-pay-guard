package dev.agentpay.web;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/** Proves that a human is at the keyboard. Phase 2 replaces it with a passkey. */
public final class ApprovalCode {
    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final int MAX_FAILURES = 5;
    private static final Duration LOCK = Duration.ofMinutes(1);

    private final byte[] code;
    private final Clock clock;
    private int failures;
    private Instant lockedUntil = Instant.MIN;

    public enum Check { OK, WRONG, LOCKED }

    public ApprovalCode(String code, Clock clock) {
        if (code.length() < 8) {
            throw new IllegalArgumentException("The approval code needs at least 8 characters");
        }
        this.code = code.getBytes(StandardCharsets.UTF_8);
        this.clock = clock;
    }

    public static String random() {
        SecureRandom random = new SecureRandom();
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            text.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return text.toString();
    }

    public synchronized Check check(String attempt) {
        if (clock.instant().isBefore(lockedUntil)) {
            return Check.LOCKED;
        }
        if (attempt != null && MessageDigest.isEqual(code, attempt.strip().getBytes(StandardCharsets.UTF_8))) {
            failures = 0;
            return Check.OK;
        }
        if (++failures >= MAX_FAILURES) {
            failures = 0;
            lockedUntil = clock.instant().plus(LOCK);
        }
        return Check.WRONG;
    }
}
