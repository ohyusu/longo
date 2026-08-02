package com.alibaba.compileflow.agent.durable;

import com.alibaba.compileflow.agent.api.RunBudget;
import com.alibaba.compileflow.agent.api.internal.AgentLoopState;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Versioned, engine-neutral representation of the deterministic Agent loop.
 * Derived transcript identities are reconstructed and validated on decode.
 * Provider-reported token or cost usage may exceed its limit in terminal
 * evidence, while reservations and output characters remain bounded.
 */
public final class DurableAgentStateCodec {

    public static final int SCHEMA_VERSION = 1;

    private static final Set<String> FIELDS = Set.of(
            "schemaVersion",
            "messages",
            "usage",
            "providerTurns",
            "toolCalls",
            "externalWrites",
            "approvalRequests",
            "outputCharacters",
            "phase");

    private DurableAgentStateCodec() {
    }

    /** Encodes one immutable reducer state using only portable value types. */
    public static Map<String, Object> encode(AgentLoopState state) {
        AgentLoopState value = Objects.requireNonNull(state, "state");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("schemaVersion", SCHEMA_VERSION);
        result.put("messages", DurableAgentCodec.encodeMessages(value.messages()));
        result.put("usage", DurableAgentCodec.encodeUsage(value.usage()));
        result.put("providerTurns", value.providerTurns());
        result.put("toolCalls", value.toolCalls());
        result.put("externalWrites", value.externalWrites());
        result.put("approvalRequests", value.approvalRequests());
        result.put("outputCharacters", value.outputCharacters());
        result.put("phase", value.phase().name());
        return Map.copyOf(result);
    }

    /** Decodes and fully validates one portable reducer state. */
    public static AgentLoopState decode(
            Map<String, Object> encoded, RunBudget budget) {
        Map<String, Object> value = DurableAgentCodec.exactMap(
                Objects.requireNonNull(encoded, "encoded"),
                FIELDS,
                "agentState");
        int version = DurableAgentCodec.intValue(
                value.get("schemaVersion"), "schemaVersion");
        if (version != SCHEMA_VERSION) {
            throw new IllegalArgumentException(
                    "Unsupported Agent state schema version: " + version);
        }
        AgentLoopState state = AgentLoopState.restore(
                DurableAgentCodec.decodeMessages(value.get("messages")),
                DurableAgentCodec.decodeUsage(value.get("usage")),
                DurableAgentCodec.intValue(
                        value.get("providerTurns"), "providerTurns"),
                DurableAgentCodec.intValue(
                        value.get("toolCalls"), "toolCalls"),
                DurableAgentCodec.intValue(
                        value.get("externalWrites"), "externalWrites"),
                DurableAgentCodec.intValue(
                        value.get("approvalRequests"), "approvalRequests"),
                DurableAgentCodec.longValue(
                        value.get("outputCharacters"), "outputCharacters"),
                phase(DurableAgentCodec.text(value, "phase")));
        state.enforceRestorableBudget(
                Objects.requireNonNull(budget, "budget"));
        return state;
    }

    private static AgentLoopState.Phase phase(String value) {
        try {
            return AgentLoopState.Phase.valueOf(value);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(
                    "Unsupported Agent loop phase: " + value, invalid);
        }
    }
}
