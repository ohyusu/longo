package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.appserver.protocol.AppProtocolValues;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Product-owned, restart-safe receipt for one exact Governance decision.
 */
public record CodeApprovalReceipt(String sessionId, RunId runId, TurnId turnId, String toolCallId, String approvalId,
        String toolName, String argumentsSha256, EffectKind effectKind, String policy, Instant requestExpiresAt,
        Outcome outcome, String actor, String reason, Instant decidedAt, Scope scope, boolean automatic,
        String grantScopeId, String grantKind) {
    /**
     * Closed receipt outcome independent of a concrete Governance provider.
     */
    public enum Outcome {
        APPROVED,
        REJECTED
    }

    /**
     * User-facing lifetime selected for the exact decision.
     */
    public enum Scope {
        ONCE,
        SESSION,
        PROJECT
    }

    /**
     * Validates causal identity, safe display facts, and reusable-scope proof.
     */
    public CodeApprovalReceipt {
        sessionId = ApiValues.requireContent(sessionId, "sessionId", 160);
        runId = Objects.requireNonNull(runId, "runId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        if (!ToolCallId.of(toolCallId).value().equals(toolCallId)) {
            throw new IllegalArgumentException("toolCallId must already be normalized");
        }
        approvalId = displayText(approvalId, "approvalId", 160, false);
        toolName = displayText(toolName, "toolName", 128, false);
        argumentsSha256 = displayText(argumentsSha256, "argumentsSha256", 64, false);
        if (!argumentsSha256.matches("[a-f0-9]{64}")) {
            throw new IllegalArgumentException("argumentsSha256 must be a lowercase SHA-256");
        }
        effectKind = Objects.requireNonNull(effectKind, "effectKind");
        policy = displayText(policy, "policy", 256, false);
        requestExpiresAt = Objects.requireNonNull(requestExpiresAt, "requestExpiresAt");
        outcome = Objects.requireNonNull(outcome, "outcome");
        actor = displayText(actor, "actor", 160, false);
        reason = AppProtocolValues.requireApprovalReason(reason);
        decidedAt = Objects.requireNonNull(decidedAt, "decidedAt");
        scope = Objects.requireNonNull(scope, "scope");
        grantScopeId = displayText(grantScopeId, "grantScopeId", 64, true);
        grantKind = displayText(grantKind, "grantKind", 64, true);
        if (outcome == Outcome.REJECTED && scope != Scope.ONCE) {
            throw new IllegalArgumentException("A rejected receipt must use ONCE scope");
        }
        boolean reusable = outcome == Outcome.APPROVED && scope != Scope.ONCE;
        if (reusable != (!grantScopeId.isEmpty() && !grantKind.isEmpty())
                || !grantScopeId.isEmpty() && !grantScopeId.matches("grant_[a-f0-9]{32}")
                || !grantKind.isEmpty() && !grantKind.equals("TOOL") && !grantKind.equals("EXACT_CALL")) {
            throw new IllegalArgumentException("Reusable receipt scope requires one valid grant identity");
        }
    }

    /**
     * Exact bounded JSON facts shared by live events and cold evidence.
     */
    public Map<String, Object> data() {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("sessionId", sessionId);
        value.put("runId", runId.value());
        value.put("turnId", turnId.value());
        value.put("toolCallId", toolCallId);
        value.put("approvalId", approvalId);
        value.put("toolName", toolName);
        value.put("argumentsSha256", argumentsSha256);
        value.put("effectKind", effectKind.name());
        value.put("policy", policy);
        value.put("requestExpiresAt", requestExpiresAt.toString());
        value.put("outcome", outcome.name());
        value.put("actor", actor);
        value.put("reason", reason);
        value.put("decidedAt", decidedAt.toString());
        value.put("scope", scope.name());
        value.put("automatic", automatic);
        value.put("grantScopeId", grantScopeId);
        value.put("grantKind", grantKind);
        return Map.copyOf(value);
    }

    private static String displayText(String value, String name, int maximum, boolean emptyAllowed) {
        String text = Objects.requireNonNull(value, name);
        if ((!emptyAllowed && text.isEmpty()) || text.length() > maximum) {
            throw new IllegalArgumentException(name + " must be bounded display text");
        }
        for (int offset = 0; offset < text.length(); ) {
            int codePoint = text.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if ((codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)
                    || Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT) {
                throw new IllegalArgumentException(name + " contains an unsafe display character");
            }
        }
        return text;
    }
}
