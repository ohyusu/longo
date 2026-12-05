package io.github.ohyusu.longo.durable.material;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.business.BusinessOperation;
import io.github.ohyusu.longo.durable.business.BusinessProof;
import io.github.ohyusu.longo.durable.business.BusinessToolBindings;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

/**
 * Declaration and association contracts for the generic business WRITE branch.
 * Uses the public permanent-receipt binding, but does not claim Managed publication,
 * approval adoption, target atomicity or PostgreSQL recovery qualification.
 */
class ManagedBusinessRegistrationContractTest {

    private static final String INPUT = "{\"invoice\":\"发票\",\"amount\":120}";
    private static final String BUSINESS_SCOPE = "merchant-ledger";

    @Test
    void originalDeclarationClosesAroundPublicPermanentReceiptBinding() throws Exception {
        Fixture fixture = fixture();
        fixture.registration().validateRelease(fixture.release());
        fixture.registration().validateSessionBinding(fixture.session());
        fixture.registration().validateDeployment(deployment(EffectKind.WRITE, 1, false));

        assertThat(ReleaseManifest.read(fixture.release().bytes())).isEqualTo(fixture.release());
        assertThat(ExecutionRegistration.read(fixture.registration().bytes())).isEqualTo(fixture.registration());

        PreparedBusinessOperation prepared = prepared(fixture, fixture.target(), BUSINESS_SCOPE, INPUT);
        MaterialJoins.businessTarget(prepared, fixture.session(), fixture.release());
        assertThat(PreparedOperations.read(prepared.bytes(), prepared.digest())).isEqualTo(prepared);
        assertThat(prepared.source().releaseRef()).isEqualTo(fixture.release().digest());
        assertThat(prepared.source().sessionBindingRef()).isEqualTo(fixture.session().digest());
    }

    @Test
    void businessRouteRefusesReadEffectManualRecoveryAndAutomaticRedispatch() throws Exception {
        Fixture fixture = fixture();
        fixture.registration().validateDeployment(deployment(EffectKind.WRITE, 1, false));

        assertThatThrownBy(() -> fixture.registration().validateDeployment(
                deployment(EffectKind.READ_ONLY, 1, false))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fixture.registration().validateDeployment(
                deployment(EffectKind.WRITE, 1, true))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> fixture.registration().validateDeployment(
                deployment(EffectKind.WRITE, 2, false))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void preparationBindsExactJsonBytesAndOriginalReceiptIntent() throws Exception {
        Fixture fixture = fixture();
        PreparedBusinessOperation original = prepared(fixture, fixture.target(), BUSINESS_SCOPE, INPUT);
        assertThat(original.source().sourceInput().content().byteLength())
                .isEqualTo(INPUT.getBytes(StandardCharsets.UTF_8).length);

        String changed = INPUT.replace("120", "121");
        assertThatThrownBy(() -> new PreparedBusinessOperation(original.source(), original.resource(),
                original.operation(), changed)).isInstanceOf(IllegalArgumentException.class);

        // Replacing the blob as well must still fail against the originally frozen business intent.
        PreparedOperationSource changedSource = source(fixture, changed);
        assertThatThrownBy(() -> new PreparedBusinessOperation(changedSource, original.resource(),
                original.operation(), changed)).isInstanceOf(IllegalArgumentException.class);

        PreparedBusinessOperation spaced = prepared(fixture, fixture.target(), BUSINESS_SCOPE, " " + INPUT);
        assertThat(spaced.operation().intentDigest()).isNotEqualTo(original.operation().intentDigest());
        assertThat(spaced.digest()).isNotEqualTo(original.digest());

        assertThatThrownBy(() -> prepared(fixture, fixture.target(), BUSINESS_SCOPE, "{\"amount\":"))
                .isInstanceOf(IllegalArgumentException.class);
        String tooManyUtf8Bytes = "{\"note\":\"" + "界".repeat(PreparedBusinessOperation.MAX_INPUT_BYTES / 3 + 1) + "\"}";
        assertThat(tooManyUtf8Bytes.length()).isLessThan(PreparedBusinessOperation.MAX_INPUT_BYTES);
        assertThatThrownBy(() -> prepared(fixture, fixture.target(), BUSINESS_SCOPE, tooManyUtf8Bytes))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void originalTargetReceiptNamespaceAndCredentialCannotBeRetargeted() throws Exception {
        Fixture fixture = fixture();
        MaterialJoins.businessTarget(prepared(fixture, fixture.target(), BUSINESS_SCOPE, INPUT),
                fixture.session(), fixture.release());

        TargetResource original = fixture.target();
        TargetResource otherResource = new TargetResource(original.targetAuthorityId(), original.tenantId(),
                original.applicationId(), original.accountId(), original.namespace(), original.kind(), "order-other");
        assertThatThrownBy(() -> MaterialJoins.businessTarget(
                prepared(fixture, otherResource, BUSINESS_SCOPE, INPUT), fixture.session(), fixture.release()))
                .isInstanceOf(IllegalArgumentException.class);

        TargetResource otherTenant = new TargetResource(original.targetAuthorityId(), "tenant-other",
                original.applicationId(), original.accountId(), original.namespace(), original.kind(), original.resourceId());
        assertThatThrownBy(() -> MaterialJoins.businessTarget(
                prepared(fixture, otherTenant, BUSINESS_SCOPE, INPUT), fixture.session(), fixture.release()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> MaterialJoins.businessTarget(
                prepared(fixture, original, "other-ledger", INPUT), fixture.session(), fixture.release()))
                .isInstanceOf(IllegalArgumentException.class);

        BusinessResourceContract contract = fixture.resourceContract();
        ReleaseManifest wrongCredential = release(fixture.release(), fixture.tool(), new BusinessResourceContract(
                contract.resolver(), contract.contract(), "model", contract.resourceKind(), contract.resourceId(),
                contract.businessScope()));
        assertThatThrownBy(() -> registration(fixture.registration(), wrongCredential).validateRelease(wrongCredential))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void originalRegistrationRejectsNewQueryVersionAndReceiptNamespace() throws Exception {
        Fixture fixture = fixture();
        BusinessToolBinding original = fixture.tool();
        ImplementationDescriptor query = original.queryImplementation();
        BusinessToolBinding changedQuery = new BusinessToolBinding(original.contract(), original.implementation(),
                original.prepareImplementation(), new ImplementationDescriptor(query.artifactId(), "example.NewQuery", query.abi()),
                original.inputSchema(), original.outputSchema(), original.resourceSlot(), original.credentialSlot());
        ReleaseManifest nextRelease = release(fixture.release(), changedQuery, fixture.resourceContract());
        assertThat(nextRelease.digest()).isNotEqualTo(fixture.release().digest());
        assertThatThrownBy(() -> fixture.registration().validateRelease(nextRelease))
                .isInstanceOf(IllegalArgumentException.class);

        // A self-consistent new registration is still not the original Session registration.
        ExecutionRegistration nextRegistration = registration(fixture.registration(), nextRelease);
        nextRegistration.validateRelease(nextRelease);
        assertThatThrownBy(() -> nextRegistration.validateSessionBinding(fixture.session()))
                .isInstanceOf(IllegalArgumentException.class);

        BusinessResourceContract resource = fixture.resourceContract();
        ReleaseManifest nextScope = release(fixture.release(), original, new BusinessResourceContract(
                resource.resolver(), resource.contract(), resource.credentialSlot(), resource.resourceKind(),
                resource.resourceId(), "another-ledger"));
        assertThat(nextScope.digest()).isNotEqualTo(fixture.release().digest());
        assertThatThrownBy(() -> fixture.registration().validateRelease(nextScope))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void preparedParserRejectsBranchDowngradeAndUnknownExecutionFields() throws Exception {
        Fixture fixture = fixture();
        PreparedBusinessOperation prepared = prepared(fixture, fixture.target(), BUSINESS_SCOPE, INPUT);
        assertThat(PreparedOperations.read(prepared.bytes(), prepared.digest())).isEqualTo(prepared);

        for (Map.Entry<String, Object> replacement : Map.<String, Object>of(
                "kind", "PG_REFUND_EXACT",
                "effectKind", "READ_ONLY",
                "recoveryKind", "RETRY",
                "executorClass", "example.UntrustedExecutor").entrySet()) {
            Map<String, Object> fields = new LinkedHashMap<>(prepared.fields());
            fields.put(replacement.getKey(), replacement.getValue());
            byte[] canonical = MaterialValues.encode(fields).bytes();
            assertThatThrownBy(() -> PreparedOperations.read(canonical, null))
                    .as("must reject %s", replacement.getKey())
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static Fixture fixture() throws IOException {
        ReleaseManifest base = ReleaseManifest.read(resource("material-v2/release.json"));
        ExecutionRegistration registered = ExecutionRegistration.read(resource("execution-registration/registration.json"));
        SessionBinding originalSession = SessionBinding.read(resource("execution-registration/binding.json"));
        PgWriteToolBinding oldTool = (PgWriteToolBinding) base.toolBindings().get("refund");
        PgResourceContract oldResource = (PgResourceContract) base.resourceContracts().get("orders");
        BusinessToolBinding tool = new BusinessToolBinding(oldTool.contract(), oldTool.implementation(),
                oldTool.prepareImplementation(), oldTool.queryImplementation(), oldTool.inputSchema(), oldTool.outputSchema(),
                oldTool.resourceSlot(), oldTool.credentialSlot());
        ResourceBinding resolved = registered.resourceBindings().get("orders");
        TargetResource target = TargetResource.order(resolved.targetAuthorityId(), resolved.tenantId(),
                resolved.applicationId(), resolved.accountId(), resolved.namespace(), "order-1");
        BusinessResourceContract contract = new BusinessResourceContract(oldResource.resolver(), oldResource.contract(),
                oldResource.credentialSlot(), target.kind(), target.resourceId(), BUSINESS_SCOPE);
        ReleaseManifest release = release(base, tool, contract);
        ExecutionRegistration registration = registration(registered, release);
        SessionBinding session = new SessionBinding(originalSession.sessionRef(), release.digest(),
                registration.resourceBindings(), registration.modelBindings(), originalSession.effectiveProfileDigest(),
                registration.resolvedDefaults(), originalSession.boundAt());
        return new Fixture(release, registration, session, tool, contract, target);
    }

    private static ReleaseManifest release(ReleaseManifest original, BusinessToolBinding tool,
            BusinessResourceContract resource) {
        return new ReleaseManifest(original.definition(), original.executionArtifacts(), original.modelBindings(),
                Map.of("refund", tool), original.policies(), original.codecs(), original.runtimeContract(),
                Map.of("orders", resource), original.credentialSlots());
    }

    private static ExecutionRegistration registration(ExecutionRegistration original, ReleaseManifest release) {
        ExecutionRegistration.ToolRoute old = original.toolRoutes().get("refund");
        return new ExecutionRegistration(release.digest(), original.resourceBindings(), original.modelBindings(),
                original.resolvedDefaults(), original.modelRoutes(), Map.of("refund", new ExecutionRegistration.BusinessRoute(
                old.toolName(), old.contribution(), old.runtimeImplementationRef(), old.resourceBindingId())));
    }

    private static PreparedBusinessOperation prepared(Fixture fixture, TargetResource target, String scope, String input)
            throws IOException {
        BusinessOperation operation = new BusinessOperation(scope, target.resourceId(), "invoice-2026-001",
                BusinessOperation.digest(scope, target.resourceId(), "invoice-2026-001", "refund", "Json", input));
        return new PreparedBusinessOperation(source(fixture, input), target, operation, input);
    }

    private static PreparedOperationSource source(Fixture fixture, String input) throws IOException {
        PreparedOperationSource old = PreparedCall.read(resource("material-v2/prepared.json")).source();
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
        SchemaContent oldInput = old.sourceInput();
        SchemaContent exactInput = new SchemaContent(oldInput.schemaId(), oldInput.schemaRevision(), oldInput.codecId(),
                new Blob(sha256(bytes), bytes.length, oldInput.content().mediaType()));
        return new PreparedOperationSource(old.turnRef(), old.submitCommandRef(), old.occurrenceRef(), old.stepMaterialRef(),
                old.commandTrustRef(), fixture.session().digest(), fixture.release().digest(), old.sourceToolCallId(),
                "refund", exactInput, "orders", old.approvalPolicyRef(), old.preparedAt(), old.expiresAt(),
                old.sourceVisibilityRevision());
    }

    private static DurableAgentDeployment deployment(EffectKind effect, int attempts, boolean manual) {
        Tool tool = new Tool(ToolSpec.builder("refund").description("Business registration contract")
                .inputSchema("{\"type\":\"object\"}").build(), effect, Duration.ofSeconds(1),
                (invocation, context) -> CompletableFuture.completedFuture(ToolResult.success("unused")));
        Agent agent = Agent.builder().id("registered").version("1").instructions("Association only")
                .model(new ScriptedModel("model")).tool(tool).build();
        ResolvedTool resolved = new ResolvedTool(ContributionIdentity.of("harness.agent:registered", "1"), tool);
        DurableToolBinding binding = manual
                ? DurableToolBinding.manual(resolved, "b".repeat(64),
                    (invocation, context) -> { throw new AssertionError("Registration must not execute"); })
                : BusinessToolBindings.permanentReceipt(resolved, "b".repeat(64),
                    EffectRecoveryPlan.reconcile(attempts, 3, Duration.ofMillis(1), Duration.ofMinutes(5)),
                    invocation -> BusinessOperation.of(BUSINESS_SCOPE, "order-1", "invoice-2026-001", invocation),
                    operation -> true, new BusinessToolBindings.BusinessTarget() {
                        @Override
                        public ToolResult execute(BusinessOperation operation, ToolInvocation invocation,
                                DurableEffectContext context) {
                            throw new AssertionError("Registration must not execute");
                        }

                        @Override
                        public BusinessProof query(BusinessOperation operation, DurableEffectContext context) {
                            throw new AssertionError("Registration must not query");
                        }
                    }, (invocation, proof) -> { throw new AssertionError("Registration must not report conflict"); });
        return new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(binding),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
    }

    private static byte[] resource(String name) throws IOException {
        try (var stream = ManagedBusinessRegistrationContractTest.class.getResourceAsStream("/" + name)) {
            if (stream == null) throw new IOException("Missing test resource: " + name);
            return stream.readAllBytes();
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private record Fixture(ReleaseManifest release, ExecutionRegistration registration, SessionBinding session,
            BusinessToolBinding tool, BusinessResourceContract resourceContract, TargetResource target) {}
}
