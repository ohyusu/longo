package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.postgres.PostgresContextRetrievalBindings;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.harness.context.ContextRetrievalBinding;
import io.github.ohyusu.longo.harness.session.ContextOptions;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.PostgresManagedRefundRuntime;
import io.github.ohyusu.longo.durable.session.SessionBindingResolver;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.protocol.decode.ProfileReaderV1;
import io.github.ohyusu.longo.service.PublishedRelease;
import io.github.ohyusu.longo.service.RegisteredManagedExecutionHost;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/**
 * Actual publication/class closure and read handles, without SQL or native-execution authority.
 * This checks registration/CREATE preparation boundaries; the external package consumer owns execution qualification.
 */
class RegisteredManagedExecutionHostTest {
    private static final Instant CREATED = Instant.parse("2026-10-25T00:00:00Z");
    private static final AtomicInteger databaseCalls = new AtomicInteger();
    private static PublishedRelease legacy, registered;
    private static DurableAgentDeployment deployment;
    private static RegisteredManagedExecutionHost.Assembly assembly;
    private static EffectiveProfile readProfile, approvalProfile;

    @BeforeAll
    static void actualPublication() throws Exception {
        DataSource database = (DataSource) Proxy.newProxyInstance(RegisteredManagedExecutionHostTest.class
            .getClassLoader(), new Class<?>[] {DataSource.class}, (proxy, method, arguments) -> {
            databaseCalls.incrementAndGet();
            throw new AssertionError("No SQL authority belongs to this registration component");
        });
        ManagedV1Fixture fixture = new ManagedV1Fixture(database);
        ManagedV1Publication author = new ManagedV1Publication();
        legacy = author.publish(fixture);
        registered = author.publish(fixture, (release, draft) -> {
            deployment = draft.withExecutionRegistration(registration(release, draft));
            return deployment;
        });
        assembly = RegisteredManagedExecutionHost.create(List.of(registered));
        readProfile = profile("/managed-v1/profile-template.value.json");
        approvalProfile = profile("/managed-v2/profile-template.value.json");
    }

    @Test
    void sourceOnlyHostPreparesOriginalBindingAndRequirementFromItsActualReadPublication() {
        ReleaseManifest release = ReleaseManifest.read(registered.manifest(), registered.releaseRef());
        String binding = DurableAgentBindingIdentity.create(deployment).digest();
        TrustedOwner owner = owner(true);
        SessionBindingResolver.Prepared prepared = assembly
            .host()
            .prepareSession(owner, release, binding, readProfile);
        SessionBinding frozen = prepared.bind(SessionRef.of("registered-session-scope", "registered-session"), CREATED);
        assertThat(assembly.runtime()).isNotInstanceOf(PostgresManagedRefundRuntime.class);
        assertThat(assembly.runtime().releaseRefs()).containsExactly(registered.releaseRef());
        assertThatCode(() -> assembly.runtime().validateDeployment(deployment)).doesNotThrowAnyException();
        for (var tool : deployment.tools()) {
            assertThat(assembly.runtime().requiresApproval(tool)).isFalse();
        }
        assertThat(prepared.executionRegistration().digest())
            .isEqualTo(deployment.executionRegistration().orElseThrow().digest());
        assertThat(prepared.executionRequirement().digest())
            .isEqualTo(assembly.runtime().executionRequirement(deployment).digest());
        assertThat(frozen.releaseRef()).isEqualTo(registered.releaseRef());
        assertThat(frozen.effectiveProfileDigest()).isEqualTo(readProfile.digest());
        assertThatCode(() -> assembly.host().verifySessionBinding(frozen, prepared.executionRegistration()))
            .doesNotThrowAnyException();
        var refs = prepared.blocks().stream().map(SessionBindingResolver.Block::digest).toList();
        assertThat(refs)
            .contains(registered.releaseRef(), prepared.executionRegistration().digest(),
                    prepared.executionRequirement().digest());
        assertThat(refs)
            .doesNotContainAnyElementsOf(release
                .executionArtifacts()
                .classpath()
                .stream()
                .map(a -> a.content().digest())
                .toList());
        assertThat(databaseCalls).hasValue(0);
    }

    @Test
    void originalBindingCannotBeReboundToDifferentDeclaredHandlesAndCurrentCreatePermissionStillApplies() {
        ReleaseManifest release = ReleaseManifest.read(registered.manifest(), registered.releaseRef());
        ExecutionRegistration original = deployment.executionRegistration().orElseThrow();
        var resource = original.resourceBindings().get("orders");
        var changedResource = new ResourceBinding(resource.resourceSlot(), resource.targetAuthorityId(),
                resource.tenantId(), resource.applicationId(), "different-account", resource.namespace(),
                resource.credentialSlot(), resource.credentialRef(), resource.resolverContractRef(), resource.audience());
        var changed = new ExecutionRegistration(original.releaseRef(), Map.of("orders", changedResource),
                original.modelBindings(), original.resolvedDefaults(), original.modelRoutes(), original.toolRoutes());
        var different = new SessionBinding(SessionRef.of("registered-session-scope", "registered-session"),
                release.digest(), changed.resourceBindings(), changed.modelBindings(), readProfile.digest(),
                changed.resolvedDefaults(), CREATED);
        assertThatThrownBy(() -> deployment.withExecutionRegistration(changed))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("Execution registration is immutable");
        assertThat(deployment.executionRegistration().orElseThrow().digest()).isEqualTo(original.digest());
        assertThatThrownBy(() -> assembly.host().verifySessionBinding(different, changed))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> assembly
            .host()
            .prepareSession(owner(false), release, DurableAgentBindingIdentity.create(deployment).digest(), readProfile))
            .isInstanceOf(SessionAuthorityException.class);
        assertThat(databaseCalls).hasValue(0);
    }

    @Test
    void legacyAndApprovalCapabilitiesCannotSilentlyBecomeSourceOnlyRegisteredExecution() {
        assertThatThrownBy(() -> RegisteredManagedExecutionHost.create(List.of(legacy)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RegisteredManagedExecutionHost.create(List.of(registered, registered)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> assembly
            .host()
            .prepareSession(owner(true), assembly.host().publication(registered.releaseRef()),
                    DurableAgentBindingIdentity.create(deployment).digest(), approvalProfile))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> assembly
            .runtime()
            .prepare(owner(true), registered.releaseRef(), DurableAgentBindingIdentity.create(deployment).digest(),
                    readProfile))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("bound before workers start");
        assertThat(databaseCalls).hasValue(0);
    }

    @Test
    void retrievalOptInSuppliesDeferredOriginalControllerWithoutStartingSourcesOrSql() {
        var reads = new AtomicInteger();
        var source = new ContextRetrievalBinding("source", "source-v1",
                query -> true, query -> {
                    reads.incrementAndGet();
                    return CompletableFuture.completedFuture(List.of());
                }, (query, document) -> true, (query, document) -> 1);
        var policy = new ContextOptions.RetrievalPolicy(
                "policy", "policy-v1", List.of(source), ignored -> true);
        var bindings = new PostgresContextRetrievalBindings(
                List.of(policy), ignored -> true, Duration.ofMinutes(1));
        var enabled = RegisteredManagedExecutionHost.create(List.of(registered), bindings);
        assertThat(enabled.runtime().contextController()).isPresent();
        assertThat(assembly.runtime().contextController()).isEmpty();
        assertThat(enabled.publications()).isEqualTo(assembly.publications());
        assertThat(enabled.runtime().executionRequirement(deployment))
                .isEqualTo(assembly.runtime().executionRequirement(deployment));
        assertThatThrownBy(() -> enabled.runtime().contextController().orElseThrow().load(null, null, null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("not assembled");
        assertThat(reads).hasValue(0);
        assertThat(databaseCalls).hasValue(0);
    }

    private static ExecutionRegistration registration(ReleaseManifest release, DurableAgentDeployment draft) {
        var modelCredential = release.credentialSlots().get("model-fixture");
        var readCredential = release.credentialSlots().get("database-fixture");
        var model = new ResolvedModelBinding("managed-v1-test-model", "in-process:managed-v1-test-model",
                "fixture-model", "fixture-account", "model-fixture", new CredentialRef("fixture-credentials", "model"),
                modelCredential.resolverContract().content().digest(), modelCredential.audience());
        var resource = new ResourceBinding("orders", "fixture-source", "tenant", "application", "fixture-account",
                "orders", "database-fixture", new CredentialRef("fixture-credentials", "orders"),
                readCredential.resolverContract().content().digest(), readCredential.audience());
        var actualModel = draft.models().get(0);
        Map<String, ExecutionRegistration.ToolRoute> tools = new LinkedHashMap<>();
        draft
            .tools()
            .forEach(actual -> tools.put(actual.toolName(),
                    new ExecutionRegistration.ReadRoute(actual.toolName(), actual.tool().provider(),
                            "sha256:" + actual.implementationDigest(), "orders")));
        return new ExecutionRegistration(release.digest(), Map.of("orders", resource),
                Map.of("managed-v1-test-model", model), release.policies().context().configuration(),
                Map.of("managed-v1-test-model",
                        new ExecutionRegistration.ModelRoute(actualModel.model().provider(),
                                actualModel.model().modelId(), "sha256:" + actualModel.implementationDigest())), tools);
    }

    private static TrustedOwner owner(boolean allowed) {
        return new TrustedOwner(new CommandIntentInput.IntentActor("fixture-iam", "owner",
                CommandIntentInput.ActorKind.HUMAN), "sha256:" + "2".repeat(64), action -> allowed);
    }

    @SuppressWarnings("unchecked")
    private static EffectiveProfile profile(String resource) throws Exception {
        try (InputStream input = RegisteredManagedExecutionHostTest.class.getResourceAsStream(resource)) {
            if (input == null) {
                throw new IllegalStateException("Missing original profile fixture");
            }
            Map<String, Object> value = JsonMapper.builder().build().readValue(input.readAllBytes(), Map.class);
            byte[] bytes = ManagedV1Publication.canonical(value);
            return ProfileReaderV1.readEffective(ManagedV1Publication.canonical(Map.of("value", value, "digest",
                            "sha256:" + EvidenceDigests.sha256(bytes))), 1_048_576);
        }
    }
}
