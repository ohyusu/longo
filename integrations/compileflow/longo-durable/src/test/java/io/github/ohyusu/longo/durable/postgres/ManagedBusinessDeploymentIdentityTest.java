package io.github.ohyusu.longo.durable.postgres;

import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.durable.*;
import io.github.ohyusu.longo.durable.binding.*;
import io.github.ohyusu.longo.durable.progress.DurableModelProgressDelivery;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.effect.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/** Execution-closure guard only. The fixture model and target are never called. */
class ManagedBusinessDeploymentIdentityTest {
    @Test void nativeObservationDecoratorKeepsOriginalExecutableClosure() {
        var original = deployment();
        try (var progress = new DurableModelProgressDelivery(batch -> {})) {
            var observed = original.withDefaultModelProgress(progress);
            assertNotSame(original, observed);
            assertSame(original.agent(), observed.agent());
            assertSame(original.models().get(0).executor(), observed.models().get(0).executor());
            assertDoesNotThrow(() -> PostgresManagedBusinessRuntime.requireOriginalExecution(original, observed));
            assertDoesNotThrow(() -> PostgresManagedBusinessRuntime.requireOriginalExecution(original, original));
        }
    }

    @Test void matchingDeclaredDigestsDoNotAuthorizeReplacementExecutorsOrSemanticWindows() {
        var original = deployment();
        var model = original.models().get(0);
        var newExecutor = DurableModelBinding.manual(model.model(), model.implementationDigest());
        assertNotSame(model.executor(), newExecutor.executor());
        var replaced = copy(original, List.of(newExecutor), original.tools(), original.nativeArtifactDigest());
        assertThrows(RuntimeException.class, () -> PostgresManagedBusinessRuntime.requireOriginalExecution(original, replaced));
        var newWindow = copy(original, List.of(model.withResponseWindow(Duration.ofSeconds(3))),
                original.tools(), original.nativeArtifactDigest());
        assertThrows(RuntimeException.class, () -> PostgresManagedBusinessRuntime.requireOriginalExecution(original, newWindow));
        var otherArtifact = copy(original, original.models(), original.tools(), "f".repeat(64));
        assertThrows(RuntimeException.class, () -> PostgresManagedBusinessRuntime.requireOriginalExecution(original, otherArtifact));
    }

    private static DurableAgentDeployment copy(DurableAgentDeployment original, List<DurableModelBinding> models,
            List<DurableToolBinding> tools, String artifact) {
        return new DurableAgentDeployment(original.agent(), original.harness(), artifact, models, tools, original.hostPolicy());
    }

    private static DurableAgentDeployment deployment() {
        var model = new ScriptedModel("model");
        var tool = new Tool(ToolSpec.builder("publish").description("Offline closure fixture")
                .inputSchema("{\"type\":\"object\"}").build(), EffectKind.WRITE, Duration.ofSeconds(1),
                (call, context) -> CompletableFuture.failedFuture(new AssertionError("No business invocation")));
        var agent = Agent.builder().id("business-closure").version("1").instructions("Offline identity check").model(model).tool(tool).build();
        var binding = DurableToolBinding.reconcile(new ResolvedTool(ContributionIdentity.of("harness.agent:business-closure", "1"), tool),
                "b".repeat(64), EffectRecoveryPlan.reconcile(1, 3, Duration.ofMillis(1), Duration.ofSeconds(5)),
                (call, context) -> { throw new AssertionError("No business invocation"); },
                (call, context) -> EffectReconcileOutcome.unknown());
        return new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(binding),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
    }
}
