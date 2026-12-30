package dev.agentpay.web;

import dev.agentpay.core.Money;
import dev.agentpay.core.Purchase;
import dev.agentpay.core.Purchase.Status;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** The human's pages. Every value goes through {@link #escape}: titles and reasons come from outsiders. */
final class Pages {
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.ENGLISH).withZone(ZoneId.systemDefault());
    private static final String STYLE = """
            :root{color-scheme:light dark;--bg:#f6f4f1;--card:#fff;--ink:#1f1b18;--soft:#6b625b;--line:#ddd6cf;
              --main:#8a4b22;--on-main:#fff;--bad:#a3261b}
            @media(prefers-color-scheme:dark){:root{--bg:#141110;--card:#1f1a18;--ink:#f1ebe6;--soft:#b0a49a;
              --line:#3a322d;--main:#d99462;--on-main:#1b120c;--bad:#ff9a8d}}
            *{box-sizing:border-box}
            body{margin:0;background:var(--bg);color:var(--ink);font:16px/1.5 system-ui,sans-serif}
            main{max-width:34rem;margin:0 auto;padding:2rem 1rem}
            h1{font-size:1.5rem;line-height:1.25;margin:0 0 1rem;overflow-wrap:anywhere}
            a{color:var(--main)}
            .card{background:var(--card);border:1px solid var(--line);border-radius:12px;padding:1.25rem;margin:0 0 1rem}
            dl{display:grid;grid-template-columns:auto 1fr;gap:.5rem 1rem;margin:0}
            dt{color:var(--soft)}dd{margin:0;text-align:right;overflow-wrap:anywhere}
            .max{font-size:1.25rem;font-weight:700}
            .soft{color:var(--soft);font-size:.9rem;margin:.25rem 0}
            .alert{color:var(--bad);font-weight:600}
            label{display:block;font-weight:600;margin-bottom:.35rem}
            input{width:100%;font:inherit;padding:.65rem;border:1px solid var(--soft);border-radius:8px;
              background:var(--bg);color:var(--ink)}
            .row{display:flex;gap:.75rem;margin-top:1rem}
            button{flex:1;font:inherit;font-weight:600;padding:.7rem;border-radius:8px;cursor:pointer;
              border:1px solid var(--main);background:var(--main);color:var(--on-main)}
            button.no{background:transparent;color:var(--ink);border-color:var(--soft)}
            ul{list-style:none;margin:0;padding:0}li{padding:.75rem 0;border-top:1px solid var(--line)}
            li:first-child{border:0}
            """;

    private final Map<String, String> merchantNames;

    Pages(Map<String, String> merchantNames) {
        this.merchantNames = merchantNames;
    }

    String message(String text) {
        return layout(text, "<h1>" + escape(text) + "</h1><p><a href=\"/\">All purchases</a></p>");
    }

    String list(List<Purchase> purchases) {
        StringBuilder items = new StringBuilder();
        for (int i = purchases.size() - 1; i >= 0; i--) {
            Purchase p = purchases.get(i);
            items.append("<li><a href=\"/purchases/").append(escape(p.id())).append("\">").append(escape(p.title()))
                    .append("</a><div class=\"soft\">").append(label(p)).append(", maximum ")
                    .append(escape(Money.format(p.maxAmount(), p.currency()))).append("</div></li>");
        }
        String body = purchases.isEmpty() ? "<p>Your agent has not proposed anything yet.</p>" : "<ul>" + items + "</ul>";
        return layout("Purchases", "<h1>Purchases</h1><div class=\"card\">" + body + "</div>");
    }

    String purchase(Purchase p, String alert) {
        StringBuilder html = new StringBuilder("<h1>").append(escape(p.title())).append("</h1>");
        html.append("<div class=\"card\"><dl>");
        row(html, "Status", label(p), "");
        row(html, "Shop", merchantNames.getOrDefault(p.merchantId(), p.merchantId()), "");
        row(html, "Price when proposed", Money.format(p.priceSeen(), p.currency()), "");
        row(html, "Maximum price", Money.format(p.maxAmount(), p.currency()), "max");
        if (p.status().countsAsSpent()) {
            row(html, p.status() == Status.PAID ? "Paid" : "Amount", Money.format(p.amount(), p.currency()), "max");
        }
        if (p.status() == Status.PENDING_APPROVAL) {
            row(html, "Approval valid for", p.validHours() + (p.validHours() == 1 ? " hour" : " hours"), "");
        }
        if (p.status().isOpen()) {
            row(html, p.status() == Status.PENDING_APPROVAL ? "Answer before" : "Valid until",
                    TIME.format(p.expiresAt()), "");
        }
        if (p.paymentReference() != null) {
            row(html, "Payment", p.paymentReference(), "");
        }
        if (p.orderId() != null) {
            row(html, "Order", p.orderId(), "");
        }
        html.append("</dl>");
        if (!p.note().isEmpty()) {
            html.append("<p>").append(escape(p.note())).append("</p>");
        }
        html.append("</div>");
        if (!p.agentReason().isEmpty()) {
            html.append("<div class=\"card\"><p class=\"soft\">Written by the agent, not checked</p><div>")
                    .append(escape(p.agentReason())).append("</div></div>");
        }
        html.append(actions(p, alert)).append("<p><a href=\"/\">All purchases</a></p>");
        return layout(p.title(), html.toString());
    }

    private static String actions(Purchase p, String alert) {
        String buttons = switch (p.status()) {
            case PENDING_APPROVAL -> button(p, "approve", "Approve", "") + button(p, "reject", "Reject", "no");
            case APPROVED, WAITING -> button(p, "retry", "Check price again", "") + button(p, "reject", "Cancel", "no");
            case PAYMENT_UNKNOWN -> button(p, "retry", "Check payment again", "");
            case PAID -> p.orderId() == null ? button(p, "retry", "Send the order again", "") : "";
            default -> "";
        };
        String warning = alert.isEmpty() ? "" : "<p class=\"alert\" role=\"alert\">" + escape(alert) + "</p>";
        if (buttons.isEmpty()) {
            return warning;
        }
        String help = p.status() == Status.PENDING_APPROVAL
                ? "<p class=\"soft\">If the price is at or below the maximum, approving pays straight away.</p>" : "";
        return "<form class=\"card\" method=\"post\">" + warning
                + "<label for=\"code\">Approval code</label>"
                + "<input id=\"code\" name=\"code\" type=\"password\" autocomplete=\"off\" required>"
                + "<p class=\"soft\">Shown in the Guard's console. Never give it to the agent.</p>" + help
                + "<div class=\"row\">" + buttons + "</div></form>";
    }

    private static String button(Purchase p, String action, String text, String style) {
        return "<button class=\"" + style + "\" formaction=\"/purchases/" + escape(p.id()) + "/" + action + "\">" + text + "</button>";
    }

    private static String label(Purchase p) {
        return switch (p.status()) {
            case PENDING_APPROVAL -> "Waiting for you";
            case APPROVED -> "Approved";
            case WAITING -> "Approved, not bought yet";
            case PAYING -> "Payment in progress";
            case PAYMENT_UNKNOWN -> "Payment not confirmed";
            case PAID -> "Paid";
            case PAYMENT_FAILED -> "Payment refused";
            case DECLINED -> "Refused by the Guard";
            case REJECTED -> "Rejected by you";
            case EXPIRED -> "Expired";
        };
    }

    private static void row(StringBuilder html, String name, String value, String style) {
        html.append("<dt>").append(name).append("</dt><dd class=\"").append(style).append("\">")
                .append(escape(value)).append("</dd>");
    }

    private static String layout(String title, String body) {
        return "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>" + escape(title)
                + " · Payment Guard</title><style>" + STYLE + "</style></head><body><main>" + body
                + "</main></body></html>";
    }

    static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }
}
