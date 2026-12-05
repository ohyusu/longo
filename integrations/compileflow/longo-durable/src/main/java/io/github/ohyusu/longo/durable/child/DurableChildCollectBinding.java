package io.github.ohyusu.longo.durable.child;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.effect.DurableToolExecutor;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import java.time.Duration;
import java.util.Objects;

/**
 * First-party declaration for collection through the original CF Wait. Neither Java handler is
 * an execution path: only a registered controller may prepare and accept this occurrence.
 * A matching name, schema or digest does not make an application tool a trusted collect binding.
 * @hidden
 */
public final class DurableChildCollectBinding {
    public static final String NAME = "child_collect";
    public static final String RESOURCE = "cfa-child-delivery";
    private static final String INPUT = "{\"type\":\"object\",\"properties\":{\"workCommand\":{\"type\":\"object\",\"properties\":{\"scope\":{\"type\":\"string\"},\"commandId\":{\"type\":\"string\"}},\"required\":[\"scope\",\"commandId\"],\"additionalProperties\":false},\"goalRevision\":{\"type\":\"string\",\"pattern\":\"^[1-9][0-9]*$\"}},\"required\":[\"workCommand\",\"goalRevision\"],\"additionalProperties\":false}";
    private static final Tool TOOL = Tool.builder(NAME)
            .description("Collect exactly one original required child work and goal revision. The original child Turn must have a complete terminal delivery; an earlier goal cannot satisfy another work item.")
            .inputSchema(INPUT)
            .outputSchema("{\"type\":\"object\",\"properties\":{\"schema\":{\"const\":\"cfa.child-delivery/1\"},\"source\":{\"type\":\"object\"},\"outputText\":{\"type\":\"string\"},\"outputs\":{\"type\":\"array\",\"items\":{\"type\":\"object\"}},\"effects\":{\"type\":\"array\",\"items\":{\"type\":\"object\"}},\"deliveryRef\":{\"type\":\"string\",\"pattern\":\"^sha256:[0-9a-f]{64}$\"},\"workCommand\":{\"type\":\"object\",\"properties\":{\"scope\":{\"type\":\"string\"},\"commandId\":{\"type\":\"string\"}},\"required\":[\"scope\",\"commandId\"],\"additionalProperties\":false},\"goalRevision\":{\"type\":\"string\",\"pattern\":\"^[1-9][0-9]*$\"}},\"required\":[\"schema\",\"source\",\"outputText\",\"outputs\",\"effects\",\"deliveryRef\",\"workCommand\",\"goalRevision\"],\"additionalProperties\":false}")
            .effect(EffectKind.READ_ONLY).timeout(Duration.ofHours(1))
            .handler((invocation, context) -> { throw unavailable(); }).build();
    private static final DurableToolExecutor EXECUTOR = (invocation, attempt) -> { throw unavailable(); };

    private DurableChildCollectBinding() {}

    public static Tool tool() { return TOOL; }

    /** Uses the exact original default Harness provider identity, never a tool-name authority. */
    public static DurableToolBinding create(Agent exactAgent, String implementationDigest) {
        Objects.requireNonNull(exactAgent, "exactAgent");
        long count = exactAgent.tools().stream().filter(value -> value == TOOL).count();
        if (count != 1 || exactAgent.tools().stream().anyMatch(value -> reserved(value.spec().name()) && value != TOOL))
            throw new IllegalArgumentException("Managed Child requires its exact reserved collect declaration");
        return DurableToolBinding.manual(new ResolvedTool(
                ContributionIdentity.of("harness.agent:" + exactAgent.id().value(), exactAgent.version()), TOOL),
                implementationDigest, EXECUTOR);
    }

    /** First-party process-local marker, re-created from the same measured artifact on restart. */
    public static boolean isCollect(DurableToolBinding binding) {
        return binding != null && binding.tool().tool() == TOOL && binding.executor() == EXECUTOR
                && binding.recoveryPlan().equals(com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan.manual())
                && binding.reconciler().isEmpty();
    }

    public static boolean reserved(String name) { return NAME.equals(name) || "child_submit".equals(name); }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("Managed Child collection requires its original registered CF Wait");
    }
}
