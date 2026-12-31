package dev.agentpay.web;

import dev.agentpay.core.Check;
import dev.agentpay.core.EventLog;
import dev.agentpay.core.Merchant;
import dev.agentpay.core.Money;
import dev.agentpay.core.Policy;
import dev.agentpay.core.Purchase;
import dev.agentpay.core.Purchase.Status;
import dev.agentpay.core.PurchaseService;
import dev.agentpay.gateway.PaymentSwitch;
import dev.agentpay.iso.IsoTrace;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;

/** The human's pages. Every value goes through {@link #escape}: titles and reasons come from outsiders. */
public final class Pages {
    private static final ZoneId ZONE = ZoneId.systemDefault();
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.ENGLISH).withZone(ZONE);
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZONE);
    private static final int REFRESH_SECONDS = 5;
    private static final String PASSKEY_ALERT = "<p class=\"alert\" id=\"passkey-alert\" role=\"alert\"></p>";
    private static final String STYLE = """
            :root{color-scheme:light dark;--bg:#f6f4f1;--card:#fff;--ink:#1f1b18;--soft:#6b625b;--line:#ddd6cf;
              --main:#8a4b22;--on-main:#fff;--bad:#a3261b;--good:#1d6b3a;--wait:#805500}
            @media(prefers-color-scheme:dark){:root{--bg:#141110;--card:#1f1a18;--ink:#f1ebe6;--soft:#b0a49a;
              --line:#3a322d;--main:#d99462;--on-main:#1b120c;--bad:#ff9a8d;--good:#7ed3a0;--wait:#f0c36a}}
            *{box-sizing:border-box}
            body{margin:0;background:var(--bg);color:var(--ink);font:16px/1.5 system-ui,sans-serif}
            main{max-width:36rem;margin:0 auto;padding:2rem 1rem}main.wide{max-width:72rem}
            h1{font-size:1.5rem;line-height:1.25;margin:0 0 1rem;overflow-wrap:anywhere}
            h2{font-size:1.05rem;margin:0 0 .75rem}
            a{color:var(--main)}
            .card{background:var(--card);border:1px solid var(--line);border-radius:12px;padding:1.25rem;margin:0 0 1rem;min-width:0}
            .grid{display:grid;gap:1rem;grid-template-columns:repeat(auto-fit,minmax(min(100%,27rem),1fr))}
            .grid .card{margin:0}.grid+*{margin-top:1rem}
            .top{display:flex;flex-wrap:wrap;gap:1rem;align-items:center;justify-content:space-between;margin-bottom:1rem}
            .top h1{margin:0}
            dl{display:grid;grid-template-columns:auto 1fr;gap:.5rem 1rem;margin:0}
            dt{color:var(--soft)}dd{margin:0;text-align:right;overflow-wrap:anywhere}
            .max{font-size:1.25rem;font-weight:700}
            .alert:empty{display:none}
            .soft{color:var(--soft);font-size:.9rem;margin:.25rem 0}
            .alert,.bad{color:var(--bad);font-weight:600}.good{color:var(--good);font-weight:600}
            .wait{color:var(--wait);font-weight:600}
            label{display:block;font-weight:600;margin-bottom:.35rem}
            input{width:100%;font:inherit;padding:.65rem;border:1px solid var(--soft);border-radius:8px;
              background:var(--bg);color:var(--ink)}
            .row{display:flex;gap:.75rem;margin-top:1rem}
            button{flex:1;font:inherit;font-weight:600;padding:.7rem;border-radius:8px;cursor:pointer;
              border:1px solid var(--main);background:var(--main);color:var(--on-main)}
            button.no{background:transparent;color:var(--ink);border-color:var(--soft)}
            .inline{display:flex;gap:.5rem;align-items:center}.inline button{flex:none;padding:.5rem 1rem}
            .inline input{width:11rem;padding:.5rem}
            .scroll{overflow-x:auto}table{border-collapse:collapse;width:100%;font-size:.92rem}
            th{text-align:left;color:var(--soft);font-weight:600}
            th,td{padding:.45rem .75rem .45rem 0;border-top:1px solid var(--line);vertical-align:top}
            tr:first-child th{border:0}td.num,th.num{text-align:right;white-space:nowrap}
            progress{width:100%;height:.6rem;accent-color:var(--main)}
            .limit{margin:0 0 .9rem}.limit div{display:flex;justify-content:space-between;gap:1rem}
            code,.iso{font:.82rem/1.5 ui-monospace,Consolas,monospace;overflow-wrap:anywhere}
            .iso{margin:0;padding:.35rem 0;border-top:1px solid var(--line)}
            """;

    private final PurchaseService service;
    private final PaymentSwitch paymentSwitch;
    private final IsoTrace isoTrace;
    private final EventLog log;

    public Pages(PurchaseService service, PaymentSwitch paymentSwitch, IsoTrace isoTrace, EventLog log) {
        this.service = service;
        this.paymentSwitch = paymentSwitch;
        this.isoTrace = isoTrace;
        this.log = log;
    }

    String message(String text) {
        return layout(text, "", "", "<h1>" + escape(text) + "</h1><p><a href=\"/\">Dashboard</a></p>");
    }

    // ---- Dashboard -----------------------------------------------------------------------------------------

    String dashboard(String alert) {
        String warning = alert.isEmpty() ? "" : "<p class=\"alert\" role=\"alert\">" + escape(alert) + "</p>";
        String body = "<div class=\"top\"><h1>Payment Guard</h1>" + agentControl() + "</div>" + warning
                + "<p class=\"soft\">" + (service.passkey().isPresent() ? "You approve with your <a href=\"/passkey\">passkey</a>."
                        : "You approve with a typed code. <a href=\"/passkey\">Use Windows Hello or another passkey</a>") + "</p>"
                + purchases()
                + "<div class=\"grid\">" + limits() + providers() + messages() + audit() + "</div>";
        // The page only refreshes while nobody can be typing a code in it.
        String refresh = service.isFrozen() || !alert.isEmpty() ? ""
                : "<meta http-equiv=\"refresh\" content=\"" + REFRESH_SECONDS + "\">";
        return layout("Dashboard", refresh, "wide", body);
    }

    private String agentControl() {
        if (service.isFrozen()) {
            if (service.passkey().isPresent()) {
                return "<div class=\"inline\"><span class=\"bad\">Agent frozen</span><button data-base=\"/agent-control\""
                        + " data-passkey=\"unfreeze\">Unfreeze with your passkey</button></div>" + PASSKEY_ALERT;
            }
            return "<form class=\"inline\" method=\"post\" action=\"/agent-control/unfreeze\">"
                    + "<span class=\"bad\">Agent frozen</span>"
                    + "<input name=\"code\" type=\"password\" autocomplete=\"off\" aria-label=\"Approval code\""
                    + " placeholder=\"Approval code\" required><button>Unfreeze</button></form>";
        }
        return "<form class=\"inline\" method=\"post\" action=\"/agent-control/freeze\">"
                + "<span class=\"good\">Agent active</span><button class=\"no\">Freeze agent</button></form>";
    }

    private String purchases() {
        List<Purchase> all = service.list();
        StringBuilder rows = new StringBuilder();
        for (int i = all.size() - 1; i >= Math.max(0, all.size() - 12); i--) {
            Purchase p = all.get(i);
            rows.append("<tr><td><a href=\"/purchases/").append(escape(p.id())).append("\">").append(escape(p.title()))
                    .append("</a></td><td>").append(escape(merchantName(p.merchantId()))).append("</td><td>")
                    .append(status(p)).append("</td><td>").append(p.code().isEmpty() ? "" : "<code>" + escape(p.code()) + "</code>")
                    .append("</td><td class=\"num\">").append(money(p.maxAmount(), p)).append("</td><td class=\"num\">")
                    .append(p.status().countsAsSpent() ? money(p.payment().amount(), p) : "").append("</td></tr>");
        }
        String table = all.isEmpty() ? "<p>Your agent has not proposed anything yet.</p>"
                : "<div class=\"scroll\"><table><tr><th>Product</th><th>Shop</th><th>Status</th><th>Code</th>"
                        + "<th class=\"num\">Maximum</th><th class=\"num\">Paid</th></tr>" + rows + "</table></div>";
        return "<section class=\"card\"><h2>Purchases</h2>" + table + "</section>";
    }

    private String limits() {
        Policy policy = service.policy();
        Policy.Usage usage = service.usage();
        String c = policy.currency();
        return "<section class=\"card\"><h2>Authorization limits</h2>"
                + bar("Spent in 24 hours", usage.spentLast24Hours(), policy.maxPerDay(), c)
                + bar("Spent in 30 days", usage.spentLast30Days(), policy.maxPer30Days(), c)
                + bar("Purchases in 24 hours", usage.purchasesLast24Hours(), policy.maxPurchasesPerDay(), "")
                + bar("Paid without you since your last approval", usage.unattendedSinceApproval(),
                        policy.maxUnattendedTotal(), c)
                + "<p class=\"soft\">Per purchase: " + escape(Money.format(policy.maxPerPurchase(), c))
                + ". Without you: " + escape(Money.format(policy.maxUnattended(), c)) + ".</p></section>";
    }

    private static String bar(String name, long used, long limit, String currency) {
        String text = currency.isEmpty() ? used + " of " + limit
                : Money.format(used, currency) + " of " + Money.format(limit, currency);
        return "<div class=\"limit\"><div><span>" + name + "</span><span>" + escape(text) + "</span></div><progress max=\""
                + limit + "\" value=\"" + Math.min(used, limit) + "\" aria-label=\"" + name + "\"></progress></div>";
    }

    private String providers() {
        StringBuilder rows = new StringBuilder();
        for (PaymentSwitch.Route r : paymentSwitch.routes()) {
            boolean down = paymentSwitch.isDown(r.name());
            rows.append("<tr><td>").append(escape(r.name())).append("</td><td class=\"").append(down ? "bad" : "good")
                    .append("\">").append(down ? "Skipped" : "Available").append("</td><td class=\"num\">")
                    .append(escape(Money.format(r.maxAmount(), "eur"))).append("</td><td class=\"num\">")
                    .append(escape(Money.format(r.maxPerDay(), "eur"))).append("</td></tr>");
        }
        return "<section class=\"card\"><h2>Payment switch</h2><div class=\"scroll\"><table><tr><th>Provider, in order</th>"
                + "<th>State</th><th class=\"num\">Per payment</th><th class=\"num\">Per day</th></tr>" + rows
                + "</table></div><p class=\"soft\">The next provider is tried only when nothing was charged.</p></section>";
    }

    private String messages() {
        StringBuilder lines = new StringBuilder();
        List<IsoTrace.Line> all = isoTrace.lines();
        for (int i = all.size() - 1; i >= Math.max(0, all.size() - 6); i--) {
            IsoTrace.Line l = all.get(i);
            lines.append("<p class=\"iso\">").append(CLOCK.format(l.at())).append(l.sent() ? " sent " : " received ")
                    .append(escape(l.text())).append("</p>");
        }
        return "<section class=\"card\"><h2>ISO 8583 messages</h2>"
                + (all.isEmpty() ? "<p class=\"soft\">None yet. They appear when a payment uses the card host.</p>" : lines)
                + "</section>";
    }

    private String audit() {
        StringBuilder rows = new StringBuilder();
        for (EventLog.Entry e : log.latest(8)) {
            rows.append("<tr><td>").append(CLOCK.format(Instant.ofEpochMilli(e.at()))).append("</td><td>").append(escape(e.type()))
                    .append("</td><td><code>").append(escape(e.hash().substring(0, 12))).append("</code></td></tr>");
        }
        return "<section class=\"card\"><h2>Audit log</h2><p class=\"soft\">" + log.size()
                + " events. Each hash includes the one before.</p><div class=\"scroll\"><table><tr><th>Time</th><th>Event</th>"
                + "<th>Hash</th></tr>" + rows + "</table></div></section>";
    }

    // ---- One purchase --------------------------------------------------------------------------------------

    String purchase(Purchase p, String alert) {
        Purchase.Request r = p.request();
        Purchase.Payment payment = p.payment();
        StringBuilder html = new StringBuilder("<h1>").append(escape(p.title())).append("</h1>");
        html.append("<div class=\"card\"><dl>");
        row(html, "Status", label(p.status()), "");
        if (!p.code().isEmpty()) {
            row(html, "Response code", p.code(), "");
        }
        row(html, "Shop", merchantName(p.merchantId()), "");
        row(html, "Price when proposed", Money.format(r.priceSeen(), p.currency()), "");
        row(html, "Maximum price", Money.format(p.maxAmount(), p.currency()), "max");
        if (p.status().countsAsSpent()) {
            row(html, p.status() == Status.PAID ? "Paid" : "Amount", Money.format(payment.amount(), p.currency()), "max");
            row(html, "Provider", payment.route(), "");
            row(html, "Approved", payment.attended() ? "By you, just before" : "In advance, within your limits", "");
        }
        if (p.mandate() != null) {
            row(html, "Signed by", p.proof() == null ? "The Guard, after your code" : "Your passkey", "");
        }
        if (p.status() == Status.PENDING_APPROVAL) {
            row(html, "Approval valid for", r.validHours() + (r.validHours() == 1 ? " hour" : " hours"), "");
        }
        if (p.status().isOpen()) {
            row(html, p.status() == Status.PENDING_APPROVAL ? "Answer before" : "Valid until",
                    TIME.format(p.expiresAt()), "");
        }
        if (p.status() == Status.PAID) {
            row(html, "Payment", payment.reference(), "");
            if (payment.orderId() != null) {
                html.append("<dt>Order</dt><dd>").append(withLink(payment.orderId())).append("</dd>");
            }
        }
        html.append("</dl>");
        if (!p.note().isEmpty()) {
            html.append("<p>").append(escape(p.note())).append("</p>");
        }
        html.append("</div>");
        if (!r.agentReason().isEmpty()) {
            html.append("<div class=\"card\"><p class=\"soft\">Written by the agent (").append(escape(r.agentId()))
                    .append("), not checked</p><div>").append(escape(r.agentReason())).append("</div></div>");
        }
        html.append(actions(p, alert)).append(checks(p)).append("<p><a href=\"/\">Dashboard</a></p>");
        return layout(p.title(), "", "", html.toString());
    }

    /** Escapes the text, and makes an https address at its end clickable. */
    private static String withLink(String text) {
        int start = text.indexOf("https://");
        if (start < 0 || text.indexOf(' ', start) >= 0) {
            return escape(text);
        }
        String link = escape(text.substring(start));
        return escape(text.substring(0, start)) + "<a rel=\"noreferrer\" href=\"" + link + "\">" + link + "</a>";
    }

    private static String checks(Purchase p) {
        if (p.checks().isEmpty()) {
            return "";
        }
        StringBuilder rows = new StringBuilder();
        for (Check c : p.checks()) {
            rows.append("<tr><td>").append(escape(c.rule())).append("<div class=\"soft\">")
                    .append(c.layer().name().toLowerCase(Locale.ROOT)).append("</div></td><td class=\"")
                    .append(c.passed() ? "good\">Pass" : "bad\">Fail " + escape(c.code().iso)).append("</td><td>")
                    .append(escape(c.detail())).append("</td></tr>");
        }
        return "<section class=\"card\"><h2>Latest checks</h2><div class=\"scroll\"><table><tr><th>Rule</th><th>Result</th>"
                + "<th>Detail</th></tr>" + rows + "</table></div></section>";
    }

    private String actions(Purchase p, String alert) {
        boolean passkey = service.passkey().isPresent();
        String buttons = switch (p.status()) {
            case PENDING_APPROVAL -> button(p, "approve", "Approve", "") + button(p, "reject", "Reject", "no");
            case CONFIRMATION_REQUIRED -> button(p, "retry", "Pay now", "") + button(p, "reject", "Cancel", "no");
            case APPROVED, WAITING -> button(p, "retry", "Check price now", "") + button(p, "reject", "Cancel", "no");
            case PAYMENT_UNKNOWN -> button(p, "retry", "Check payment again", "");
            case PAID -> p.payment().orderId() == null ? button(p, "retry", "Send the order again", "") : "";
            default -> "";
        };
        String warning = alert.isEmpty() ? "" : "<p class=\"alert\" role=\"alert\">" + escape(alert) + "</p>";
        if (buttons.isEmpty()) {
            return warning;
        }
        String help = p.status() == Status.PENDING_APPROVAL
                ? "<p class=\"soft\">If the price is at or below the maximum, approving pays straight away. Otherwise the "
                        + "Guard keeps watching the price and buys within your limits.</p>" : "";
        if (passkey) {
            return "<form class=\"card\" method=\"post\">" + warning + PASSKEY_ALERT
                    + (p.status() == Status.PENDING_APPROVAL ? "<p>Your passkey will sign <strong>this product, this shop, "
                            + "this maximum and this duration</strong>. Changing any of them breaks the signature.</p>" : "")
                    + help + "<div class=\"row\">" + buttons + "</div></form>";
        }
        return "<form class=\"card\" method=\"post\">" + warning
                + "<label for=\"code\">Approval code</label>"
                + "<input id=\"code\" name=\"code\" type=\"password\" autocomplete=\"off\" required>"
                + "<p class=\"soft\">Shown in the Guard's console. Never give it to the agent.</p>" + help
                + "<div class=\"row\">" + buttons + "</div></form>";
    }

    private String button(Purchase p, String action, String text, String style) {
        if (service.passkey().isPresent() && !action.equals("reject")) {
            return "<button type=\"button\" class=\"" + style + "\" data-base=\"/purchases/" + escape(p.id())
                    + "\" data-passkey=\"" + action + "\">" + text + " with your passkey</button>";
        }
        return "<button class=\"" + style + "\" formaction=\"/purchases/" + escape(p.id()) + "/" + action + "\">" + text
                + "</button>";
    }

    // ---- Passkey -------------------------------------------------------------------------------------------

    String passkey(String alert) {
        String warning = alert.isEmpty() ? "" : "<p class=\"alert\" role=\"alert\">" + escape(alert) + "</p>";
        String body = service.passkey().isPresent()
                ? "<h1>Your passkey is ready</h1><div class=\"card\"><p>From now on, only your passkey can approve a payment "
                        + "or unfreeze the agent. The code in the Guard's window no longer does.</p>"
                        + "<p class=\"soft\">Lost it? Restart the Guard with GUARD_RESET_PASSKEY=1. Purchases that it approved "
                        + "and that are not paid yet will be refused.</p></div>"
                : "<h1>Approve with a passkey</h1><form class=\"card\" id=\"register\" method=\"post\">" + warning + PASSKEY_ALERT
                        + "<p>Use Windows Hello, Touch ID or a security key. Your fingerprint, face or PIN stays on your device. "
                        + "The Guard only receives a public key.</p><label for=\"code\">Approval code, one last time</label>"
                        + "<input id=\"code\" name=\"code\" type=\"password\" autocomplete=\"off\" required>"
                        + "<p class=\"soft\">Shown in the Guard's console. Never give it to the agent.</p>"
                        + "<div class=\"row\"><button>Create my passkey</button></div></form>";
        return layout("Passkey", "", "", body + "<p><a href=\"/\">Dashboard</a></p>");
    }

    // ---- Shared --------------------------------------------------------------------------------------------

    private String merchantName(String id) {
        return service.merchants().stream().filter(m -> m.id().equals(id)).map(Merchant::name).findFirst().orElse(id);
    }

    private static String status(Purchase p) {
        String style = switch (p.status()) {
            case PAID -> "good";
            case PAYMENT_FAILED, DECLINED, PAYMENT_UNKNOWN -> "bad";
            case PENDING_APPROVAL, CONFIRMATION_REQUIRED, WAITING -> "wait";
            default -> "";
        };
        return "<span class=\"" + style + "\">" + label(p.status()) + "</span>";
    }

    private static String label(Status status) {
        return switch (status) {
            case PENDING_APPROVAL -> "Waiting for you";
            case APPROVED -> "Approved";
            case WAITING -> "Approved, watching the price";
            case CONFIRMATION_REQUIRED -> "Needs you again";
            case PAYING -> "Payment in progress";
            case PAYMENT_UNKNOWN -> "Payment not confirmed";
            case PAID -> "Paid";
            case PAYMENT_FAILED -> "Payment refused";
            case DECLINED -> "Refused by the Guard";
            case REJECTED -> "Rejected by you";
            case WITHDRAWN -> "Taken back by the agent";
            case EXPIRED -> "Expired";
        };
    }

    private static String money(long amount, Purchase p) {
        return escape(Money.format(amount, p.currency()));
    }

    private static void row(StringBuilder html, String name, String value, String style) {
        html.append("<dt>").append(name).append("</dt><dd class=\"").append(style).append("\">")
                .append(escape(value)).append("</dd>");
    }

    private static String layout(String title, String head, String style, String body) {
        return "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" + head + "<title>" + escape(title)
                + " · Payment Guard</title><style>" + STYLE + "</style><script src=\"/passkey.js\" defer></script></head><body><main class=\"" + style + "\">" + body
                + "</main></body></html>";
    }

    static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
