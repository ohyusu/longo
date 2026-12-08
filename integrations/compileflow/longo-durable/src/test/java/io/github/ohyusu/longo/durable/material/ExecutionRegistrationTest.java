package io.github.ohyusu.longo.durable.material;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Component identity/association tests; no publication, SQL authorization or qualification claim.
 */
class ExecutionRegistrationTest {
    @Test
    void defaultProgressPreservesRegisteredExecutionAndAuthorSuppliedObservers() throws Exception {
        var original = deployment(EffectKind.WRITE).withExecutionRegistration(registration());
        try (var application = new io.github.ohyusu.longo.durable.progress.DurableModelProgressDelivery(batch -> {});
                var author = new io.github.ohyusu.longo.durable.progress.DurableModelProgressDelivery(batch -> {})) {
            var observed = original.withDefaultModelProgress(application);
            assertThat(observed).isNotSameAs(original);
            assertThat(observed.executionRegistration()).isEqualTo(original.executionRegistration());
            assertThat(observed.agent()).isSameAs(original.agent());
            assertThat(observed.tools()).isSameAs(original.tools());
            assertThat(observed.harness()).isSameAs(original.harness());
            assertThat(observed.runtime()).isSameAs(original.runtime());
            assertThat(observed.jsonSchemas()).isSameAs(original.jsonSchemas());
            assertThat(observed.hostPolicy()).isSameAs(original.hostPolicy());
            assertThat(observed.session()).isEqualTo(original.session());
            assertThat(observed.models().get(0).executor()).isSameAs(original.models().get(0).executor());
            assertThat(observed.models().get(0).model()).isSameAs(original.models().get(0).model());
            assertThat(observed.models().get(0).progress()).contains(application);
            assertThat(DurableAgentBindingIdentity.create(observed).digest())
                    .isEqualTo(DurableAgentBindingIdentity.create(original).digest());
            assertThat(observed.withDefaultModelProgress(author)).isSameAs(observed);
            assertThat(original.models().get(0).progress()).isEmpty();
        }
    }

    @Test
    void exactIndependentBytesAndDigestRoundTripWithoutConflatingProviderDomains() throws Exception {
        byte[] raw = resource("execution-registration/registration.json");
        String expected =
                new String(resource("execution-registration/registration.sha256"), StandardCharsets.US_ASCII).trim();
        var registration = ExecutionRegistration.read(raw, expected);
        assertThat(registration.bytes()).containsExactly(raw);
        assertThat(registration.digest()).isEqualTo(expected);
        assertThat(registration.schema()).isEqualTo(ExecutionRegistration.SCHEMA);
        var release = release();
        assertThat(registration.modelRoutes().get("model1").contribution().id())
            .isNotEqualTo(release.modelBindings().get("model1").providerId());
        registration.validateRelease(release);
        registration.validateSessionBinding(binding());
        raw[0] = ' ';
        assertThat(registration.bytes()[0]).isEqualTo((byte) '{');
    }

    @Test
    void rejectsUnknownDuplicateMissingNullAndNoncanonicalRepresentations() throws Exception {
        String raw = new String(resource("execution-registration/registration.json"), StandardCharsets.UTF_8);
        List<String> invalid = List.of(" " + raw, raw + "\n", raw.replaceFirst("\\{", "{\"unrecognized\":\"x\","),
                raw.replace("\"schema\":\"cfa.execution-registration/1\"", "\"schema\":null"),
                raw.replace("\"schema\":\"cfa.execution-registration/1\",", ""),
                raw.replace("\"schema\":\"cfa.execution-registration/1\"",
                        "\"schema\":\"cfa.execution-registration/1\",\"schema\":\"cfa.execution-registration/1\""),
                raw.replace("PG_REFUND_EXACT", "QUESTION"), raw.replace("PG_REFUND_EXACT", "READ_TOOL"),
                raw.replace("\"operationNamespace\":\"refund\",", ""),
                raw.replace("sha256:" + "a".repeat(64), "a".repeat(64)));
        for (String candidate : invalid) {
            assertThatThrownBy(() -> ExecutionRegistration.read(candidate.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> ExecutionRegistration.read(raw.getBytes(StandardCharsets.UTF_8),
                "sha256:" + "f".repeat(64)))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void readBranchCannotCarryWriteNamespaceAndContributionArtifactsAreExact() throws Exception {
        var x = registration();
        var tool = x.toolRoutes().get("refund");
        var artifact = new ContributionIdentity(tool.contribution().id(), tool.contribution().revision(),
                Optional.of("c".repeat(64)));
        var read = replaceTools(x,
                Map.of("refund",
                        new ExecutionRegistration.ReadRoute("refund", artifact, tool.runtimeImplementationRef(),
                                tool.resourceBindingId())));
        var encoded = new String(read.bytes(), StandardCharsets.UTF_8);
        assertThat(encoded)
            .contains("\"artifactDigest\":\"sha256:" + "c".repeat(64) + "\"")
            .doesNotContain("operationNamespace");
        assertThat(ExecutionRegistration.read(read.bytes())).isEqualTo(read);
        assertThatThrownBy(() -> read.validateRelease(release())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ExecutionRegistration.read(encoded
            .replace("sha256:" + "c".repeat(64), "c".repeat(64))
            .getBytes(StandardCharsets.UTF_8)))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void releaseAndOriginalSessionJoinsRejectDifferentConfigurationAndRouteAssociations() throws Exception {
        var x = registration();
        var changedEndpoint = endpoint(x, "https://different.example.test/v1");
        // Configuration is distinct but structurally allowed by this contract.
        changedEndpoint.validateRelease(release());
        assertThatThrownBy(() -> changedEndpoint.validateSessionBinding(binding()))
            .isInstanceOf(IllegalArgumentException.class);
        var model = x.modelRoutes().get("model1");
        var wrongModel = new ExecutionRegistration(x.releaseRef(), x.resourceBindings(), x.modelBindings(),
                x.resolvedDefaults(),
                Map.of("model1",
                        new ExecutionRegistration.ModelRoute(model.contribution(), "another-selector",
                                model.runtimeImplementationRef())), x.toolRoutes());
        assertThatThrownBy(() -> wrongModel.validateRelease(release())).isInstanceOf(IllegalArgumentException.class);
        var wrongRelease = new ExecutionRegistration("sha256:" + "f".repeat(64), x.resourceBindings(), x.modelBindings(),
                x.resolvedDefaults(), x.modelRoutes(), x.toolRoutes());
        assertThatThrownBy(() -> wrongRelease.validateRelease(release())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> wrongRelease.validateSessionBinding(binding())).isInstanceOf(
                IllegalArgumentException.class);
        var resource = x.resourceBindings().get("orders");
        var wrongAudience = new ResourceBinding(resource.resourceSlot(), resource.targetAuthorityId(),
                resource.tenantId(), resource.applicationId(), resource.accountId(), resource.namespace(),
                resource.credentialSlot(), resource.credentialRef(), resource.resolverContractRef(), "other-audience");
        var wrongResource = new ExecutionRegistration(x.releaseRef(), Map.of("orders", wrongAudience), x.modelBindings(),
                x.resolvedDefaults(), x.modelRoutes(), x.toolRoutes());
        assertThatThrownBy(() -> wrongResource.validateRelease(release())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void noOpaqueSaltSameCodeAndNamesWithDifferentEndpointHaveDifferentRegisteredBindings() throws Exception {
        var x1 = registration();
        var x2 = endpoint(x1, "https://second-endpoint.example.test/v1");
        var draft = deployment(EffectKind.WRITE);
        String preview = DurableAgentBindingIdentity.create(draft).digest();
        var r1 = draft.withExecutionRegistration(x1);
        var r2 = draft.withExecutionRegistration(x2);
        x1.validateDeployment(r1);
        x2.validateDeployment(r2);
        assertThat(x1.digest()).isNotEqualTo(x2.digest());
        assertThat(DurableAgentBindingIdentity.create(r1).digest())
            .isNotEqualTo(DurableAgentBindingIdentity.create(r2).digest())
            .isNotEqualTo(preview);
        assertThat(DurableAgentBindingIdentity.create(draft).digest()).isEqualTo(preview);
        assertThat(draft.executionRegistration()).isEmpty();
        assertThat(r1.models()).isSameAs(draft.models());
        assertThat(r1.tools()).isSameAs(draft.tools());
        assertThat(r1.runtime()).isSameAs(draft.runtime());
        assertThat(r1.harness()).isSameAs(draft.harness());
        assertThat(r1.jsonSchemas()).isSameAs(draft.jsonSchemas());
        assertThat(r1.nativeArtifactDigest()).isEqualTo(r2.nativeArtifactDigest());
        assertThat(r1.withExecutionRegistration(x1)).isSameAs(r1);
        assertThatThrownBy(() -> r1.withExecutionRegistration(x2)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sameEndpointAndSelectorCannotAdoptAnotherAccountOrCredentialBinding() throws Exception {
        var original = registration();
        var old = original.modelBindings().get("model1");
        var draft = deployment(EffectKind.WRITE);
        var retained = draft.withExecutionRegistration(original);
        original.validateSessionBinding(binding());
        String identity = DurableAgentBindingIdentity.create(retained).digest();
        var variants = List.of(
                new ResolvedModelBinding(old.modelSlot(), old.endpointUri(), old.endpointAuthorityId(),
                        "another-account", old.credentialSlot(), old.credentialRef(), old.resolverContractRef(),
                        old.audience()),
                new ResolvedModelBinding(old.modelSlot(), old.endpointUri(), "another-endpoint-authority",
                        old.accountId(), old.credentialSlot(), old.credentialRef(), old.resolverContractRef(),
                        old.audience()),
                new ResolvedModelBinding(old.modelSlot(), old.endpointUri(), old.endpointAuthorityId(),
                        old.accountId(), old.credentialSlot(),
                        new CredentialRef(old.credentialRef().authorityId(), "another-credential"),
                        old.resolverContractRef(), old.audience()));
        for (var variant : variants) {
            var changed = new ExecutionRegistration(original.releaseRef(), original.resourceBindings(),
                    Map.of("model1", variant), original.resolvedDefaults(), original.modelRoutes(),
                    original.toolRoutes());
            changed.validateRelease(release());
            assertThat(ExecutionRegistration.read(changed.bytes())).isEqualTo(changed);
            assertThat(changed.digest()).isNotEqualTo(original.digest());
            assertThat(DurableAgentBindingIdentity.create(draft.withExecutionRegistration(changed)).digest())
                    .isNotEqualTo(identity);
            assertThatThrownBy(() -> changed.validateSessionBinding(binding()))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> retained.withExecutionRegistration(changed))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void defaultsAndOriginalOperationNamespaceAreIncludedInRegisteredIdentity() throws Exception {
        var x = registration();
        var original = x.resolvedDefaults();
        var defaults = new SchemaContent(original.schemaId(), original.schemaRevision(), original.codecId(),
                new Blob("sha256:" + "d".repeat(64), 17, original.content().mediaType()));
        var changedDefaults = new ExecutionRegistration(x.releaseRef(), x.resourceBindings(), x.modelBindings(),
                defaults, x.modelRoutes(), x.toolRoutes());
        var route = (ExecutionRegistration.PgRefundRoute) x.toolRoutes().get("refund");
        var changedNamespace = replaceTools(x,
                Map.of("refund",
                        new ExecutionRegistration.PgRefundRoute(route.toolName(), route.contribution(),
                                route.runtimeImplementationRef(), route.resourceBindingId(), "other-business-namespace")));
        var draft = deployment(EffectKind.WRITE);
        var identities = List
            .of(x, changedDefaults, changedNamespace)
            .stream()
            .map(value -> DurableAgentBindingIdentity.create(draft.withExecutionRegistration(value)).digest())
            .toList();
        assertThat(identities).doesNotHaveDuplicates();
        assertThatThrownBy(() -> changedDefaults.validateSessionBinding(binding()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void actualBindingsCannotBeReplacedByWrongContributionImplementationOrEffectBranch() throws Exception {
        var x = registration();
        var draft = deployment(EffectKind.WRITE);
        var model = x.modelRoutes().get("model1");
        List<ExecutionRegistration.ModelRoute> wrong = List.of(new ExecutionRegistration.ModelRoute(ContributionIdentity.of("e"
                                + "xternal-provider", "1"), model.modelId(), model.runtimeImplementationRef()),
                new ExecutionRegistration.ModelRoute(model.contribution(), "other-model",
                        model.runtimeImplementationRef()),
                new ExecutionRegistration.ModelRoute(model.contribution(), model.modelId(), "sha256:" + "e".repeat(64)));
        for (var route : wrong) {
            var replaced = new ExecutionRegistration(x.releaseRef(), x.resourceBindings(), x.modelBindings(),
                    x.resolvedDefaults(), Map.of("model1", route), x.toolRoutes());
            assertThatThrownBy(() -> draft.withExecutionRegistration(replaced)).isInstanceOf(
                    IllegalArgumentException.class);
        }
        var originalTool = (ExecutionRegistration.PgRefundRoute) x.toolRoutes().get("refund");
        var wrongTools = List.of(new ExecutionRegistration.PgRefundRoute(originalTool.toolName(),
                        ContributionIdentity.of("other-tool-provider", "1"), originalTool.runtimeImplementationRef(),
                        originalTool.resourceBindingId(), originalTool.operationNamespace()),
                new ExecutionRegistration.PgRefundRoute(originalTool.toolName(), originalTool.contribution(),
                        "sha256:" + "e".repeat(64), originalTool.resourceBindingId(), originalTool.operationNamespace()));
        for (var toolRoute : wrongTools) {
            var replaced = replaceTools(x, Map.of("refund", toolRoute));
            assertThatThrownBy(() -> draft.withExecutionRegistration(replaced)).isInstanceOf(
                    IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> deployment(EffectKind.READ_ONLY).withExecutionRegistration(x))
            .isInstanceOf(IllegalArgumentException.class);
        var route = x.toolRoutes().get("refund");
        var read = replaceTools(x,
                Map.of("refund",
                        new ExecutionRegistration.ReadRoute(route.toolName(), route.contribution(),
                                route.runtimeImplementationRef(), route.resourceBindingId())));
        assertThatThrownBy(() -> draft.withExecutionRegistration(read)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsIncompleteOrAliasedActualRouteCoverageAndKeepsInputMapsImmutable() throws Exception {
        var x = registration();
        var models = new LinkedHashMap<>(x.modelBindings());
        var routes = new LinkedHashMap<>(x.modelRoutes());
        var copied = new ExecutionRegistration(x.releaseRef(), x.resourceBindings(), models, x.resolvedDefaults(),
                routes, x.toolRoutes());
        models.clear();
        routes.clear();
        assertThat(copied.modelRoutes()).hasSize(1);
        assertThatThrownBy(() -> copied.modelRoutes().clear()).isInstanceOf(UnsupportedOperationException.class);
        var missing = replaceTools(x, Map.of());
        assertThatThrownBy(() -> missing.validateRelease(release())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> deployment(EffectKind.WRITE).withExecutionRegistration(missing))
            .isInstanceOf(IllegalArgumentException.class);
        var route = x.toolRoutes().get("refund");
        assertThatThrownBy(() -> replaceTools(x, Map.of("other-name", route))).isInstanceOf(
                IllegalArgumentException.class);
        assertThatThrownBy(() -> replaceTools(x,
                Map.of("refund",
                        new ExecutionRegistration.PgRefundRoute(route.toolName(), route.contribution(),
                                route.runtimeImplementationRef(), "not-a-resource", "refund"))))
            .isInstanceOf(IllegalArgumentException.class);
    }

    private static ExecutionRegistration registration() throws IOException {
        return ExecutionRegistration.read(resource("execution-registration/registration.json"));
    }

    private static ReleaseManifest release() throws IOException {
        return ReleaseManifest.read(resource("material-v2/release.json"));
    }

    private static SessionBinding binding() throws IOException {
        return SessionBinding.read(resource("execution-registration/binding.json"));
    }

    private static byte[] resource(String name) throws IOException {
        try (var stream = ExecutionRegistrationTest.class.getResourceAsStream("/" + name)) {
            if (stream == null) {
                throw new IOException("Missing test resource");
            }
            return stream.readAllBytes();
        }
    }

    private static ExecutionRegistration replaceTools(ExecutionRegistration x,
            Map<String, ExecutionRegistration.ToolRoute> routes) {
        return new ExecutionRegistration(x.releaseRef(), x.resourceBindings(), x.modelBindings(), x.resolvedDefaults(),
                x.modelRoutes(), routes);
    }

    private static ExecutionRegistration endpoint(ExecutionRegistration x, String endpoint) {
        var old = x.modelBindings().get("model1");
        var model = new ResolvedModelBinding(old.modelSlot(), endpoint, old.endpointAuthorityId(), old.accountId(),
                old.credentialSlot(), old.credentialRef(), old.resolverContractRef(), old.audience());
        return new ExecutionRegistration(x.releaseRef(), x.resourceBindings(), Map.of("model1", model),
                x.resolvedDefaults(), x.modelRoutes(), x.toolRoutes());
    }

    private static DurableAgentDeployment deployment(EffectKind kind) {
        var model = new ScriptedModel("model");
        var tool = new Tool(ToolSpec
            .builder("refund")
            .description("Test association only")
            .inputSchema("{\"type\":\"object\"}")
            .build(), kind, Duration.ofSeconds(1), (call, context) -> CompletableFuture.completedFuture(ToolResult.success(
                "unused")));
        var agent = Agent
            .builder()
            .id("registered")
            .version("1")
            .instructions("Test association")
            .model(model)
            .tool(tool)
            .build();
        var binding = DurableToolBinding.reconcile(new ResolvedTool(ContributionIdentity.of("harness.agent:registered",
                        "1"), tool), "b".repeat(64), EffectRecoveryPlan.reconcile(1, 3, Duration.ofMillis(1),
                Duration.ofMinutes(5)), (call, context) -> ToolResult.success("unused"), (call, context) -> new EffectReconcileOutcome.ConfirmedResult<>(ToolResult.success(
                "unused")));
        return new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(binding),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
    }
}
