package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.*;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Structural deployment/native boundary tests; no successful native dispatch or PG qualification is claimed. */
class ManagedWorkspaceRuntimeBoundaryTest {
    @Test void admitsOnlyTheExactRegisteredMutationExecutorAndObserver() throws Exception {
        var release = release();
        var host = host(release, ActorRef.Kind.SERVICE);
        var runtime = new PostgresManagedWorkspaceRuntime(host);
        var deployment = deployment(runtime).withExecutionRegistration(registration());
        assertDoesNotThrow(() -> runtime.validateDeployment(deployment));
        var actual = deployment.tools().get(0);
        assertThrows(IllegalArgumentException.class, () -> runtime.validateBinding(
                DurableToolBinding.manual(actual.tool(), actual.implementationDigest(), runtime)));
        assertThrows(IllegalArgumentException.class, () -> runtime.validateBinding(DurableToolBinding.reconcile(
                actual.tool(), actual.implementationDigest(), actual.recoveryPlan(),
                (call, context) -> { throw new AssertionError("foreign executor invoked"); }, runtime)));
        assertThrows(IllegalArgumentException.class,
                () -> new PostgresManagedRuntime(host).validateDeployment(deployment));
    }

    @Test void aPublishedCommandCannotAcquireMutationExecutionByUsingTheSameHandler() throws Exception {
        var original = release();
        var tool = (WorkspaceToolBinding) original.toolBindings().get("workspace");
        var command = new WorkspaceToolBinding(WorkspaceToolBinding.Operation.COMMAND, tool.contract(),
                tool.implementation(), tool.prepareImplementation(), tool.observeImplementation(), tool.inputSchema(),
                tool.outputSchema(), tool.resourceSlot());
        var release = new ReleaseManifest(original.definition(), original.executionArtifacts(), original.modelBindings(),
                Map.of("workspace", command), original.policies(), original.codecs(), original.runtimeContract(),
                original.resourceContracts(), original.credentialSlots());
        var registration = registration();
        var route = (ExecutionRegistration.WorkspaceRoute) registration.toolRoutes().get("workspace");
        var changed = new ExecutionRegistration(release.digest(), registration.resourceBindings(), registration.modelBindings(),
                registration.resolvedDefaults(), registration.modelRoutes(), Map.of("workspace",
                new ExecutionRegistration.WorkspaceRoute(route.toolName(), route.contribution(), route.runtimeImplementationRef(),
                        route.resourceBindingId(), WorkspaceToolBinding.Operation.COMMAND, route.executionDomainRef())));
        var runtime = new PostgresManagedWorkspaceRuntime(host(release, ActorRef.Kind.SERVICE));
        var deployment = deployment(runtime).withExecutionRegistration(changed);
        assertThrows(IllegalStateException.class, () -> runtime.validateDeployment(deployment));
        var commandRuntime = new PostgresManagedWorkspaceRuntime(host(release, ActorRef.Kind.SERVICE, true));
        assertDoesNotThrow(() -> commandRuntime.validateDeployment(deployment(commandRuntime).withExecutionRegistration(changed)));
        assertThrows(IllegalArgumentException.class, () -> commandRuntime.validateDeployment(
                deployment(commandRuntime).withExecutionRegistration(registration())));
    }

    @Test void defaultHostCommandMethodsRefuseWithoutCallingMutationHooks() throws Throwable {
        var guarded = (ManagedWorkspaceHost) Proxy.newProxyInstance(ManagedWorkspaceHost.class.getClassLoader(),
                new Class<?>[]{ManagedWorkspaceHost.class}, (proxy, method, args) -> {
                    if (method.isDefault()) return java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args);
                    throw new AssertionError("Mutation hook must not handle command: " + method.getName());
                });
        assertFalse(guarded.supportsCommands());
        assertThrows(IllegalStateException.class, () -> guarded.prepareCommand(null));
        assertThrows(IllegalStateException.class, () -> guarded.executeCommand(null));
        assertThrows(IllegalStateException.class, () -> guarded.observeCommand(null));
        assertThrows(IllegalStateException.class, () -> guarded.dispatchRuntime((PreparedWorkspaceCommand) null, null));
    }

    @Test void invocationWithoutAnActualNativeStackCannotReachAnyWorkspaceHostOperation() throws Exception {
        var runtime = new PostgresManagedWorkspaceRuntime(host(release(), ActorRef.Kind.SERVICE));
        var invocation = new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call"), "workspace",
                ToolInput.json("{}"), Map.of("currentPermission", "not-an-authority"));
        var context = new DurableEffectContext("effect", Instant.parse("2026-11-01T00:00:00Z"));
        assertThrows(IllegalStateException.class, () -> runtime.execute(invocation, context));
        assertThrows(IllegalStateException.class, () -> runtime.reconcile(invocation, context));
    }

    @Test void theWorkspaceBridgeCannotBeUsedAsARefundResolver() throws Exception {
        var runtime = new PostgresManagedWorkspaceRuntime(host(release(), ActorRef.Kind.SERVICE));
        assertThrows(IllegalStateException.class, () -> runtime.preparedCall("sha256:" + "a".repeat(64)));
        assertThrows(IllegalStateException.class, () -> runtime.implementation(null));
    }

    @Test void unresolvedPreloadUsesTheOriginalDeadlineWithoutSettlingTheHostFuture() throws Exception {
        for (boolean alreadyElapsed : List.of(true, false)) {
            var preload = new java.util.concurrent.CompletableFuture<Void>();
            var runtime = new PostgresManagedWorkspaceRuntime(host(release(), ActorRef.Kind.SERVICE, false, preload));
            try {
                Instant deadline = alreadyElapsed ? Instant.EPOCH : Instant.now().plusMillis(50);
                var failed = assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                        assertThrows(IllegalStateException.class, () -> runtime.preloadMaterialization(
                                io.github.ohyusu.longo.api.session.SessionRef.of("scope", "session"),
                                new DurableEffectContext("materialize", deadline))));
                assertInstanceOf(java.util.concurrent.TimeoutException.class, failed.getCause());
                assertFalse(preload.isDone(), "Timeout must not complete or cancel the Host's original work");
            } finally {
                preload.complete(null); // Release even the original unbounded join in a red regression run.
            }
        }
    }

    @Test void preloadInterruptionReturnsTheWorkerAndPreservesTheInterrupt() throws Exception {
        var preload = new java.util.concurrent.CompletableFuture<Void>();
        var runtime = new PostgresManagedWorkspaceRuntime(host(release(), ActorRef.Kind.SERVICE, false, preload));
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                Thread.currentThread().interrupt();
                try {
                    var failed = assertThrows(IllegalStateException.class, () -> runtime.preloadMaterialization(
                            io.github.ohyusu.longo.api.session.SessionRef.of("scope", "session"),
                            new DurableEffectContext("materialize", Instant.now().plusSeconds(60))));
                    assertInstanceOf(InterruptedException.class, failed.getCause());
                    assertTrue(Thread.currentThread().isInterrupted());
                } finally {
                    Thread.interrupted();
                }
            });
            assertFalse(preload.isDone(), "Interruption must not settle another owner's future");
        } finally {
            preload.complete(null);
        }
    }

    @Test void preloadKeepsVoidCompletionAndOriginalFailure() throws Exception {
        var session = io.github.ohyusu.longo.api.session.SessionRef.of("scope", "session");
        var context = new DurableEffectContext("materialize", Instant.now().plusSeconds(60));
        var completed = java.util.concurrent.CompletableFuture.<Void>completedFuture(null);
        var runtime = new PostgresManagedWorkspaceRuntime(host(release(), ActorRef.Kind.SERVICE, false, completed));
        assertDoesNotThrow(() -> runtime.preloadMaterialization(session, context));

        var original = new IllegalStateException("original Host failure");
        var failed = java.util.concurrent.CompletableFuture.<Void>failedFuture(original);
        var failedRuntime = new PostgresManagedWorkspaceRuntime(host(release(), ActorRef.Kind.SERVICE, false, failed));
        var observed = assertThrows(java.util.concurrent.CompletionException.class,
                () -> failedRuntime.preloadMaterialization(session, context));
        assertSame(original, observed.getCause());
        assertFalse(failed.isCancelled());
    }

    private static ManagedWorkspaceHost host(ReleaseManifest release, ActorRef.Kind kind) {
        return host(release, kind, false);
    }

    private static ManagedWorkspaceHost host(ReleaseManifest release, ActorRef.Kind kind, boolean commands) {
        return host(release, kind, commands, java.util.concurrent.CompletableFuture.completedFuture(null));
    }

    private static ManagedWorkspaceHost host(ReleaseManifest release, ActorRef.Kind kind, boolean commands,
            java.util.concurrent.CompletableFuture<Void> preload) {
        return (ManagedWorkspaceHost) Proxy.newProxyInstance(ManagedWorkspaceHost.class.getClassLoader(),
                new Class<?>[]{ManagedWorkspaceHost.class}, (proxy, method, arguments) -> switch (method.getName()) {
                    case "executor" -> new ActorRef("issuer", "executor", kind);
                    case "sourceScope" -> new ScopeContext("authority", "tenant", "application");
                    case "securityAuthority" -> CommandTrust.read(resource("material-v2/trustA.json")).securityAuthority();
                    case "publication" -> release;
                    case "supportsCommands" -> commands;
                    case "preload" -> {
                        assertEquals(io.github.ohyusu.longo.api.session.SessionRef.of("scope", "session"), arguments[0]);
                        yield preload;
                    }
                    default -> throw new AssertionError("Unexpected Host operation: " + method.getName());
                });
    }

    private static DurableAgentDeployment deployment(PostgresManagedWorkspaceRuntime runtime) {
        var tool = new Tool(ToolSpec.builder("workspace").description("Boundary test").inputSchema("{\"type\":\"object\"}")
                .build(), EffectKind.WRITE, Duration.ofSeconds(1), (call, context) -> { throw new AssertionError("handler invoked"); });
        var agent = Agent.builder().id("registered").version("1").instructions("Boundary test")
                .model(new ScriptedModel("model")).tool(tool).build();
        var actual = DurableToolBinding.reconcile(new ResolvedTool(ContributionIdentity.of("harness.agent:registered", "1"), tool),
                "b".repeat(64), EffectRecoveryPlan.reconcile(1, 3, Duration.ofMillis(1), Duration.ofMinutes(5)), runtime, runtime);
        return new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(actual),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
    }

    private static ReleaseManifest release() throws Exception {
        return ReleaseManifest.read(resource("execution-registration/workspace-release-v3.json"));
    }
    private static ExecutionRegistration registration() throws Exception {
        return ExecutionRegistration.read(resource("execution-registration/workspace-mutation-v2.json"));
    }
    private static byte[] resource(String path) throws Exception {
        try (var stream = ManagedWorkspaceRuntimeBoundaryTest.class.getResourceAsStream("/" + path)) {
            return Objects.requireNonNull(stream, path).readAllBytes();
        }
    }
}
