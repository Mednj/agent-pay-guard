package dev.agentpay.web;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.agentpay.core.Decline;
import dev.agentpay.core.Json;
import dev.agentpay.core.Merchant;
import dev.agentpay.core.Purchase;
import dev.agentpay.core.PurchaseService;
import dev.agentpay.web.Http.Request;
import dev.agentpay.web.Http.Response;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Two separate doors. /agent/* needs the agent's token and can only propose and read. /purchases/* is for the
 * human: every action needs the approval code, which the agent never receives.
 */
public final class GuardApi implements Http.Handler {
    private final PurchaseService service;
    private final ApprovalCode approvalCode;
    private final byte[] expectedAuthorization;
    private final String publicUrl;
    private final Pages pages;

    public GuardApi(PurchaseService service, ApprovalCode approvalCode, String agentToken, String publicUrl,
            Map<String, String> merchantNames) {
        this.service = service;
        this.approvalCode = approvalCode;
        this.expectedAuthorization = ("Bearer " + agentToken).getBytes(StandardCharsets.UTF_8);
        this.publicUrl = publicUrl;
        this.pages = new Pages(merchantNames);
    }

    @Override
    public Response handle(Request request) {
        String path = request.path();
        if (path.equals("/health")) {
            return Response.json(200, Json.object().put("status", "ok"));
        }
        if (path.startsWith("/agent/")) {
            return isAgent(request) ? agent(request) : Response.error(401, "Agent token required");
        }
        return human(request);
    }

    // ---- Agent ---------------------------------------------------------------------------------------------

    private boolean isAgent(Request request) {
        return request.authorization() != null && MessageDigest.isEqual(
                expectedAuthorization, request.authorization().getBytes(StandardCharsets.UTF_8));
    }

    private Response agent(Request request) {
        String route = request.method() + " " + request.path();
        if (route.equals("POST /agent/proposals")) {
            return propose(Json.readObject(request.body()));
        }
        if (route.equals("GET /agent/purchases")) {
            ObjectNode body = Json.object();
            ArrayNode items = body.putArray("purchases");
            List<Purchase> all = service.list();
            all.subList(Math.max(0, all.size() - 20), all.size()).forEach(p -> items.add(describe(p)));
            return Response.json(200, body);
        }
        if (route.startsWith("GET /agent/purchases/")) {
            return service.find(request.path().substring("/agent/purchases/".length()))
                    .map(p -> Response.json(200, describe(p)))
                    .orElseGet(() -> Response.error(404, "Unknown purchase"));
        }
        return Response.error(404, "Not found");
    }

    private Response propose(ObjectNode body) {
        PurchaseService.Proposal proposal;
        try {
            proposal = service.propose(Json.text(body, "merchant"), Json.text(body, "sku"),
                    Json.wholeNumber(body, "max_amount_cents"), Json.wholeNumber(body, "valid_hours"),
                    body.path("reason").asText(""));
        } catch (Merchant.UnavailableException e) {
            return Response.error(502, e.getMessage());
        }
        ObjectNode answer = proposal.purchase() == null ? Json.object() : describe(proposal.purchase());
        Optional<Decline> decline = proposal.decline();
        decline.ifPresent(d -> answer.putObject("refused")
                .put("code", d.code().iso).put("reason", d.message()));
        return Response.json(decline.isPresent() ? 422 : 200, answer);
    }

    private ObjectNode describe(Purchase p) {
        ObjectNode node = Json.object()
                .put("id", p.id())
                .put("status", p.status().name())
                .put("product", p.title())
                .put("max_amount_cents", p.maxAmount())
                .put("currency", p.currency())
                .put("expires_at", p.expiresAt().toString());
        if (!p.note().isEmpty()) {
            node.put("note", p.note());
        }
        if (p.status() == Purchase.Status.PENDING_APPROVAL) {
            node.put("approval_url", publicUrl + "/purchases/" + p.id());
        }
        if (p.status() == Purchase.Status.PAID) {
            node.put("paid_amount_cents", p.amount()).put("order", p.orderId());
        }
        return node;
    }

    // ---- Human ---------------------------------------------------------------------------------------------

    private Response human(Request request) {
        String[] parts = request.path().split("/");
        boolean get = request.method().equals("GET");
        if (get && parts.length == 0) {
            return Response.html(200, pages.list(service.list()));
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

    private Response act(String id, String action, String code) {
        switch (approvalCode.check(code)) {
            case WRONG:
                return page(403, id, "Wrong approval code. Nothing was done.");
            case LOCKED:
                return page(429, id, "Too many wrong codes. Wait one minute.");
            default:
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

    private Response page(int status, String id, String alert) {
        return service.find(id)
                .map(p -> Response.html(status, pages.purchase(p, alert)))
                .orElseGet(() -> Response.html(404, pages.message("Unknown purchase")));
    }
}
