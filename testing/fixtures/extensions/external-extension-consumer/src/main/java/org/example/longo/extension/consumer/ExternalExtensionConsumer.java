package org.example.longo.extension.consumer;

import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.harness.tool.ToolProvider;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.extension.HarnessExtensionAssembly;
import io.github.ohyusu.longo.extension.ExtensionPackageManifest;
import io.github.ohyusu.longo.extension.ResolvedExtensionArtifact;
import io.github.ohyusu.longo.extension.ResolvedHarnessExtension;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.HarnessStepSnapshot;
import io.github.ohyusu.longo.harness.step.StepMaterializationException;
import org.example.longo.extension.alpha.AlphaExtension;
import org.example.longo.extension.beta.BetaExtension;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Verifies typed extensions from an independent Maven consumer. */
public final class ExternalExtensionConsumer {

    private ExternalExtensionConsumer() {
    }

    public static void main(String[] args) {
        if (args.length != 2) {
            throw new IllegalArgumentException(
                    "Expected Host-computed alpha and beta artifact digests");
        }
        String alphaDigest = requireSha256(args[0]);
        String betaDigest = requireSha256(args[1]);
        var alpha = AlphaExtension.create();
        var beta = BetaExtension.create();

        AgentHarness.Builder builder = AgentHarness.builder()
                .runtimeGeneration(73L);
        HarnessExtensionAssembly.assembleInto(builder, List.of(
                new ResolvedHarnessExtension(alpha,
                        new ResolvedExtensionArtifact(
                                ExtensionPackageManifest.harness(
                                        AlphaExtension.descriptor(),
                                        "0.1.x",
                                        AlphaExtension.class.getName()),
                                alphaDigest,
                                "org.example.longo.extension:external-extension-alpha:1.0.0")),
                new ResolvedHarnessExtension(beta,
                        new ResolvedExtensionArtifact(
                                ExtensionPackageManifest.harness(
                                        BetaExtension.descriptor(),
                                        "0.1.x",
                                        BetaExtension.class.getName()),
                                betaDigest,
                                "org.example.longo.extension:external-extension-beta:1.0.0"))));

        NoDispatchModel model = new NoDispatchModel();
        Agent validAgent = agent(model, "external_builtin");
        HarnessStepContext validStep = step(validAgent, Map.of());
        AgentHarness harness = builder.build();
        {
            HarnessStepSnapshot first = materialize(harness, validAgent, validStep);
            require(first.runtime().generation() == 73L,
                    "Host runtime generation was not retained");
            require(first.contextItems().size() == 1,
                    "External Context contribution was not materialized");
            require(first.tools().size() == 2,
                    "Built-in and external Tools did not share one seam");
            require(first.findTool("external_builtin").orElseThrow()
                            .provider().id().equals(
                                    "harness.agent:external-artifact-consumer"),
                    "Agent-owned Tool did not use the Harness ToolProvider seam");
            require(first.findTool("external_beta").orElseThrow()
                            .provider().artifactDigest().orElseThrow()
                            .equals(betaDigest),
                    "Host beta artifact evidence did not replace author assertion");
            require(first.contextItems().get(0).contributor()
                            .artifactDigest().orElseThrow().equals(alphaDigest),
                    "Host alpha artifact evidence did not replace author assertion");

            StepMaterializationException providerFailure = expectFailure(
                    () -> materialize(harness, validAgent,
                            step(validAgent, Map.of("alpha.fail", "true"))));
            require(providerFailure.code().equals(
                            "harness.required-provider-failed"),
                    "External provider failure was not fail-closed");
            HarnessStepSnapshot afterFailure = materialize(
                    harness, validAgent, validStep);
            require(afterFailure.digest().equals(first.digest()),
                    "Failed materialization polluted the next exact Step");

            Agent conflictingAgent = agent(model, "external_beta");
            StepMaterializationException conflict = expectFailure(
                    () -> materialize(harness, conflictingAgent, validStep));
            require(conflict.code().equals("harness.duplicate-tool"),
                    "Built-in/external conflict was not deterministic");
            require(model.dispatches() == 0,
                    "Conflict or materialization invoked the Model");
        }

        System.out.println(
                "External extension consumer verified: artifacts=2 typed-seams=2 "
                        + "host-provenance=1 builtin-external-shared-seam=1 "
                        + "conflict-before-model=1 atomic-failure=1");
    }

    private static Agent agent(NoDispatchModel model, String toolName) {
        Tool tool = Tool.builder(toolName)
                .description("Host-owned built-in release evidence")
                .effect(EffectKind.READ_ONLY)
                .synchronous((invocation, context) ->
                        ToolResult.success("built-in-ok"))
                .build();
        return Agent.builder()
                .id("external-artifact-consumer")
                .version("1")
                .instructions("Release conformance materialization only")
                .model(model)
                .tool(tool)
                .build();
    }

    private static HarnessStepContext step(Agent agent, Map<String, String> metadata) {
        return HarnessStepContext.builder(
                        AgentId.of(
                                "external-artifact-consumer"),
                        RunId.of("external-artifact-run"),
                        TurnId.of("external-artifact-turn"),
                        Instant.now().plus(1, ChronoUnit.MINUTES))
                .conversation(List.of(
                        AgentMessage.system(MessageId.of("external-artifact-system"),
                                agent.instructions()),
                        AgentMessage.user(MessageId.of("external-artifact-user"),
                                "Materialize the external extension release evidence")))
                .requestMetadata(metadata)
                .build();
    }

    private static HarnessStepSnapshot materialize(
            AgentHarness harness, Agent agent, HarnessStepContext step) {
        return harness.materializeStep(agent, step)
                .toCompletableFuture().join();
    }

    private static StepMaterializationException expectFailure(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            Throwable current = failure;
            while (current != null) {
                if (current instanceof StepMaterializationException exact) {
                    return exact;
                }
                current = current.getCause();
            }
            throw failure;
        }
        throw new IllegalStateException("Expected materialization to fail");
    }

    private static String requireSha256(String value) {
        if (!value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Invalid artifact digest");
        }
        return value;
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }

    private static final class NoDispatchModel implements AgentModel {

        private final AtomicInteger dispatches = new AtomicInteger();

        @Override
        public String id() {
            return "no-dispatch-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(
                ModelRequest request,
                ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            dispatches.incrementAndGet();
            return CompletableFuture.failedFuture(
                    new IllegalStateException("Model must not be dispatched"));
        }

        private int dispatches() {
            return dispatches.get();
        }
    }
}
