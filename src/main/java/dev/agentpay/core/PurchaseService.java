package dev.agentpay.core;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.agentpay.core.Purchase.Status;
import dev.agentpay.gateway.PaymentGateway;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * The Payment Guard. The agent can only call {@link #propose}. {@link #approve}, {@link #reject} and
 * {@link #retry} belong to the human.
 *
 * <p>Checks and the PAYMENT_STARTED event happen under one lock, so two purchases can never both use the last
 * of the budget. Network calls happen outside the lock.
 */
public final class PurchaseService {
    private static final Duration APPROVAL_WINDOW = Duration.ofHours(24);
    /** Stripe may forget an idempotency key after 24 hours; past this, a retry could charge twice. */
    private static final Duration SAFE_RETRY_WINDOW = Duration.ofHours(23);
    private static final int MAX_REASON_LENGTH = 300;

    private final Map<String, Purchase> purchases = new LinkedHashMap<>();
    private final Deque<Instant> recentProposals = new ArrayDeque<>();
    private final Map<String, Merchant> merchants;
    private final Policy policy;
    private final PaymentGateway gateway;
    private final EventLog log;
    private final KeyPair userKey;
    private final Clock clock;

    public record Proposal(Purchase purchase, Optional<Decline> decline) {}

    /** The request makes no sense in the current state, such as approving twice. */
    public static final class ConflictException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ConflictException(String message) {
            super(message);
        }
    }

    public PurchaseService(Collection<? extends Merchant> merchants, Policy policy, PaymentGateway gateway,
            EventLog log, KeyPair userKey, Clock clock) {
        this.merchants = new LinkedHashMap<>();
        merchants.forEach(m -> this.merchants.put(m.id(), m));
        this.policy = policy;
        this.gateway = gateway;
        this.log = log;
        this.userKey = userKey;
        this.clock = clock;
        log.history().forEach(this::apply);
        for (Purchase p : List.copyOf(purchases.values())) {
            if (p.status() == Status.PAYING) {
                record(event("PAYMENT_UNKNOWN", p.id()).put("note", "The Guard stopped during the payment"));
            }
        }
    }

    // ---- Agent side ----------------------------------------------------------------------------------------

    public Proposal propose(String merchantId, String sku, long maxAmount, long validHours, String reason)
            throws Merchant.UnavailableException {
        synchronized (this) {
            Optional<Decline> decline = tooManyProposals();
            if (decline.isPresent()) {
                return new Proposal(null, decline);
            }
        }
        Merchant merchant = merchants.get(merchantId);
        if (merchant == null) {
            return new Proposal(null, Optional.of(new Decline(Decline.Code.INVALID_MERCHANT, "Unknown merchant")));
        }
        // The human must see the shop's own title and price, not what the agent says they are.
        Merchant.Listing listing = merchant.listing(sku);

        synchronized (this) {
            Instant now = clock.instant();
            Optional<Purchase> open = list().stream()
                    .filter(p -> p.status().isOpen() && p.merchantId().equals(merchantId) && p.sku().equals(sku))
                    .findFirst();
            if (open.isPresent()) {
                // An agent that repeats itself gets the same purchase back, never a second one.
                return open.get().maxAmount() == maxAmount
                        ? new Proposal(open.get(), Optional.empty())
                        : new Proposal(open.get(), Optional.of(new Decline(Decline.Code.DUPLICATE,
                                "A purchase of this product is already open with another maximum price")));
            }
            int pending = (int) list().stream().filter(p -> p.status() == Status.PENDING_APPROVAL).count();
            // Bounded before it becomes a Duration, which a huge number would overflow.
            Duration life = Duration.ofHours(Math.max(0, Math.min(validHours, 1_000_000)));
            Optional<Decline> decline = policy.checkProposal(maxAmount, life, pending);
            if (decline.isEmpty() && !policy.currency().equals(listing.currency())) {
                decline = Optional.of(new Decline(Decline.Code.INVALID_AMOUNT, "Unexpected currency"));
            }

            String id = "pur_" + UUID.randomUUID();
            record(event("PROPOSED", id)
                    .put("merchant", merchantId)
                    .put("sku", sku)
                    .put("title", listing.title())
                    .put("price_seen", listing.amount())
                    .put("max_amount", maxAmount)
                    .put("currency", listing.currency())
                    .put("valid_hours", life.toHours())
                    .put("approve_before", now.plus(APPROVAL_WINDOW).getEpochSecond())
                    .put("agent_reason", shorten(reason)));
            decline.ifPresent(d -> recordDecline(id, d));
            return new Proposal(purchases.get(id), decline);
        }
    }

    public synchronized Optional<Purchase> find(String id) {
        return Optional.ofNullable(purchases.get(id)).map(p -> p.asOf(clock.instant()));
    }

    /** Oldest first. */
    public synchronized List<Purchase> list() {
        Instant now = clock.instant();
        return purchases.values().stream().map(p -> p.asOf(now)).toList();
    }

    // ---- Human side ----------------------------------------------------------------------------------------

    /** Signs the mandate, then buys at once if the price allows it. */
    public Purchase approve(String id) {
        synchronized (this) {
            Purchase p = require(id, Status.PENDING_APPROVAL);
            Instant expiry = clock.instant().plus(Duration.ofHours(p.validHours()));
            Mandate mandate = new Mandate("mnd_" + UUID.randomUUID(), id, p.merchantId(), p.sku(), p.title(),
                    p.maxAmount(), p.currency(), expiry);
            record(event("APPROVED", id)
                    .put("mandate", mandate.sign(userKey.getPrivate()))
                    .put("expires_at", expiry.getEpochSecond()));
        }
        return buy(id);
    }

    public synchronized Purchase reject(String id) {
        require(id, Status.PENDING_APPROVAL, Status.APPROVED, Status.WAITING);
        record(event("REJECTED", id));
        return purchases.get(id);
    }

    /** Tries again: a waiting purchase, a payment without a clear answer, or an order the shop missed. */
    public Purchase retry(String id) {
        Purchase p = find(id).orElseThrow(() -> new ConflictException("Unknown purchase"));
        return switch (p.status()) {
            case APPROVED, WAITING -> buy(id);
            case PAYMENT_UNKNOWN -> resolveUnknown(id);
            case PAID -> p.orderId() == null ? confirmOrder(id) : p;
            default -> throw new ConflictException("Nothing to retry");
        };
    }

    // ---- Payment -------------------------------------------------------------------------------------------

    private Purchase buy(String id) {
        Purchase p = find(id).orElseThrow();
        Merchant merchant = merchants.get(p.merchantId());
        if (merchant == null) {
            return decline(id, new Decline(Decline.Code.INVALID_MERCHANT, "This merchant is no longer allowed"));
        }
        String quoteToken;
        try {
            quoteToken = merchant.requestQuote(p.sku());
        } catch (Merchant.UnavailableException e) {
            return postpone(id, "The shop did not answer");
        }

        PaymentGateway.Charge charge;
        synchronized (this) {
            // The state may have changed during the network call.
            p = require(id, Status.APPROVED, Status.WAITING);
            Mandate mandate;
            Quote quote;
            try {
                mandate = Mandate.verify(p.mandate(), userKey.getPublic());
                quote = Quote.verify(quoteToken, merchant.publicKey());
            } catch (Jws.InvalidJwsException | IllegalArgumentException e) {
                return decline(id, new Decline(Decline.Code.SECURITY_VIOLATION, "Invalid signature"));
            }
            Instant now = clock.instant();
            Optional<Decline> decline = mandate.purchaseId().equals(id)
                    ? policy.checkBinding(mandate, quote, now)
                    : Optional.of(new Decline(Decline.Code.SECURITY_VIOLATION, "Approval of another purchase"));
            if (decline.isPresent()) {
                return decline(id, decline.get());
            }
            if (quote.amount() > mandate.maxAmount()) {
                return postpone(id, "Current price " + Money.format(quote.amount(), quote.currency())
                        + " is above your maximum");
            }
            decline = policy.checkSpending(quote, usage(quote, now));
            if (decline.isPresent()) {
                return decline(id, decline.get());
            }
            record(event("PAYMENT_STARTED", id).put("quote", quote.id())
                    .put("amount", quote.amount()).put("via", gateway.name()));
            charge = charge(purchases.get(id), mandate);
        }
        return settle(id, charge);
    }

    private Purchase resolveUnknown(String id) {
        PaymentGateway.Charge charge;
        synchronized (this) {
            Purchase p = require(id, Status.PAYMENT_UNKNOWN);
            if (clock.instant().isAfter(p.paymentStartedAt().plus(SAFE_RETRY_WINDOW))) {
                throw new ConflictException("Too old to retry safely: check this payment in the Stripe dashboard");
            }
            if (!gateway.name().equals(p.gateway())) {
                throw new ConflictException("This payment was started with: " + p.gateway() + ". Restart with it to retry");
            }
            try {
                charge = charge(p, Mandate.verify(p.mandate(), userKey.getPublic()));
            } catch (Jws.InvalidJwsException e) {
                throw new ConflictException("The stored approval is not valid");
            }
            record(event("PAYMENT_RETRIED", id));
        }
        return settle(id, charge);
    }

    /** Same mandate, same key: however often this is sent, the provider charges at most once. */
    private static PaymentGateway.Charge charge(Purchase p, Mandate mandate) {
        return new PaymentGateway.Charge(mandate.id(), p.amount(), p.currency(), p.title(), p.id(),
                p.paymentStartedAt());
    }

    private Purchase settle(String id, PaymentGateway.Charge charge) {
        PaymentGateway.Result result = gateway.charge(charge);
        synchronized (this) {
            if (result instanceof PaymentGateway.Paid paid) {
                record(event("PAID", id).put("payment", paid.reference()));
            } else if (result instanceof PaymentGateway.Refused refused) {
                record(event("PAYMENT_FAILED", id).put("note", refused.message() + " (" + refused.code() + ")"));
                return purchases.get(id);
            } else if (result instanceof PaymentGateway.Unknown unknown) {
                record(event("PAYMENT_UNKNOWN", id).put("note", unknown.message()));
                return purchases.get(id);
            }
        }
        return confirmOrder(id);
    }

    private Purchase confirmOrder(String id) {
        Purchase p = find(id).orElseThrow();
        try {
            String order = merchants.get(p.merchantId()).confirmOrder(p.quoteId(), p.paymentReference());
            synchronized (this) {
                record(event("ORDER_CONFIRMED", id).put("order", order));
            }
        } catch (Merchant.UnavailableException e) {
            synchronized (this) {
                record(event("ORDER_NOT_CONFIRMED", id).put("note", "Paid, but the shop did not confirm the order"));
            }
        }
        return find(id).orElseThrow();
    }

    // ---- Helpers, all called with the lock held or taking it -----------------------------------------------

    private Policy.Usage usage(Quote quote, Instant now) {
        long spent = 0;
        int count = 0;
        boolean used = false;
        for (Purchase p : purchases.values()) {
            used |= quote.id().equals(p.quoteId());
            if (p.status().countsAsSpent()) {
                spent += p.paymentStartedAt().isAfter(now.minus(Duration.ofDays(30))) ? p.amount() : 0;
                count += p.paymentStartedAt().isAfter(now.minus(Duration.ofHours(24))) ? 1 : 0;
            }
        }
        return new Policy.Usage(spent, count, used);
    }

    private Optional<Decline> tooManyProposals() {
        Instant now = clock.instant();
        while (!recentProposals.isEmpty() && recentProposals.peek().isBefore(now.minus(Duration.ofHours(1)))) {
            recentProposals.poll();
        }
        if (recentProposals.size() >= policy.maxProposalsPerHour()) {
            return Optional.of(new Decline(Decline.Code.FREQUENCY_LIMIT, "Too many proposals this hour"));
        }
        recentProposals.add(now);
        return Optional.empty();
    }

    private Purchase require(String id, Status... allowed) {
        Purchase p = find(id).orElseThrow(() -> new ConflictException("Unknown purchase"));
        if (!List.of(allowed).contains(p.status())) {
            throw new ConflictException("Not possible: this purchase is " + p.status());
        }
        return p;
    }

    private synchronized Purchase decline(String id, Decline decline) {
        require(id, Status.APPROVED, Status.WAITING);
        recordDecline(id, decline);
        return purchases.get(id);
    }

    private synchronized Purchase postpone(String id, String note) {
        require(id, Status.APPROVED, Status.WAITING);
        record(event("WAITING", id).put("note", note));
        return purchases.get(id);
    }

    private void recordDecline(String id, Decline decline) {
        record(event("DECLINED", id)
                .put("code", decline.code().name())
                .put("iso", decline.code().iso)
                .put("note", decline.message() + " (code " + decline.code().iso + ")"));
    }

    private ObjectNode event(String type, String purchaseId) {
        return Json.object().put("at", clock.millis()).put("type", type).put("purchase", purchaseId);
    }

    /** Disk first, memory second: the state never shows something the audit log lacks. */
    private void record(ObjectNode event) {
        log.append(event);
        apply(event);
    }

    private void apply(ObjectNode e) {
        String id = Json.text(e, "purchase");
        Instant at = Instant.ofEpochMilli(Json.wholeNumber(e, "at"));
        String note = e.path("note").asText("");
        if (Json.text(e, "type").equals("PROPOSED")) {
            purchases.put(id, new Purchase(id, Json.text(e, "merchant"), Json.text(e, "sku"), Json.text(e, "title"),
                    Json.wholeNumber(e, "price_seen"), Json.wholeNumber(e, "max_amount"), Json.text(e, "currency"),
                    e.path("agent_reason").asText(""), at,
                    Instant.ofEpochSecond(Json.wholeNumber(e, "approve_before")), Json.wholeNumber(e, "valid_hours"),
                    Status.PENDING_APPROVAL, "", null, null, 0, null, null, null, null));
            return;
        }
        Purchase p = purchases.get(id);
        purchases.put(id, switch (Json.text(e, "type")) {
            case "APPROVED" -> p.withMandate(Json.text(e, "mandate"),
                    Instant.ofEpochSecond(Json.wholeNumber(e, "expires_at")));
            case "REJECTED" -> p.with(Status.REJECTED, "You said no");
            case "DECLINED" -> p.with(Status.DECLINED, note);
            case "WAITING" -> p.with(Status.WAITING, note);
            case "PAYMENT_STARTED" -> p.withPayment(Json.text(e, "quote"), Json.wholeNumber(e, "amount"), at,
                    Json.text(e, "via"));
            case "PAYMENT_RETRIED" -> p.with(Status.PAYING, "");
            case "PAYMENT_UNKNOWN" -> p.with(Status.PAYMENT_UNKNOWN, note);
            case "PAYMENT_FAILED" -> p.with(Status.PAYMENT_FAILED, note);
            case "PAID" -> p.withResult(Json.text(e, "payment"), null);
            case "ORDER_CONFIRMED" -> p.withResult(p.paymentReference(), Json.text(e, "order"));
            case "ORDER_NOT_CONFIRMED" -> p.with(Status.PAID, note);
            default -> throw new IllegalStateException("Unknown event type in the audit log");
        });
    }

    private static String shorten(String reason) {
        String text = reason == null ? "" : reason.strip();
        return text.length() <= MAX_REASON_LENGTH ? text : text.substring(0, MAX_REASON_LENGTH) + "...";
    }
}
