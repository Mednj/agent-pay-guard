package dev.agentpay.core;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.agentpay.core.Check.Layer;
import dev.agentpay.core.Purchase.Payment;
import dev.agentpay.core.Purchase.Status;
import dev.agentpay.gateway.PaymentGateway;
import dev.agentpay.gateway.PaymentSwitch;
import java.security.KeyPair;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * The Payment Guard. The agent can only {@link #propose} and {@link #withdraw}. {@link #approve}, {@link #reject},
 * {@link #retry} and {@link #setFrozen} belong to the human. {@link #checkWaiting} belongs to the timer.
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
    private final Map<String, Merchant> merchants = new LinkedHashMap<>();
    private final Policy policy;
    private final PaymentSwitch paymentSwitch;
    private final EventLog log;
    private final KeyPair userKey;
    private final Clock clock;
    private Instant lastHumanApproval = Instant.MIN;
    private boolean frozen;
    private Passkey passkey;

    public record Proposal(Purchase purchase, Optional<Decline> decline) {}

    /** The request makes no sense in the current state, such as approving twice. */
    public static final class ConflictException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        ConflictException(String message) {
            super(message);
        }
    }

    public PurchaseService(Collection<? extends Merchant> merchants, Policy policy, PaymentSwitch paymentSwitch,
            EventLog log, KeyPair userKey, Clock clock) {
        merchants.forEach(m -> this.merchants.put(m.id(), m));
        this.policy = policy;
        this.paymentSwitch = paymentSwitch;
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

    public Proposal propose(String agentId, String merchantId, String sku, long maxAmount, long validHours,
            String reason) throws Merchant.UnavailableException {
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
                    .filter(p -> p.status().isOpen() && p.merchantId().equals(merchantId)
                            && p.request().sku().equals(sku))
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
            List<Check> checks = policy.proposal(maxAmount, merchant.mcc(), life, pending, frozen);
            Optional<Decline> decline = Check.firstFailure(checks).map(Check::decline);
            if (decline.isEmpty() && !policy.currency().equals(listing.currency())) {
                decline = Optional.of(new Decline(Decline.Code.INVALID_AMOUNT, "Unexpected currency"));
            }

            String id = "pur_" + UUID.randomUUID();
            record(event("PROPOSED", id)
                    .put("agent", agentId)
                    .put("merchant", merchantId)
                    .put("sku", sku)
                    .put("title", listing.title())
                    .put("price_seen", listing.amount())
                    .put("max_amount", maxAmount)
                    .put("currency", listing.currency())
                    .put("valid_hours", life.toHours())
                    .put("approve_before", now.plus(APPROVAL_WINDOW).getEpochSecond())
                    .put("agent_reason", shorten(reason)));
            recordChecks(id, checks);
            decline.ifPresent(d -> recordDecline(id, d));
            return new Proposal(purchases.get(id), decline);
        }
    }

    /** Lets an agent take back a proposal that nobody has approved yet. */
    public synchronized Purchase withdraw(String id) {
        require(id, Status.PENDING_APPROVAL);
        record(event("WITHDRAWN", id));
        return purchases.get(id);
    }

    public synchronized Optional<Purchase> find(String id) {
        return Optional.ofNullable(purchases.get(id)).map(p -> p.asOf(clock.instant()));
    }

    /** Oldest first. */
    public synchronized List<Purchase> list() {
        Instant now = clock.instant();
        return purchases.values().stream().map(p -> p.asOf(now)).toList();
    }

    public Collection<Merchant> merchants() {
        return List.copyOf(merchants.values());
    }

    public Policy policy() {
        return policy;
    }

    public synchronized Policy.Usage usage() {
        return usage("", clock.instant());
    }

    public synchronized boolean isFrozen() {
        return frozen;
    }

    // ---- Human side ----------------------------------------------------------------------------------------

    public synchronized Optional<Passkey> passkey() {
        return Optional.ofNullable(passkey);
    }

    /** From now on, only this passkey can approve. */
    public synchronized void addPasskey(Passkey added) {
        if (passkey != null) {
            throw new ConflictException("A passkey is already registered");
        }
        record(added.write(Json.object().put("at", clock.millis()).put("type", "PASSKEY_ADDED")));
    }

    /** For a lost passkey. Approvals that it signed stop working. */
    public synchronized void removePasskey() {
        if (passkey != null) {
            record(Json.object().put("at", clock.millis()).put("type", "PASSKEY_REMOVED"));
        }
    }

    /** What the human is about to approve. Nothing is recorded yet. */
    public synchronized Mandate draftMandate(String id) {
        Purchase p = require(id, Status.PENDING_APPROVAL);
        // Whole seconds, because that is what the mandate stores.
        Instant expiry = Instant.ofEpochSecond(clock.instant().plus(Duration.ofHours(p.request().validHours())).getEpochSecond());
        return new Mandate("mnd_" + UUID.randomUUID(), id, p.merchantId(), p.request().sku(), p.title(), p.maxAmount(),
                p.currency(), expiry);
    }

    /** Approval with the code, as long as there is no passkey. Then buys at once if the price allows it. */
    public Purchase approve(String id) {
        synchronized (this) {
            if (passkey != null) {
                throw new ConflictException("Approve with your passkey");
            }
            recordApproval(draftMandate(id), null);
        }
        return buy(id, true);
    }

    /** Approval with a passkey that signed exactly this mandate. */
    public Purchase approve(Mandate mandate, Passkey.Proof proof) {
        synchronized (this) {
            require(mandate.purchaseId(), Status.PENDING_APPROVAL);
            if (!signedByHuman(mandate, proof)) {
                throw new ConflictException("The passkey did not sign this approval");
            }
            recordApproval(mandate, proof);
        }
        return buy(mandate.purchaseId(), true);
    }

    private void recordApproval(Mandate mandate, Passkey.Proof proof) {
        ObjectNode event = event("APPROVED", mandate.purchaseId())
                .put("mandate", mandate.sign(userKey.getPrivate()))
                .put("expires_at", mandate.expiresAt().getEpochSecond());
        if (proof != null) {
            event.set("passkey", proof.write());
        }
        record(event);
    }

    private boolean signedByHuman(Mandate mandate, Passkey.Proof proof) {
        if (passkey == null || proof == null) {
            return false;
        }
        try {
            passkey.verify(proof, Passkey.challenge(mandate.statement()));
            return true;
        } catch (Passkey.InvalidPasskeyException e) {
            return false;
        }
    }

    public synchronized Purchase reject(String id) {
        require(id, Status.PENDING_APPROVAL, Status.APPROVED, Status.WAITING, Status.CONFIRMATION_REQUIRED);
        record(event("REJECTED", id));
        return purchases.get(id);
    }

    /** Tries again: a waiting purchase, one that needs you, a payment without a clear answer, or a missed order. */
    public Purchase retry(String id) {
        Purchase p = find(id).orElseThrow(() -> new ConflictException("Unknown purchase"));
        return switch (p.status()) {
            case APPROVED, WAITING, CONFIRMATION_REQUIRED -> {
                synchronized (this) {
                    require(id, Status.APPROVED, Status.WAITING, Status.CONFIRMATION_REQUIRED);
                    record(event("CONFIRMED", id));
                }
                yield buy(id, true);
            }
            case PAYMENT_UNKNOWN -> resolveUnknown(id);
            case PAID -> p.payment().orderId() == null ? confirmOrder(id) : p;
            default -> throw new ConflictException("Nothing to retry");
        };
    }

    /** Blocks every new proposal and every unattended payment at once, like blocking a lost card. */
    public synchronized void setFrozen(boolean freeze) {
        if (freeze != frozen) {
            record(Json.object().put("at", clock.millis()).put("type", freeze ? "AGENT_FROZEN" : "AGENT_UNFROZEN"));
        }
    }

    // ---- Timer ---------------------------------------------------------------------------------------------

    /** Looks for a price drop on every waiting purchase. One failure must not stop the others. */
    public void checkWaiting() {
        for (Purchase p : list()) {
            if (!isFrozen() && (p.status() == Status.WAITING || p.status() == Status.APPROVED)) {
                try {
                    buy(p.id(), false);
                } catch (ConflictException e) {
                    // The human acted on it at the same moment.
                }
            }
        }
    }

    // ---- Payment -------------------------------------------------------------------------------------------

    private Purchase buy(String id, boolean attended) {
        Purchase p = find(id).orElseThrow();
        Merchant merchant = merchants.get(p.merchantId());
        if (merchant == null) {
            return decline(id, new Decline(Decline.Code.INVALID_MERCHANT, "This merchant is no longer allowed"));
        }
        String quoteToken;
        try {
            quoteToken = merchant.requestQuote(p.request().sku());
        } catch (Merchant.UnavailableException e) {
            return postpone(id, "The shop did not answer");
        }

        synchronized (this) {
            // The state may have changed during the network call.
            p = require(id, Status.APPROVED, Status.WAITING, Status.CONFIRMATION_REQUIRED);
            if (frozen && !attended) {
                return p;
            }
            Mandate mandate;
            Quote quote;
            try {
                mandate = Mandate.verify(p.mandate(), userKey.getPublic());
                quote = Quote.verify(quoteToken, merchant.publicKey());
            } catch (Jws.InvalidJwsException | IllegalArgumentException e) {
                return decline(id, new Decline(Decline.Code.SECURITY_VIOLATION, "Invalid signature"));
            }
            if (!mandate.purchaseId().equals(id)) {
                return decline(id, new Decline(Decline.Code.SECURITY_VIOLATION, "Approval of another purchase"));
            }
            Instant now = clock.instant();
            List<Check> checks = new ArrayList<>(policy.binding(mandate, quote, now));
            if (p.proof() != null) {
                boolean signed = signedByHuman(mandate, p.proof());
                checks.add(Check.of(Layer.MANDATE, "human-signature", signed, signed
                        ? "Your passkey signed this product, shop, maximum and expiry"
                        : "No valid passkey signature for this approval", Decline.Code.SECURITY_VIOLATION));
            }
            if (Check.firstFailure(checks).isEmpty() && quote.amount() > mandate.maxAmount()) {
                return postpone(id, "Current price " + Money.format(quote.amount(), quote.currency())
                        + " is above your maximum");
            }
            Policy.Usage usage = usage(quote.id(), now);
            checks.addAll(policy.spending(quote, merchant.mcc(), usage));
            Optional<Check> failure = Check.firstFailure(checks);
            if (failure.isPresent()) {
                recordChecks(id, checks);
                return decline(id, failure.get().decline());
            }
            if (!attended) {
                checks.addAll(policy.unattended(quote, p.request().priceSeen(), usage));
                failure = Check.firstFailure(checks);
                if (failure.isPresent()) {
                    recordChecks(id, checks);
                    record(event("CONFIRMATION_REQUIRED", id).put("code", Decline.Code.STEP_UP.iso)
                            .put("note", "Price " + Money.format(quote.amount(), quote.currency())
                                    + ". This payment needs you: " + failure.get().detail()));
                    return purchases.get(id);
                }
            }
            List<PaymentSwitch.Option> options = options(quote.amount(), quote.currency(), Set.of(), now);
            options.forEach(o -> checks.add(routeCheck(o)));
            Optional<PaymentSwitch.Route> route = chosen(options);
            if (route.isEmpty()) {
                if (options.stream().anyMatch(PaymentSwitch.Option::down)) {
                    return postpone(id, "No payment provider is available right now");
                }
                recordChecks(id, checks);
                return decline(id, new Decline(Decline.Code.NO_ROUTE, "No payment provider accepts this payment"));
            }
            recordChecks(id, checks);
            record(event("PAYMENT_STARTED", id).put("quote", quote.id()).put("amount", quote.amount())
                    .put("via", route.get().name()).put("attended", attended));
        }
        return pay(id);
    }

    private Purchase resolveUnknown(String id) {
        synchronized (this) {
            Purchase p = require(id, Status.PAYMENT_UNKNOWN);
            if (clock.instant().isAfter(p.payment().startedAt().plus(SAFE_RETRY_WINDOW))) {
                throw new ConflictException("Too old to retry safely: check this payment with the provider");
            }
            if (paymentSwitch.find(p.payment().route()).isEmpty()) {
                throw new ConflictException(
                        "This payment was started with: " + p.payment().route() + ". Restart with it to retry");
            }
            record(event("PAYMENT_RETRIED", id));
        }
        return pay(id);
    }

    /**
     * Sends the payment to the recorded provider. Only a definite technical refusal moves on to the next one: after
     * an unclear answer the money may be gone, and a second provider could charge it again.
     */
    private Purchase pay(String id) {
        Set<String> tried = new HashSet<>();
        while (true) {
            Purchase p = find(id).orElseThrow();
            PaymentSwitch.Route route = paymentSwitch.find(p.payment().route()).orElseThrow();
            PaymentGateway.Result result = route.gateway().charge(charge(p));
            paymentSwitch.report(route.name(), result);
            tried.add(route.name());
            synchronized (this) {
                if (result instanceof PaymentGateway.Paid paid) {
                    record(event("PAID", id).put("payment", paid.reference()));
                    break;
                }
                if (result instanceof PaymentGateway.Unknown unknown) {
                    record(event("PAYMENT_UNKNOWN", id).put("note", unknown.message()));
                    return purchases.get(id);
                }
                PaymentGateway.Refused refused = (PaymentGateway.Refused) result;
                Optional<PaymentSwitch.Route> next = refused.technical()
                        ? chosen(options(p.payment().amount(), p.currency(), tried, clock.instant())) : Optional.empty();
                if (next.isEmpty()) {
                    record(event("PAYMENT_FAILED", id).put("code", refused.code()).put("note", refused.message()));
                    return purchases.get(id);
                }
                record(event("PAYMENT_REROUTED", id).put("from", route.name()).put("via", next.get().name())
                        .put("code", refused.code()).put("note", refused.message()));
            }
        }
        return confirmOrder(id);
    }

    /** Same mandate, same key: however often this is sent to a provider, it charges at most once. */
    private PaymentGateway.Charge charge(Purchase p) {
        try {
            Mandate mandate = Mandate.verify(p.mandate(), userKey.getPublic());
            return new PaymentGateway.Charge(mandate.id(), p.payment().amount(), p.currency(), p.title(), p.id(),
                    merchants.get(p.merchantId()).mcc(), p.payment().startedAt());
        } catch (Jws.InvalidJwsException e) {
            throw new ConflictException("The stored approval is not valid");
        }
    }

    private Purchase confirmOrder(String id) {
        Purchase p = find(id).orElseThrow();
        try {
            String order = merchants.get(p.merchantId())
                    .confirmOrder(p.payment().quoteId(), p.payment().reference());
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

    // ---- Switch --------------------------------------------------------------------------------------------

    private List<PaymentSwitch.Option> options(long amount, String currency, Set<String> tried, Instant now) {
        Map<String, Long> usedToday = new HashMap<>();
        for (Purchase p : purchases.values()) {
            // A payment being rerouted is still PAYING on its old route, which is in the tried set.
            if (p.status().countsAsSpent() && p.payment().startedAt().isAfter(now.minus(Duration.ofHours(24)))) {
                usedToday.merge(p.payment().route(), p.payment().amount(), Long::sum);
            }
        }
        return paymentSwitch.evaluate(amount, currency, usedToday, tried);
    }

    private static Optional<PaymentSwitch.Route> chosen(List<PaymentSwitch.Option> options) {
        return options.stream().filter(PaymentSwitch.Option::usable).map(PaymentSwitch.Option::route).findFirst();
    }

    private static Check routeCheck(PaymentSwitch.Option o) {
        return Check.of(Layer.SWITCH, o.route().name(), o.usable(), o.detail(),
                o.down() ? Decline.Code.SWITCH_INOPERATIVE : Decline.Code.NO_ROUTE);
    }

    // ---- Helpers, all called with the lock held or taking it -----------------------------------------------

    private Policy.Usage usage(String quoteId, Instant now) {
        long day = 0;
        long month = 0;
        long unattended = 0;
        int count = 0;
        boolean used = false;
        for (Purchase p : purchases.values()) {
            Payment payment = p.payment();
            if (payment == null) {
                continue;
            }
            used |= quoteId.equals(payment.quoteId());
            if (p.status().countsAsSpent()) {
                boolean today = payment.startedAt().isAfter(now.minus(Duration.ofHours(24)));
                day += today ? payment.amount() : 0;
                count += today ? 1 : 0;
                month += payment.startedAt().isAfter(now.minus(Duration.ofDays(30))) ? payment.amount() : 0;
                boolean alone = !payment.attended() && !payment.startedAt().isBefore(lastHumanApproval);
                unattended += alone ? payment.amount() : 0;
            }
        }
        return new Policy.Usage(day, month, count, unattended, used);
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
        require(id, Status.APPROVED, Status.WAITING, Status.CONFIRMATION_REQUIRED);
        recordDecline(id, decline);
        return purchases.get(id);
    }

    /** Written only when something changed, or the timer would fill the log with identical lines. */
    private synchronized Purchase postpone(String id, String note) {
        Purchase p = require(id, Status.APPROVED, Status.WAITING, Status.CONFIRMATION_REQUIRED);
        if (p.status() != Status.WAITING || !p.note().equals(note)) {
            record(event("WAITING", id).put("note", note));
        }
        return purchases.get(id);
    }

    private void recordDecline(String id, Decline decline) {
        record(event("DECLINED", id)
                .put("code", decline.code().name())
                .put("iso", decline.code().iso)
                .put("note", decline.message()));
    }

    private void recordChecks(String id, List<Check> checks) {
        ObjectNode event = event("CHECKED", id);
        Check.write(checks, event.putArray("checks"));
        record(event);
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
        String type = Json.text(e, "type");
        Instant at = Instant.ofEpochMilli(Json.wholeNumber(e, "at"));
        if (type.equals("AGENT_FROZEN") || type.equals("AGENT_UNFROZEN")) {
            frozen = type.equals("AGENT_FROZEN");
            return;
        }
        if (type.equals("PASSKEY_ADDED") || type.equals("PASSKEY_REMOVED")) {
            passkey = type.equals("PASSKEY_ADDED") ? Passkey.read(e) : null;
            return;
        }
        String id = Json.text(e, "purchase");
        String note = e.path("note").asText("");
        String code = e.path("code").asText("");
        if (type.equals("PROPOSED")) {
            Purchase.Request request = new Purchase.Request(id, e.path("agent").asText("agent"),
                    Json.text(e, "merchant"), Json.text(e, "sku"), Json.text(e, "title"),
                    Json.wholeNumber(e, "price_seen"), Json.wholeNumber(e, "max_amount"), Json.text(e, "currency"),
                    e.path("agent_reason").asText(""), at, Json.wholeNumber(e, "valid_hours"));
            purchases.put(id, new Purchase(request, Status.PENDING_APPROVAL, "", "", null, null,
                    Instant.ofEpochSecond(Json.wholeNumber(e, "approve_before")), null, List.of()));
            return;
        }
        if (type.equals("APPROVED") || type.equals("CONFIRMED")) {
            lastHumanApproval = at;
        }
        Purchase p = purchases.get(id);
        Payment pay = p.payment();
        purchases.put(id, switch (type) {
            case "CHECKED" -> p.withChecks(Check.read(e.path("checks")));
            case "APPROVED" -> p.withMandate(Json.text(e, "mandate"), Passkey.Proof.read(e.path("passkey")),
                    Instant.ofEpochSecond(Json.wholeNumber(e, "expires_at")));
            case "CONFIRMED" -> p;
            case "REJECTED" -> p.with(Status.REJECTED, "You said no", "");
            case "WITHDRAWN" -> p.with(Status.WITHDRAWN, "Taken back by the agent", "");
            case "DECLINED" -> p.with(Status.DECLINED, note, e.path("iso").asText(""));
            case "WAITING" -> p.with(Status.WAITING, note, "");
            case "CONFIRMATION_REQUIRED" -> p.with(Status.CONFIRMATION_REQUIRED, note, code);
            // Payments logged before attended existed were all approved by a human just before.
            case "PAYMENT_STARTED" -> p.withPayment(Status.PAYING, new Payment(Json.text(e, "quote"),
                    Json.wholeNumber(e, "amount"), at, Json.text(e, "via"), e.path("attended").asBoolean(true),
                    null, null));
            case "PAYMENT_REROUTED" -> p.withPayment(Status.PAYING, new Payment(pay.quoteId(), pay.amount(),
                    pay.startedAt(), Json.text(e, "via"), pay.attended(), null, null));
            case "PAYMENT_RETRIED" -> p.with(Status.PAYING, "", "");
            case "PAYMENT_UNKNOWN" -> p.with(Status.PAYMENT_UNKNOWN, note, "");
            case "PAYMENT_FAILED" -> p.with(Status.PAYMENT_FAILED, note, code);
            case "PAID" -> p.withPayment(Status.PAID, new Payment(pay.quoteId(), pay.amount(), pay.startedAt(),
                    pay.route(), pay.attended(), Json.text(e, "payment"), null));
            case "ORDER_CONFIRMED" -> p.withPayment(Status.PAID, new Payment(pay.quoteId(), pay.amount(),
                    pay.startedAt(), pay.route(), pay.attended(), pay.reference(), Json.text(e, "order")));
            case "ORDER_NOT_CONFIRMED" -> p.with(Status.PAID, note, "");
            default -> throw new IllegalStateException("Unknown event type in the audit log");
        });
    }

    private static String shorten(String reason) {
        String text = reason == null ? "" : reason.strip();
        return text.length() <= MAX_REASON_LENGTH ? text : text.substring(0, MAX_REASON_LENGTH) + "...";
    }
}
