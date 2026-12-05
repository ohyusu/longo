package io.github.ohyusu.longo.durable.binding;

import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.util.Objects;

/**
 * Canonical identities persisted by the durable deployment and control protocol.
 */
public final class DurableBindingIdentities {
    private DurableBindingIdentities() {
    }

    /**
     * Computes an exact lowercase SHA-256 identity.
     *
     * @param value value to identify
     * @return lowercase SHA-256 identity
     */
    public static String digest(String value) {
        return ExactTextDigests.sha256(value);
    }

    static void append(StringBuilder output, String name, String value) {
        output
            .append(name.length())
            .append(':')
            .append(name)
            .append('=')
            .append(value.length())
            .append(':')
            .append(value)
            .append('\n');
    }

    /**
     * @param tool immutable Tool definition
     * @return canonical Tool contract identity
     */
    public static String toolContract(Tool tool) {
        return AgentDefinitionDigests.tool(tool);
    }

    /**
     * @param agent immutable Agent definition
     * @return canonical Agent contract identity
     */
    public static String agentContract(Agent agent) {
        return AgentDefinitionDigests.agent(agent);
    }

    /**
     * @param plan durable effect recovery plan
     * @return canonical recovery-policy identity
     */
    public static String recoveryContract(EffectRecoveryPlan plan) {
        StringBuilder value = new StringBuilder("compileflow-durable-effect-recovery\n");
        append(value, "mode", plan.mode().name());
        append(value, "maxAttempts", Integer.toString(plan.maxAttempts()));
        append(value, "maxReconcileAttempts", Integer.toString(plan.maxReconcileAttempts()));
        append(value, "recoveryDelay", Objects.toString(plan.recoveryDelay(), ""));
        append(value, "maxRecoveryDuration", Objects.toString(plan.maxRecoveryDuration(), ""));
        return digest(value.toString());
    }

    /**
     * Validates a lowercase SHA-256 identity.
     *
     * @param value candidate identity
     * @param name field name used in validation failures
     * @return validated identity
     */
    public static String requireDigest(String value, String name) {
        if (value == null || !value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(name + " must be a lowercase SHA-256 value");
        }
        return value;
    }
}
