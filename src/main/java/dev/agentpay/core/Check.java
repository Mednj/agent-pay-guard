package dev.agentpay.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** One rule and its outcome. A decision is a list of these, kept in the audit log to explain every yes and no. */
public record Check(Layer layer, String rule, boolean passed, String detail, Decline.Code code) {
    public enum Layer { MANDATE, AUTHORIZATION, UNATTENDED, SWITCH }

    static Check of(Layer layer, String rule, boolean passed, String detail, Decline.Code code) {
        return new Check(layer, rule, passed, detail, code);
    }

    static Optional<Check> firstFailure(List<Check> checks) {
        return checks.stream().filter(c -> !c.passed()).findFirst();
    }

    Decline decline() {
        return new Decline(code, detail);
    }

    static void write(List<Check> checks, ArrayNode target) {
        for (Check c : checks) {
            target.addObject().put("layer", c.layer.name()).put("rule", c.rule).put("ok", c.passed)
                    .put("detail", c.detail).put("code", c.code.name());
        }
    }

    static List<Check> read(JsonNode array) {
        List<Check> checks = new ArrayList<>();
        for (JsonNode n : array) {
            checks.add(new Check(Layer.valueOf(Json.text(n, "layer")), Json.text(n, "rule"),
                    n.path("ok").asBoolean(), n.path("detail").asText(""), Decline.Code.valueOf(Json.text(n, "code"))));
        }
        return List.copyOf(checks);
    }
}
