package io.github.ohyusu.longo.durable.protocol;

import java.util.UUID;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.util.Map;
import java.util.Objects;

/**
 * Compact process state; conversation and observations live in immutable evidence.
 */
public record DurableAgentContinuation(String runId, String frameRef, String route, EffectRecoveryPlan recoveryPlan,
        Map<String, String> interaction) {
    /**
     * Validates a compact checkpoint without loading its referenced evidence.
     *
     * @param runId UUID identity of the Agent Run owning the frame
     * @param frameRef content digest of the immutable full frame
     * @param route exact name of the next {@link Route}
     * @param recoveryPlan recovery contract for the routed Process effect
     * @param interaction bounded Wait description facts; nonempty exactly for approval or question routes
     * @throws IllegalArgumentException if an identity, route, or interaction budget is invalid
     * @throws NullPointerException if a required value or interaction entry is null
     */
    public DurableAgentContinuation {
        UUID.fromString(Objects.requireNonNull(runId, "runId"));
        frameRef = EvidenceDigests.require(frameRef);
        route = Objects.requireNonNull(route, "route");
        Route.valueOf(route);
        recoveryPlan = Objects.requireNonNull(recoveryPlan, "recoveryPlan");
        interaction = Map.copyOf(interaction);
        if (interaction.size() > 8
                || interaction
                    .entrySet()
                    .stream()
                    .anyMatch(entry -> entry.getKey().length() > 64 || entry.getValue().length() > 512)) {
            throw new IllegalArgumentException("Interaction summary exceeds its process-state budget");
        }
        if ((route.equals(Route.APPROVAL.name()) || route.equals(Route.QUESTION.name())) != !interaction.isEmpty()) {
            throw new IllegalArgumentException("Only an interaction continuation may carry interaction facts");
        }
    }

    /**
     * Creates the same checkpoint using the closed route type.
     *
     * @param runId UUID identity of the Agent Run owning the frame
     * @param frameRef content digest of the immutable full frame
     * @param route next Process action or interaction Wait
     * @param recoveryPlan recovery contract for the routed Process effect
     * @param interaction bounded facts for the pending interaction, or an empty map for other routes
     * @throws IllegalArgumentException if the checkpoint facts violate the canonical constructor's bounds
     * @throws NullPointerException if a required value or interaction entry is null
     */
    public DurableAgentContinuation(String runId, String frameRef, Route route, EffectRecoveryPlan recoveryPlan,
            Map<String, String> interaction) {
        this(runId, frameRef, route.name(), recoveryPlan, interaction);
    }

    /**
     * @return whether the causal Run is at the terminal route, independently of business success
     */
    public boolean done() {
        return route.equals(Route.DONE.name());
    }

    /**
     * @return whether the next route is the exact-call approval Wait
     */
    public boolean approval() {
        return route.equals(Route.APPROVAL.name());
    }

    /**
     * @return whether the next route is the user-question Wait
     */
    public boolean question() {
        return route.equals(Route.QUESTION.name());
    }

    @Override
    public String toString() {
        return "DurableAgentContinuation[runId=" + runId + ", route=" + route + ", frameRef=" + frameRef + "]";
    }

    /**
     * Closed destinations in the bundled causal Process; a route does not itself authorize dispatch.
     */
    public enum Route {
        /** Prepare and materialize the next model Step. */
        STEP,
        /** Invoke the model provider for the admitted Step. */
        PROVIDER,
        /** Evaluate admission for the prepared Tool batch before dispatch. */
        ADMISSION,
        /** Suspend for approval of the exact frozen Tool call. */
        APPROVAL,
        /** Suspend for an answer to the exact frozen question. */
        QUESTION,
        /** Execute or reconcile the current admitted Tool call. */
        TOOL,
        /** Evaluate the finalization candidate before accepting it as the Run result. */
        FINALIZATION,
        /** Finish with the terminal Run frame and project its Session facts. */
        DONE
    }
}
