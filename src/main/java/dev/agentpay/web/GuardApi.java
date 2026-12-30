package dev.agentpay.web;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.agentpay.core.Decline;
import dev.agentpay.core.Json;
import dev.agentpay.core.Merchant;
import dev.agentpay.core.Policy;
import dev.agentpay.core.Purchase;
import dev.agentpay.core.PurchaseService;
import dev.agentpay.web.Http.Request;
import dev.agentpay.web.Http.Response;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Two separate doors. /agent/* needs the agent's signature and can only propose, withdraw and read. Everything that
 * approves, pays or unblocks needs the approval code, which the agent never receives.
 */
public final class GuardApi implements Http.Handler {
    private final PurchaseService service;
    private final ApprovalCode approvalCode;
    private final AgentAuth agentAuth;
    private final Map<String, String> shopUrls;
    private final Set<String> hosts;
    private final String publicUrl;
    private final Pages pages;

    public GuardApi(PurchaseService service, ApprovalCode approvalCode, AgentAuth agentAuth, Pages pages,
            Map<String, String> shopUrls, int port) {
        this.service = service;
        this.approvalCode = approvalCode;
        this.agentAuth = agentAuth;
        this.shopUrls = shopUrls;
        this.hosts = Set.of("127.0.0.1:" + port, "localhost:" + port);
        this.publicUrl = "http://127.0.0.1:" + port;
        this.pages = pages;
    }

    @Override
    public Response handle(Request request) {
        if (request.header("Host") == null || !hosts.contains(request.header("Host"))) {
            // Stops a hostile website from reaching the Guard under its own domain name (DNS rebinding).
            return Response.error(421, "Unknown host");
        }
        if (request.path().equals("/health")) {
            return Response.json(200, Json.object().put("status", "ok"));
        }
        if (request.path().startsWith("/agent/")) {
            try {
                return agent(request, agentAuth.verify(request));
            } catch (AgentAuth.RefusedException e) {
                return Response.error(401, e.getMessage());
            }
        }
        return human(request);
    }

    // ---- Agent ---------------------------------------------------------------------------------------------

    private Response agent(Request request, String agentId) {
        String route = request.method() + " " + request.path();
        String[] parts = request.path().split("/");
        switch (route) {
            case "POST /agent/proposals":
                return propose(agentId, Json.readObject(request.body()));
            case "GET /agent/merchants":
                return merchants();
            case "GET /agent/limits":
                return limits();
            case "GET /agent/purchases":
                ObjectNode body = Json.object();
                ArrayNode items = body.putArray("purchases");
                List<Purchase> all = service.list();
                all.subList(Math.max(0, all.size() - 20), all.size()).forEach(p -> items.add(describe(p)));
                return Response.json(200, body);
            default:
        }
        if (route.startsWith("GET /agent/purchases/") && parts.length == 4) {
            return service.find(parts[3]).map(p -> Response.json(200, describe(p)))
                    .orElseGet(() -> Response.error(404, "Unknown purchase"));
        }
        if (route.startsWith("POST /agent/purchases/") && parts.length == 5 && parts[4].equals("withdraw")) {
            try {
                return Response.json(200, describe(service.withdraw(parts[3])));
            } catch (PurchaseService.ConflictException e) {
                return Response.error(409, e.getMessage());
            }
        }
        return Response.error(404, "Not found");
    }

    private Response propose(String agentId, ObjectNode body) {
        PurchaseService.Proposal proposal;
        try {
            proposal = service.propose(agentId, Json.text(body, "merchant"), Json.text(body, "sku"),
                    Json.wholeNumber(body, "max_amount_cents"), Json.wholeNumber(body, "valid_hours"),
                    body.path("reason").asText(""));
        } catch (Merchant.UnavailableException e) {
            return Response.error(502, e.getMessage());
        }
        ObjectNode answer = proposal.purchase() == null ? Json.object() : describe(proposal.purchase());
        Optional<Decline> decline = proposal.decline();
        decline.ifPresent(d -> answer.putObject("refused").put("code", d.code().iso)
                .put("meaning", d.code().meaning).put("reason", d.message()));
        return Response.json(decline.isPresent() ? 422 : 200, answer);
    }

    private Response merchants() {
        ObjectNode body = Json.object();
        ArrayNode items = body.putArray("merchants");
        for (Merchant m : service.merchants()) {
            items.addObject().put("id", m.id()).put("name", m.name()).put("mcc", m.mcc()).put("url", shopUrls.get(m.id()));
        }
        return Response.json(200, body);
    }

    private Response limits() {
        Policy policy = service.policy();
        Policy.Usage usage = service.usage();
        return Response.json(200, Json.object()
                .put("per_purchase_amount_cents", policy.maxPerPurchase())
                .put("left_today_amount_cents", Math.max(0, policy.maxPerDay() - usage.spentLast24Hours()))
                .put("left_30_days_amount_cents", Math.max(0, policy.maxPer30Days() - usage.spentLast30Days()))
                .put("purchases_left_today", Math.max(0, policy.maxPurchasesPerDay() - usage.purchasesLast24Hours()))
                .put("allowed_merchant_categories", String.join(" ", policy.allowedMccs()))
                .put("frozen", service.isFrozen()));
    }

    private ObjectNode describe(Purchase p) {
        ObjectNode node = Json.object()
                .put("id", p.id())
                .put("status", p.status().name())
                .put("product", p.title())
                .put("merchant", p.merchantId())
                .put("max_amount_cents", p.maxAmount())
                .put("currency", p.currency())
                .put("expires_at", p.expiresAt().toString());
        if (!p.note().isEmpty()) {
            node.put("note", p.note());
        }
        if (!p.code().isEmpty()) {
            node.put("response_code", p.code());
        }
        if (p.status() == Purchase.Status.PENDING_APPROVAL || p.status() == Purchase.Status.CONFIRMATION_REQUIRED) {
            node.put("approval_url", publicUrl + "/purchases/" + p.id());
        }
        if (p.status() == Purchase.Status.PAID) {
            node.put("paid_amount_cents", p.payment().amount()).put("order", p.payment().orderId());
        }
        return node;
    }

    // ---- Human ---------------------------------------------------------------------------------------------

    private Response human(Request request) {
        String[] parts = request.path().split("/");
        boolean get = request.method().equals("GET");
        if (get && parts.length == 0) {
            return Response.html(200, pages.dashboard(""));
        }
        if (parts.length == 3 && parts[1].equals("agent-control") && request.method().equals("POST")) {
            return control(parts[2], Http.parseForm(request.body()).get("code"));
        }
        if (parts.length < 3 || !parts[1].equals("purchases")) {
            return Response.html(404, pages.message("Page not found"));
        }
        String id = parts[2];
        if (get && parts.length == 3) {
            return page(200, id, "");
        }
        if (request.method().equals("POST") && parts.length == 4) {
            return act(id, parts[3], Http.parseForm(request.body()).get("code"));
        }
        return Response.html(404, pages.message("Page not found"));
    }

    private Response control(String action, String code) {
        if (!action.equals("freeze") && !action.equals("unfreeze")) {
            return Response.html(404, pages.message("Page not found"));
        }
        // Freezing is the safe direction, so an emergency stop never waits for a code.
        if (action.equals("unfreeze")) {
            String refusal = refusal(approvalCode.check(code));
            if (!refusal.isEmpty()) {
                return Response.html(403, pages.dashboard(refusal));
            }
        }
        service.setFrozen(action.equals("freeze"));
        return Response.redirect("/");
    }

    private Response act(String id, String action, String code) {
        String refusal = refusal(approvalCode.check(code));
        if (!refusal.isEmpty()) {
            return page(403, id, refusal);
        }
        try {
            switch (action) {
                case "approve" -> service.approve(id);
                case "reject" -> service.reject(id);
                case "retry" -> service.retry(id);
                default -> {
                    return Response.html(404, pages.message("Page not found"));
                }
            }
        } catch (PurchaseService.ConflictException e) {
            return page(409, id, e.getMessage());
        }
        return Response.redirect("/purchases/" + id);
    }

    private static String refusal(ApprovalCode.Check check) {
        return switch (check) {
            case OK -> "";
            case WRONG -> "Wrong approval code. Nothing was done.";
            case LOCKED -> "Too many wrong codes. Wait one minute.";
        };
    }

    private Response page(int status, String id, String alert) {
        return service.find(id)
                .map(p -> Response.html(status, pages.purchase(p, alert)))
                .orElseGet(() -> Response.html(404, pages.message("Unknown purchase")));
    }
}
