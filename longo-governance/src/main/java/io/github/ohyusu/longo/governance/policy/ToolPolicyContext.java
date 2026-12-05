package io.github.ohyusu.longo.governance.policy;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable context for policy evaluation of a tool proposal. Exact arguments
 * and request metadata can contain sensitive material; the Host owns disclosure
 * and must not treat this value as a payload-free diagnostic projection.
 */
public record ToolPolicyContext(AgentId agentId, String agentVersion, RunId runId, TurnId turnId, ToolCall call,
        ToolSpec tool, EffectKind effectKind, Duration timeout, Set<String> grantedCapabilities,
        Map<String, String> requestMetadata) {
    /**
     * Snapshots all authority-relevant facts used by a tool policy decision.
     *
     * @param agentId configured agent identity
     * @param agentVersion configured agent semantic version
     * @param runId owning run identity
     * @param turnId provider turn that proposed the call
     * @param call exact provider proposal
     * @param tool provider-facing declaration
     * @param effectKind exact causal mutation classification
     * @param timeout cooperative attempt timeout
     * @param grantedCapabilities capabilities granted for this run
     * @param requestMetadata bounded host request metadata
     */
    public ToolPolicyContext {
        agentId = Objects.requireNonNull(agentId, "agentId");
        agentVersion = ApiValues.requireText(agentVersion, "agentVersion", 128);
        runId = Objects.requireNonNull(runId, "runId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        call = Objects.requireNonNull(call, "call");
        tool = Objects.requireNonNull(tool, "tool");
        effectKind = Objects.requireNonNull(effectKind, "effectKind");
        timeout = Objects.requireNonNull(timeout, "timeout");
        if (timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        grantedCapabilities = ApiValues.immutableSet(grantedCapabilities, "grantedCapabilities");
        requestMetadata = ApiValues.immutableMap(requestMetadata, "requestMetadata");
    }
}
