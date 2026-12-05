package io.github.ohyusu.longo.service;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Publication binding gate only; no complete artifact closure, resource acquisition or execution qualification. */
class WorkspacePublicationBindingTest {
    @Test
    void acceptsOriginalRegisteredWorkspaceWithoutInvokingExecutionOrObservation() throws Exception {
        var registration = registration();
        var release = release();
        var registered = deployment().withExecutionRegistration(registration);
        assertDoesNotThrow(() -> PublishedRelease.validateWorkspacePublication(release, registered));
        assertThrows(IllegalArgumentException.class,
                () -> PublishedRelease.validateWorkspacePublication(release, deployment()));
    }

    @Test
    void publicationCannotSubstituteTheRegisteredDomainSlotOrOperation() throws Exception {
        var original = registration();
        var route = (ExecutionRegistration.WorkspaceRoute) original.toolRoutes().get("workspace");
        for (var changed : List.of(
                new ExecutionRegistration.WorkspaceRoute(route.toolName(), route.contribution(),
                        route.runtimeImplementationRef(), "other-slot", route.operation(), route.executionDomainRef()),
                new ExecutionRegistration.WorkspaceRoute(route.toolName(), route.contribution(),
                        route.runtimeImplementationRef(), route.resourceBindingId(), route.operation(),
                        "sha256:" + "e".repeat(64)),
                new ExecutionRegistration.WorkspaceRoute(route.toolName(), route.contribution(),
                        route.runtimeImplementationRef(), route.resourceBindingId(),
                        WorkspaceToolBinding.Operation.COMMAND, route.executionDomainRef()))) {
            var altered = new ExecutionRegistration(original.releaseRef(), original.resourceBindings(),
                    original.modelBindings(), original.resolvedDefaults(), original.modelRoutes(),
                    Map.of("workspace", changed));
            var registered = deployment().withExecutionRegistration(altered);
            assertThrows(IllegalArgumentException.class,
                    () -> PublishedRelease.validateWorkspacePublication(release(), registered));
        }
    }

    private static DurableAgentDeployment deployment() {
        var model = new ScriptedModel("model");
        var tool = new Tool(ToolSpec.builder("workspace").description("Publication binding test")
                .inputSchema("{\"type\":\"object\"}").build(), EffectKind.WRITE, Duration.ofSeconds(1),
                (call, context) -> { throw new AssertionError("handler invoked"); });
        var agent = Agent.builder().id("registered").version("1").instructions("Publication binding test")
                .model(model).tool(tool).build();
        var binding = DurableToolBinding.reconcile(
                new ResolvedTool(ContributionIdentity.of("harness.agent:registered", "1"), tool), "b".repeat(64),
                EffectRecoveryPlan.reconcile(1, 3, Duration.ofMillis(1), Duration.ofMinutes(5)),
                (call, context) -> { throw new AssertionError("executor invoked"); },
                (call, context) -> { throw new AssertionError("observer invoked"); });
        return new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(binding),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
    }

    private static ExecutionRegistration registration() throws Exception {
        return ExecutionRegistration.read(resource("workspace-registration-v2.json"));
    }

    private static ReleaseManifest release() throws Exception {
        return ReleaseManifest.read(resource("workspace-release-v3.json"));
    }

    private static byte[] resource(String name) throws Exception {
        try (var input = WorkspacePublicationBindingTest.class.getResourceAsStream(name)) {
            return Objects.requireNonNull(input, name).readAllBytes();
        }
    }
}
