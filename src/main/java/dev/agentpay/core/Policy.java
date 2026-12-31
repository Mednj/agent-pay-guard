package dev.agentpay.core;

import dev.agentpay.core.Check.Layer;
import dev.agentpay.core.Decline.Code;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

/**
 * The spending rules. Pure functions: no AI, no I/O, no clock of their own. Amounts are in cents.
 *
 * <p>The unattended limits are modelled on contactless payments, where a card works without a PIN up to an amount
 * and a running total, then asks for the PIN again.
 */
public record Policy(
        String currency, long maxPerPurchase, long maxPerDay, long maxPer30Days, int maxPurchasesPerDay,
        Set<String> allowedMccs, long maxUnattended, long maxUnattendedTotal, int maxPriceDropPercent,
        int maxPendingApprovals, int maxProposalsPerHour, Duration maxMandateLife) {

    /** 5734 software, 5815 digital media, 5816 digital games, 5931 second-hand, 5942 books, 5945 toy and game shops. */
    public static final Policy DEFAULT = new Policy("eur", 100_00, 150_00, 300_00, 3,
            Set.of("5734", "5815", "5816", "5931", "5942", "5945"), 50_00, 80_00, 80, 5, 30, Duration.ofDays(30));

    /** What has already happened, counted by the caller. Unresolved payments count as spent. */
    public record Usage(long spentLast24Hours, long spentLast30Days, int purchasesLast24Hours,
            long unattendedSinceApproval, boolean quoteAlreadyUsed) {}

    /** Overrides some limits. Unknown names are refused, so that a typo cannot leave a limit unchanged silently. */
    public Policy with(Properties p) {
        Set<String> known = Set.of("max_per_purchase_cents", "max_per_day_cents", "max_per_30_days_cents",
                "max_purchases_per_day", "allowed_mccs", "max_unattended_cents", "max_unattended_total_cents");
        for (String name : p.stringPropertyNames()) {
            if (!known.contains(name)) {
                throw new IllegalArgumentException("Unknown limit: " + name);
            }
        }
        return new Policy(currency, number(p, "max_per_purchase_cents", maxPerPurchase),
                number(p, "max_per_day_cents", maxPerDay), number(p, "max_per_30_days_cents", maxPer30Days),
                Math.toIntExact(number(p, "max_purchases_per_day", maxPurchasesPerDay)),
                p.containsKey("allowed_mccs")
                        ? Set.of(p.getProperty("allowed_mccs").strip().split("\\s*,\\s*")) : allowedMccs,
                number(p, "max_unattended_cents", maxUnattended),
                number(p, "max_unattended_total_cents", maxUnattendedTotal),
                maxPriceDropPercent, maxPendingApprovals, maxProposalsPerHour, maxMandateLife);
    }

    private static long number(Properties p, String name, long fallback) {
        String text = p.getProperty(name);
        if (text == null) {
            return fallback;
        }
        if (!text.strip().matches("\\d{1,9}")) {
            throw new IllegalArgumentException("Not a whole number: " + name);
        }
        return Long.parseLong(text.strip());
    }

    /** Refusing early spares the human a pointless approval. The same limits are checked again at payment time. */
    public List<Check> proposal(long maxAmount, String mcc, Duration mandateLife, int pendingApprovals, boolean frozen) {
        return List.of(
                auth("agent-active", !frozen, frozen ? "The agent is frozen" : "The agent is active", Code.RESTRICTED),
                auth("amount-positive", maxAmount > 0, "The maximum price must be above zero", Code.INVALID_AMOUNT),
                merchantCategory(mcc),
                auth("per-purchase", maxAmount <= maxPerPurchase,
                        "Maximum " + money(maxAmount) + ", limit " + money(maxPerPurchase), Code.AMOUNT_LIMIT),
                auth("mandate-life", mandateLife.compareTo(Duration.ofHours(1)) >= 0
                                && mandateLife.compareTo(maxMandateLife) <= 0,
                        "Validity must be between 1 and " + maxMandateLife.toHours() + " hours", Code.MANDATE_EXPIRED),
                auth("pending-approvals", pendingApprovals < maxPendingApprovals,
                        pendingApprovals + " waiting for approval, limit " + maxPendingApprovals, Code.FREQUENCY_LIMIT));
    }

    /** Is this quote for exactly what the human approved? The price is compared separately, as it can drop later. */
    public List<Check> binding(Mandate mandate, Quote quote, Instant now) {
        return List.of(
                mandate("not-expired", now.isBefore(mandate.expiresAt()),
                        "Approval valid until " + mandate.expiresAt(), Code.MANDATE_EXPIRED),
                mandate("same-merchant", mandate.merchantId().equals(quote.merchantId()),
                        "Approved for " + mandate.merchantId(), Code.INVALID_MERCHANT),
                mandate("same-product", mandate.sku().equals(quote.sku()) && mandate.title().equals(quote.title()),
                        "Approved for " + mandate.title(), Code.SECURITY_VIOLATION),
                mandate("same-currency", mandate.currency().equals(quote.currency()) && currency.equals(quote.currency()),
                        "Approved in " + mandate.currency(), Code.INVALID_AMOUNT),
                mandate("amount-positive", quote.amount() > 0, "The quoted price must be above zero",
                        Code.INVALID_AMOUNT),
                mandate("quote-fresh", now.isBefore(quote.expiresAt()),
                        "Quote valid until " + quote.expiresAt(), Code.SECURITY_VIOLATION));
    }

    /** Written as subtractions so that a huge amount cannot overflow past a limit. */
    public List<Check> spending(Quote quote, String mcc, Usage usage) {
        long amount = quote.amount();
        return List.of(
                auth("quote-unused", !usage.quoteAlreadyUsed(), "Each quote is good for one payment", Code.DUPLICATE),
                merchantCategory(mcc),
                auth("per-purchase", amount <= maxPerPurchase,
                        money(amount) + ", limit " + money(maxPerPurchase), Code.AMOUNT_LIMIT),
                auth("daily-amount", amount <= maxPerDay - usage.spentLast24Hours(),
                        money(usage.spentLast24Hours()) + " already spent in 24 hours, limit " + money(maxPerDay),
                        Code.AMOUNT_LIMIT),
                auth("monthly-amount", amount <= maxPer30Days - usage.spentLast30Days(),
                        money(usage.spentLast30Days()) + " already spent in 30 days, limit " + money(maxPer30Days),
                        Code.AMOUNT_LIMIT),
                auth("daily-count", usage.purchasesLast24Hours() < maxPurchasesPerDay,
                        usage.purchasesLast24Hours() + " purchases in 24 hours, limit " + maxPurchasesPerDay,
                        Code.FREQUENCY_LIMIT));
    }

    /** Extra rules when nobody is present. Failing one asks the human again instead of declining. */
    public List<Check> unattended(Quote quote, long priceSeen, Usage usage) {
        long floor = priceSeen - priceSeen * maxPriceDropPercent / 100;
        return List.of(
                Check.of(Layer.UNATTENDED, "unattended-amount", quote.amount() <= maxUnattended,
                        money(quote.amount()) + ", limit without you " + money(maxUnattended), Code.STEP_UP),
                Check.of(Layer.UNATTENDED, "unattended-total",
                        quote.amount() <= maxUnattendedTotal - usage.unattendedSinceApproval(),
                        money(usage.unattendedSinceApproval()) + " paid since you last approved, limit "
                                + money(maxUnattendedTotal), Code.STEP_UP),
                Check.of(Layer.UNATTENDED, "plausible-price", quote.amount() >= floor,
                        "Was " + money(priceSeen) + ", now " + money(quote.amount()), Code.STEP_UP));
    }

    private Check merchantCategory(String mcc) {
        return auth("merchant-category", allowedMccs.contains(mcc),
                "Category " + mcc + ", allowed " + String.join(" ", new TreeSet<>(allowedMccs)), Code.NOT_PERMITTED);
    }

    private static Check auth(String rule, boolean passed, String detail, Code code) {
        return Check.of(Layer.AUTHORIZATION, rule, passed, detail, code);
    }

    private static Check mandate(String rule, boolean passed, String detail, Code code) {
        return Check.of(Layer.MANDATE, rule, passed, detail, code);
    }

    private String money(long cents) {
        return Money.format(cents, currency);
    }
}
