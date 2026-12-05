package io.github.ohyusu.longo.durable.protocol;

import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.core.causal.AgentLoopState;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Versioned, engine-neutral representation of the deterministic Agent loop.
 * Derived transcript identities are reconstructed and validated on decode.
 * Provider-reported token or cost usage may exceed its limit in terminal
 * evidence, while reservations and output characters remain bounded.
 * The schema marker is persisted evidence: a mismatch fails closed. Artifact
 * retention and format changes are deployment concerns; this codec never
 * guesses an in-place conversion.
 */
public final class DurableAgentStateCodec {
    /**
     * Current portable reducer-state schema.
     */
    public static final int SCHEMA_VERSION = 1;
    private static final Set<String> FIELDS =
            Set.of("schemaVersion", "messages", "usage", "providerTurns", "toolCalls", "outputCharacters", "phase");

    private DurableAgentStateCodec() {
    }

    /**
     * Encodes one immutable reducer state using only portable value types.
     *
     * @param state exact causal reducer state
     * @return closed portable map
     */
    public static Map<String, Object> encode(AgentLoopState state) {
        AgentLoopState value = Objects.requireNonNull(state, "state");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("schemaVersion", SCHEMA_VERSION);
        result.put("messages", AgentObservationCodec.encodeMessages(value.messages()));
        result.put("usage", AgentObservationCodec.encodeUsage(value.usage()));
        result.put("providerTurns", value.providerTurns());
        result.put("toolCalls", value.toolCalls());
        result.put("outputCharacters", value.outputCharacters());
        result.put("phase", value.phase().name());
        return Map.copyOf(result);
    }

    /**
     * Decodes and fully validates one portable reducer state.
     *
     * @param encoded closed portable state map
     * @param budget exact invocation limits used to validate restoration
     * @return restored immutable causal reducer state
     */
    public static AgentLoopState decode(Map<String, Object> encoded, RunLimits budget) {
        Map<String, Object> value =
                AgentObservationCodec.exactMap(Objects.requireNonNull(encoded, "encoded"), FIELDS, "agentState");
        int version = AgentObservationCodec.intValue(value.get("schemaVersion"), "schemaVersion");
        if (version != SCHEMA_VERSION) {
            throw new IllegalArgumentException("Unsupported Agent state schema version: " + version);
        }
        AgentLoopState state = AgentLoopState.restore(AgentObservationCodec.decodeMessages(value.get("messages")),
                AgentObservationCodec.decodeUsage(value.get("usage")),
                AgentObservationCodec.intValue(value.get("providerTurns"), "providerTurns"),
                AgentObservationCodec.intValue(value.get("toolCalls"), "toolCalls"),
                AgentObservationCodec.longValue(value.get("outputCharacters"), "outputCharacters"),
                phase(AgentObservationCodec.text(value, "phase")));
        state.enforceRestorableBudget(Objects.requireNonNull(budget, "budget"));
        return state;
    }

    private static AgentLoopState.Phase phase(String value) {
        try {
            return AgentLoopState.Phase.valueOf(value);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Unsupported Agent loop phase: " + value, invalid);
        }
    }
}
