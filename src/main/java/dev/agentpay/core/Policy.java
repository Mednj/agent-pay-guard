package dev.agentpay.core;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/** The spending rules. Pure functions: no AI, no I/O, no clock of their own. Amounts are in cents. */
public record Policy(
        String currency, long maxPerPurchase, long maxPer30Days, int maxPurchasesPerDay,
        int maxPendingApprovals, int maxProposalsPerHour, Duration maxMandateLife) {

    public static final Policy DEFAULT =
            new Policy("eur", 100_00, 150_00, 3, 5, 30, Duration.ofDays(30));

    /** What has already happened, counted by the caller. Unresolved payments count as spent. */
    public record Usage(long spentLast30Days, int purchasesLast24Hours, boolean quoteAlreadyUsed) {}

    public Optional<Decline> checkProposal(long maxAmount, Duration mandateLife, int pendingApprovals) {
        if (maxAmount <= 0) {
            return decline(Decline.Code.INVALID_AMOUNT, "The maximum price must be above zero");
        }
        if (maxAmount > maxPerPurchase) {
            return decline(Decline.Code.AMOUNT_LIMIT, "Above the limit per purchase");
        }
        if (mandateLife.compareTo(Duration.ofHours(1)) < 0 || mandateLife.compareTo(maxMandateLife) > 0) {
            return decline(Decline.Code.MANDATE_EXPIRED,
                    "Validity must be between 1 and " + maxMandateLife.toHours() + " hours");
        }
        if (pendingApprovals >= maxPendingApprovals) {
            return decline(Decline.Code.FREQUENCY_LIMIT, "Too many purchases already wait for approval");
        }
        return Optional.empty();
    }

    /** Is this quote for exactly what the human approved? Price is checked separately, as it can drop later. */
    public Optional<Decline> checkBinding(Mandate mandate, Quote quote, Instant now) {
        if (!now.isBefore(mandate.expiresAt())) {
            return decline(Decline.Code.MANDATE_EXPIRED, "The approval has expired");
        }
        if (!mandate.merchantId().equals(quote.merchantId())) {
            return decline(Decline.Code.INVALID_MERCHANT, "The quote comes from another merchant");
        }
        if (!mandate.sku().equals(quote.sku()) || !mandate.title().equals(quote.title())) {
            return decline(Decline.Code.SECURITY_VIOLATION, "The quote is for a different product");
        }
        if (!mandate.currency().equals(quote.currency()) || !currency.equals(quote.currency())) {
            return decline(Decline.Code.INVALID_AMOUNT, "Unexpected currency");
        }
        if (quote.amount() <= 0) {
            return decline(Decline.Code.INVALID_AMOUNT, "The quoted price must be above zero");
        }
        if (!now.isBefore(quote.expiresAt())) {
            return decline(Decline.Code.SECURITY_VIOLATION, "The merchant's quote has expired");
        }
        return Optional.empty();
    }

    public Optional<Decline> checkSpending(Quote quote, Usage usage) {
        if (usage.quoteAlreadyUsed()) {
            return decline(Decline.Code.DUPLICATE, "This quote was already used");
        }
        if (quote.amount() > maxPerPurchase) {
            return decline(Decline.Code.AMOUNT_LIMIT, "Above the limit per purchase");
        }
        // Written as a subtraction so that a huge amount cannot overflow past the limit.
        if (quote.amount() > maxPer30Days - usage.spentLast30Days()) {
            return decline(Decline.Code.AMOUNT_LIMIT, "Above the 30-day budget");
        }
        if (usage.purchasesLast24Hours() >= maxPurchasesPerDay) {
            return decline(Decline.Code.FREQUENCY_LIMIT, "Too many purchases in 24 hours");
        }
        return Optional.empty();
    }

    private static Optional<Decline> decline(Decline.Code code, String message) {
        return Optional.of(new Decline(code, message));
    }
}
