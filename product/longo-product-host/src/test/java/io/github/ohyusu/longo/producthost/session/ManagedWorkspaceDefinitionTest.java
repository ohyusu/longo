package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductModelOptionsContributor;
import io.github.ohyusu.longo.service.application.release.*;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real JAR publication and deployment binding, with an inert provider; no database or execution qualification. */
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "cfa.workspace.jar.consumer", matches = "true")
class ManagedWorkspaceDefinitionTest {
    private static OrderedRuntimeArtifacts actual;
    private static final String DIGEST = "sha256:" + "a".repeat(64);
    @BeforeAll static void artifacts() throws Exception { actual = OrderedRuntimeArtifacts.capture(); }

    @Test void canonicalSpecificationRejectsUnknownOptionsAndSecretBearingEndpoint() {
        var original = spec(true);
        assertEquals(original, ManagedWorkspaceReleaseSpec.read(original.bytes()));
        assertThrows(IllegalArgumentException.class, () -> ManagedWorkspaceReleaseSpec.read(
                (" " + new String(original.bytes(), StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8)));
        var m = original.model();
        assertThrows(IllegalArgumentException.class, () -> new ManagedWorkspaceReleaseSpec.Model(m.providerId(), m.modelId(), m.providerModelId(),
                "https://token@example.invalid/v1", m.endpointAuthorityId(), m.accountId(), m.credential(), m.options(), m.responseWindowMillis()));
        assertThrows(IllegalArgumentException.class, () -> new ManagedWorkspaceReleaseSpec.Model(m.providerId(), m.modelId(), m.providerModelId(),
                m.endpointUri(), m.endpointAuthorityId(), m.accountId(), m.credential(), Map.of("apiKey", "secret"), m.responseWindowMillis()));
    }

    @Test void changingOnlyProviderSelectorChangesPublishedDefinitionAndModelOptions() {
        var original = spec(false); var model = original.model();
        var changed = new ManagedWorkspaceReleaseSpec(original.definitionVersion(), original.instructions(), original.source(),
                original.executionDomainRef(), new ManagedWorkspaceReleaseSpec.Model(model.providerId(), model.modelId(),
                        "different-provider-selector", model.endpointUri(), model.endpointAuthorityId(), model.accountId(),
                        model.credential(), model.options(), model.responseWindowMillis()), original.approvalWindowMillis(),
                original.toolTimeoutMillis(), original.commandsEnabled(), original.shellEnabled());
        var first = ManagedWorkspaceDefinition.prepare(original, actual, InertModel.class);
        var second = ManagedWorkspaceDefinition.prepare(changed, actual, InertModel.class);
        assertNotEquals(first.manifest().digest(), second.manifest().digest());
        assertNotEquals(first.manifest().definition(), second.manifest().definition());
        assertNotEquals(first.manifest().modelBindings(), second.manifest().modelBindings());
        assertEquals(original.model().modelId(), changed.model().modelId());
    }

    @Test void actualPublishedJarClosureReconstructsOneBorrowedMutationDeploymentAndClosesModelOnce() {
        var spec = spec(false); var publication = ManagedWorkspaceDefinition.prepare(spec, actual, InertModel.class);
        var closes = new AtomicInteger(); var calls = new AtomicInteger();
        var opened = ManagedWorkspaceDefinitionFactory.open(publication, DIGEST, actual,
                model -> ProductModelHandle.owned(new InertModel(calls), closes::incrementAndGet), Map.of());
        var registration = opened.registration();
        assertArrayEquals(publication.closure().get(registration.defaults().content().digest()), registration.defaultsBytes());
        assertEquals(Set.of("read_file", "read_files", "list_files", "search_files", "write_file"), registration.publication().manifest().toolBindings().keySet());
        var runtime = runtime();
        var deployment = registration.factory().apply(runtime);
        assertEquals("managed-workspace", deployment.agent().id().value());
        var write = deployment.tools().stream().filter(tool -> tool.toolName().equals("write_file")).findFirst().orElseThrow();
        assertSame(runtime, write.executor());
        assertSame(runtime, write.reconciler().orElseThrow());
        assertTrue(deployment.executionRegistration().isEmpty());
        assertThrows(IllegalStateException.class, () -> registration.factory().apply(runtime));
        opened.close(); opened.close(); assertEquals(1, closes.get()); assertEquals(0, calls.get());
        assertThrows(IllegalStateException.class, opened::registration);
    }

    @Test void commandPublicationIncludesActualSchemasAndRequiresExactExplicitConfigurationBeforeModelOpen() {
        var publication = ManagedWorkspaceDefinition.prepare(spec(true), actual, InertModel.class);
        assertEquals(Set.of("read_file", "read_files", "list_files", "search_files", "write_file", "run_command"), publication.manifest().toolBindings().keySet());
        assertEquals(WorkspaceToolBinding.Operation.COMMAND, ((WorkspaceToolBinding) publication.manifest().toolBindings().get("run_command")).operation());
        assertEquals(PreparedWorkspaceCommand.CommandSpecification.ENVIRONMENT_SCHEMA,
                publication.manifest().codecs().get("workspace-command-environment").schemaId());
        assertEquals(PreparedWorkspaceCommand.CommandSpecification.RUNNER_SCHEMA,
                publication.manifest().codecs().get("workspace-command-runner").schemaId());
        assertEquals(1, publication.manifest().codecs().values().stream()
                .filter(c -> c.schemaId().equals(PostgresManagedWorkspaceRuntime.COMMAND_INPUT_SCHEMA)).count());
        var opens = new AtomicInteger();
        assertThrows(IllegalArgumentException.class, () -> ManagedWorkspaceDefinitionFactory.open(publication, DIGEST, actual,
                model -> { opens.incrementAndGet(); throw new AssertionError(); }, Map.of()));
        assertEquals(0, opens.get());
        var resolverCalls = new AtomicInteger();
        try (var opened = ManagedWorkspaceDefinitionFactory.open(publication, DIGEST, actual,
                model -> ProductModelHandle.owned(new InertModel(new AtomicInteger()), () -> {}),
                Map.of("run_command", target -> { resolverCalls.incrementAndGet(); throw new AssertionError("No runner during assembly"); }))) {
            var runtime = runtime(); var deployment = opened.registration().factory().apply(runtime);
            assertEquals(6, deployment.tools().size());
            assertTrue(deployment.tools().stream().allMatch(tool -> tool.executor() == (tool.tool().tool().effectKind()
                    == io.github.ohyusu.longo.api.tool.EffectKind.READ_ONLY ? runtime.readExecutor() : runtime)));
            assertEquals(0, resolverCalls.get());
        }
    }

    @Test void providerSelectorCannotSubstituteForThePublishedRuntimeIdentity() {
        var declared = spec(false);
        var publication = ManagedWorkspaceDefinition.prepare(declared, actual, InertModel.class);
        var closes = new AtomicInteger(); var calls = new AtomicInteger();
        AgentModel wrongIdentity = new AgentModel() {
            public String id() { return declared.model().providerModelId(); }
            public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                calls.incrementAndGet(); throw new AssertionError("A rejected identity cannot generate");
            }
        };
        var failure = assertThrows(IllegalArgumentException.class, () -> ManagedWorkspaceDefinitionFactory.open(
                publication, DIGEST, actual, model -> ProductModelHandle.owned(wrongIdentity, closes::incrementAndGet), Map.of()));
        assertEquals("Published model identity differs", failure.getMessage());
        assertEquals(1, closes.get()); assertEquals(0, calls.get());
    }

    @Test void changedExecutableContractClosesItsModelBeforeAnyDeploymentOrProviderCall() {
        var publication = ManagedWorkspaceDefinition.prepare(spec(false), actual, InertModel.class);
        var release = publication.manifest(); var tool = (WorkspaceToolBinding) release.toolBindings().get("write_file");
        var foreign = new WorkspaceToolBinding(tool.operation(), tool.contract(),
                new ImplementationDescriptor(tool.implementation().artifactId(), tool.implementation().entrypoint(), "foreign-abi"),
                tool.prepareImplementation(), tool.observeImplementation(), tool.inputSchema(), tool.outputSchema(), tool.resourceSlot());
        var bindings = new HashMap<>(release.toolBindings()); bindings.put("write_file", foreign);
        var changed = new ReleaseManifest(release.definition(), release.executionArtifacts(), release.modelBindings(), bindings,
                release.policies(), release.codecs(), release.runtimeContract(), release.resourceContracts(), release.credentialSlots());
        var closes = new AtomicInteger(); var calls = new AtomicInteger();
        assertThrows(IllegalArgumentException.class, () -> ManagedWorkspaceDefinitionFactory.open(PreparedRelease.of(changed, publication.closure()),
                DIGEST, actual, model -> ProductModelHandle.owned(new InertModel(calls), closes::incrementAndGet), Map.of()));
        assertEquals(1, closes.get()); assertEquals(0, calls.get());
    }

    @Test void workspaceReadsHaveSeparateOriginalResourceAndNoDirectExecutorFallback() {
        var publication = ManagedWorkspaceDefinition.prepare(spec(false), actual, InertModel.class);
        try (var opened = ManagedWorkspaceDefinitionFactory.open(publication, DIGEST, actual,
                model -> ProductModelHandle.owned(new InertModel(new AtomicInteger()), () -> {}), Map.of())) {
            var registered = opened.registration(); var runtime = runtime(); var deployment = registered.factory().apply(runtime);
            assertEquals(Set.of("workspace-read"), registered.readResources().keySet());
            assertInstanceOf(WorkspaceResourceContract.class, publication.manifest().resourceContracts().get("workspace"));
            assertInstanceOf(ReadResourceContract.class, publication.manifest().resourceContracts().get("workspace-read"));
            var source = spec(false).source(); var resource = registered.readResources().get("workspace-read");
            assertEquals(source.authorityId(), resource.targetAuthorityId());
            assertEquals(DIGEST.substring(7), resource.namespace());
            assertEquals(new CredentialRef(source.authorityId(), "original-workspace-read"), resource.credentialRef());
            for (var tool : deployment.tools()) {
                var executable = tool.tool().tool();
                var context = new io.github.ohyusu.longo.api.admission.ToolAdmissionContext(RunId.of("read-admission-run"),
                        TurnId.of("read-admission-turn"), deployment.agent(), new io.github.ohyusu.longo.api.tool.ToolCall(
                        ToolCallId.of("read-admission-call"), tool.toolName(), "{}"), executable, Map.of(), Instant.now().plusSeconds(10), () -> false);
                var decision = deployment.hostPolicy().toolAdmissionGate().orElseThrow().admit(context).toCompletableFuture().join();
                assertEquals(executable.effectKind() == io.github.ohyusu.longo.api.tool.EffectKind.READ_ONLY
                        ? io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision.Outcome.ACCEPT
                        : io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision.Outcome.REQUIRE_APPROVAL, decision.outcome());
            }
            for (var tool : deployment.tools()) if (!tool.toolName().equals("write_file")) {
                assertInstanceOf(ReadToolBinding.class, publication.manifest().toolBindings().get(tool.toolName()));
                runtime.validateReadBinding(tool);
                assertThrows(IllegalStateException.class, () -> tool.executor().execute(null, null));
                assertFalse(runtime.requiresApproval(tool));
            }
        }
    }

    @Test void publishedOpenAiOptionsReachExactModelRequestAndOriginalDurableEvidenceWithoutProviderCall() {
        for (String provider : List.of("openai", "openai-compatible")) {
            var options = new HashMap<>(Map.of("maxOutputTokens", "1024", "reasoningEffort", "high"));
            var spec = modelOptions(provider, options); options.put("reasoningEffort", "low");
            var publication = ManagedWorkspaceDefinition.prepare(spec, actual, InertModel.class);
            assertEquals(actual.implementation(ProductModelOptionsContributor.class, "cfa.product-model-options.v1"),
                    publication.manifest().policies().step().implementation());
            var calls = new AtomicInteger();
            try (var opened = ManagedWorkspaceDefinitionFactory.open(publication, DIGEST, actual,
                    model -> ProductModelHandle.owned(new InertModel(calls), () -> {}), Map.of())) {
                var deployment = opened.registration().factory().apply(runtime());
                var context = step(deployment.agent().id());
                var snapshot = deployment.harness().materializeStep(deployment.agent(), context).toCompletableFuture().join();
                Map<String, Object> expected = Map.of("maxTokens", 1024, "reasoningEffort", "high");
                assertEquals(expected, snapshot.providerRequest().options());
                var evidence = DurableStepEvidence.capture(snapshot, deployment, 1);
                assertEquals(expected, evidence.modelOptions());
                assertEquals(snapshot.providerRequest(), evidence.request(deployment));
                assertEquals(0, calls.get());
            }
        }
    }

    @Test void unsupportedReasoningFailsDuringPublicationInsteadOfBeingSilentlyDropped() {
        for (String provider : List.of("anthropic", "zhipu", "fixture"))
            assertThrows(IllegalArgumentException.class, () -> ManagedWorkspaceDefinition.prepare(
                    modelOptions(provider, Map.of("reasoningEffort", "high")), actual, InertModel.class));
        assertThrows(IllegalArgumentException.class, () -> ManagedWorkspaceDefinition.prepare(
                modelOptions("openai", Map.of("reasoningEffort", "unsupported")), actual, InertModel.class));
        assertThrows(IllegalArgumentException.class, () -> ManagedWorkspaceDefinition.prepare(
                modelOptions("deepseek", Map.of("reasoningEffort", "medium")), actual, InertModel.class));
    }

    @Test void frozenOptionsRejectConflictingLockedValuesAndKeepDeepSeekReasoningOnConstructorPath() {
        var deployment = ManagedWorkspaceDefinition.deployment(spec(false), new InertModel(new AtomicInteger()), actual, runtime());
        var context = step(deployment.agent().id());
        var selected = deployment.models().get(0).model();
        var published = ProductModelOptionsContributor.published("openai", Map.of("maxOutputTokens", "1024", "reasoningEffort", "high"));
        assertThrows(IllegalArgumentException.class, () -> published.contribute(selected, Map.of("reasoningEffort", "low"), context));
        assertEquals(Map.of(), published.contribute(selected, Map.of("maxTokens", 1024, "reasoningEffort", "high"), context).toCompletableFuture().join());
        assertEquals(Map.of("maxTokens", 1024), ProductModelOptionsContributor.published("deepseek",
                Map.of("maxOutputTokens", "1024", "reasoningEffort", "high")).contribute(selected, Map.of(), context).toCompletableFuture().join());
    }

    private static ManagedWorkspaceReleaseSpec modelOptions(String provider, Map<String, String> options) {
        var source = spec(false); var model = source.model();
        return new ManagedWorkspaceReleaseSpec(source.definitionVersion(), source.instructions(), source.source(), source.executionDomainRef(),
                new ManagedWorkspaceReleaseSpec.Model(provider, model.modelId(), model.providerModelId(), model.endpointUri(), model.endpointAuthorityId(), model.accountId(),
                        model.credential(), options, model.responseWindowMillis()), source.approvalWindowMillis(), source.toolTimeoutMillis(), false, false);
    }

    private static HarnessStepContext step(AgentId agent) {
        return HarnessStepContext.builder(agent, RunId.of("published-options-run"), TurnId.of("published-options-turn"), Instant.now().plusSeconds(10))
                .conversation(List.of(AgentMessage.system(MessageId.of("published-options-system"), spec(false).instructions()),
                        AgentMessage.user(MessageId.of("published-options-request"), "Inspect the requested options"))).build();
    }

    static ManagedWorkspaceReleaseSpec spec(boolean commands) {
        return new ManagedWorkspaceReleaseSpec("1", "Propose the requested exact change and report the original result",
                new ScopeContext("workspace-test", "tenant", "coding"), DIGEST,
                new ManagedWorkspaceReleaseSpec.Model("fixture", "fixture-model", "provider-fixture-selector", "https://example.invalid/v1", "test-model-authority", "test-account",
                        new CredentialRef("test-credentials", "model"), Map.of("maxOutputTokens", "1024"), 30_000), 120_000, 30_000, commands, false);
    }
    private static PostgresManagedWorkspaceRuntime runtime() {
        var host = (ManagedWorkspaceHost) Proxy.newProxyInstance(ManagedWorkspaceHost.class.getClassLoader(),
                new Class<?>[]{ManagedWorkspaceHost.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "executor" -> new ActorRef("workspace-test", "coding-service", ActorRef.Kind.SERVICE);
                    case "sourceScope" -> new ScopeContext("workspace-test", "tenant", "coding");
                    case "securityAuthority" -> new SecurityAuthority("workspace-test", "test-realm");
                    default -> throw new AssertionError("No Host side effect during definition assembly: " + method.getName());
                });
        return new PostgresManagedWorkspaceRuntime(host);
    }
    public static final class InertModel implements AgentModel {
        private final AtomicInteger calls;
        public InertModel(AtomicInteger calls) { this.calls = calls; }
        public String id() { return "fixture-model"; }
        public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
            calls.incrementAndGet(); return CompletableFuture.failedFuture(new AssertionError("No model calls in assembly"));
        }
    }
}
