package io.github.ohyusu.longo.durable.protocol;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Persisted per-Run Interaction budget and exact preparations for the current Step.
 * Both fields must be present in retained evidence; an unused budget is an explicit zero.
 */
public record DurableAgentInteractions(@JsonProperty(required = true) int createdCount,
        @JsonProperty(required = true) Map<String, String> preparedCalls) {
    /** Maximum number of interaction reservations across one Run, including earlier Steps. */
    public static final int LIMIT = 8;

    /**
     * Freezes the current Step's preparations while retaining the Run-wide reservation count.
     *
     * @param createdCount interaction slots already reserved across this Run
     * @param preparedCalls current Step's exact Tool-call identities mapped to frozen preparation digests
     * @throws IllegalArgumentException if the count, preparation count, call identity or digest is invalid
     * @throws NullPointerException if the map or one of its entries is null
     */
    public DurableAgentInteractions {
        if (createdCount < 0 || createdCount > LIMIT) {
            throw new IllegalArgumentException("Interaction count must be between zero and eight");
        }
        preparedCalls = Map.copyOf(Objects.requireNonNull(preparedCalls, "preparedCalls"));
        if (preparedCalls.size() > createdCount) {
            throw new IllegalArgumentException("Prepared calls exceed the reserved Interaction count");
        }
        preparedCalls.forEach((call, ref) -> {
            if (call.isBlank() || call.length() > 512) {
                throw new IllegalArgumentException("Invalid prepared Tool call identity");
            }
            WireScalars.digest(ref, "preparedCallRef");
        });
    }

    /**
     * Reserves a slot before creating an interaction; this method does not create a Wait.
     *
     * @return a new snapshot with one additional reservation and the same preparations
     * @throws IllegalStateException if the Run has already reserved all interaction slots
     */
    public DurableAgentInteractions reserve() {
        if (createdCount == LIMIT) {
            throw new IllegalStateException("Per-Turn Interaction limit reached before Wait creation");
        }
        return new DurableAgentInteractions(createdCount + 1, preparedCalls);
    }

    /**
     * Retains the frozen preparation for one Tool occurrence, accepting an identical repeat.
     *
     * @param callId exact Tool-call identity in the current Step
     * @param ref content digest of its frozen preparation
     * @return a new snapshot retaining the binding without consuming another interaction slot
     * @throws IllegalStateException if this call is already bound to a different preparation
     * @throws IllegalArgumentException if the identity or digest is invalid, or preparations exceed reservations
     * @throws NullPointerException if the call identity or digest is null
     */
    public DurableAgentInteractions prepared(String callId, String ref) {
        var next = new LinkedHashMap<>(preparedCalls);
        String prior = next.putIfAbsent(callId, WireScalars.digest(ref, "preparedCallRef"));
        if (prior != null && !prior.equals(ref)) {
            throw new IllegalStateException("A frozen Tool preparation cannot be replaced");
        }
        return new DurableAgentInteractions(createdCount, next);
    }

    /**
     * @return a snapshot with no current-Step preparations and the unchanged Run-wide reservation count
     */
    public DurableAgentInteractions nextStep() {
        return new DurableAgentInteractions(createdCount, Map.of());
    }
}
