package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import io.github.ohyusu.longo.service.application.release.PreparedRelease;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority;
import io.github.ohyusu.longo.durable.business.PostgresRefundDatabaseAccess;
import io.github.ohyusu.longo.durable.business.PostgresRefundDeployment;
import io.github.ohyusu.longo.durable.business.PostgresRefundToolContract;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.openai.OpenAiResponsesModel;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.RegisteredManagedRefundHost;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;

/**
 * Optional strong example: real authorized SQL reads, native approval, and the existing fixed refund authority.
 */
public final class OrdersDefinition implements AutoCloseable {
    public static final String AGENT_ID = "managed-orders";
    public static final String MODEL_BINDING = "orders-model";
    public static final String MODEL_CREDENTIAL = "model-slot";
    public static final String MODEL_AUDIENCE = "openai-responses";
    public static final String READ_TOOL = "lookup_order";
    public static final String REFUND_TOOL = "refund_order";
    public static final String READ_RESOURCE = "orders-read";
    public static final String REFUND_RESOURCE = "orders";
    public static final String READ_CREDENTIAL = "order-read-slot";
    public static final String REFUND_CREDENTIAL = "refund-slot";
    public static final String READ_AUDIENCE = "order-read";
    public static final String REFUND_AUDIENCE = "refund-target";
    public static final String RESOURCE_NAMESPACE = "orders";
    public static final String SESSION_DEFAULTS_SCHEMA = "cfa.example.orders-session-defaults/v1";
    public static final String RUNTIME_ENVIRONMENT_SCHEMA = "cfa.example.orders-runtime-environment/v1";
    public static final String RUNTIME_ENVIRONMENT_CODEC = "runtime-environment";
    public static final String READ_SQL =
            """
            SELECT o.order_id, o.refundable_minor, o.version, o.currency
            FROM cfa_refund.orders o
            WHERE o.authority_id=? AND o.tenant_id=? AND o.application_id=? AND o.account_id=? AND o.order_id=?
              AND EXISTS (SELECT 1 FROM cfa_refund.permission_grant p
                WHERE p.authority_id=o.authority_id AND p.tenant_id=o.tenant_id AND p.application_id=o.application_id
                  AND p.account_id=o.account_id AND p.currency=o.currency
                  AND p.issuer_id=? AND p.subject_id=? AND p.subject_kind=?
                  AND p.action='REFUND_DISCLOSE' AND p.enabled)
            """;
    private final ModelResources modelResources;
    private final RegisteredManagedRefundHost.Registration registration;

    private OrdersDefinition(ModelResources modelResources, RegisteredManagedRefundHost.Registration registration) {
        this.modelResources = modelResources;
        this.registration = registration;
    }

    public static OrdersDefinition open(PreparedRelease prepared, OrderedRuntimeArtifacts actual,
            DataSource targetBroker, PostgresRefundAuthority target, PostgresRefundDeployment.Binding targetDeployment,
            ActorRef executor, SecurityAuthority security, FileRetainedContent content, MeasuredRuntime measured,
            RuntimeQualificationReader qualifications, String compatibilityRef, String modelApiKey) {
        Objects.requireNonNull(targetBroker);
        Objects.requireNonNull(targetDeployment);
        Objects.requireNonNull(executor);
        if (executor.kind() != ActorRef.Kind.SERVICE) {
            throw new IllegalArgumentException("Service executor required");
        }
        OrdersReleaseSpec spec = OrdersReleaseSpec.read(prepared.definitionBytes());
        actual.requireMatches(prepared.manifest());
        if (!Arrays.equals(OrdersReleaseAuthor.prepare(spec, actual).manifest().bytes(), prepared.manifest().bytes())) {
            throw new IllegalArgumentException("Orders publication differs from its actual definition and artifacts");
        }
        ReleaseManifest release = prepared.manifest();
        var refundSlot = release.credentialSlots().get(REFUND_CREDENTIAL);
        ResourceBinding refund =
                target.resourceBinding(REFUND_RESOURCE, refundSlot.resolverContract().content().digest());
        ResourceBinding expected = new ResourceBinding(REFUND_RESOURCE, spec.target().authorityId(),
                spec.target().tenantId(), spec.target().applicationId(), spec.accountId(), RESOURCE_NAMESPACE,
                REFUND_CREDENTIAL, spec.targetBroker(), refundSlot.resolverContract().content().digest(),
                REFUND_AUDIENCE);
        if (!refund.equals(expected)) {
            throw new IllegalArgumentException("Actual target differs from original Release");
        }
        ModelResources owned = ModelResources.open(spec.model(), spec.modelResponseWindowMillis(),
                prepared.manifest().digest(), modelApiKey);
        try {
            String application = actual.artifact(OrdersDefinition.class).content().digest().substring(7);
            Tool read = Tool
                .builder(READ_TOOL)
                .description("Read the current authorized order balance, version and currency")
                .effect(EffectKind.READ_ONLY)
                .timeout(Duration.ofMillis(spec.toolTimeoutMillis()))
                .inputSchema(new String(readInputSchemaBytes(), StandardCharsets.UTF_8))
                .outputSchema(new String(readOutputSchemaBytes(), StandardCharsets.UTF_8))
                .synchronous((invocation, context) -> {
                    throw new IllegalStateException("Managed native dispatch required");
                })
                .build();
            Tool write = Tool
                .builder(REFUND_TOOL)
                .description("Propose an exact refund of the original submitted request")
                .effect(EffectKind.WRITE)
                .timeout(Duration.ofMillis(spec.toolTimeoutMillis()))
                .inputSchema(PostgresRefundToolContract.inputSchema())
                .outputSchema(PostgresRefundToolContract.outputSchema())
                .synchronous((invocation, context) -> {
                    throw new IllegalStateException("Managed native dispatch required");
                })
                .build();
            Agent agent = Agent
                .builder()
                .id(AGENT_ID)
                .version(spec.definitionVersion())
                .instructions(spec.instructions())
                .model(owned.model)
                .tool(read)
                .tool(write)
                .build();
            ContributionIdentity provider =
                    ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
            DurableModelBinding model = DurableModelBinding
                .agentDefault(agent, actual.artifact(OpenAiResponsesModel.class).content().digest().substring(7))
                .withResponseWindow(Duration.ofMillis(spec.modelResponseWindowMillis()));
            DurableToolBinding readBinding = DurableToolBinding.manual(new ResolvedTool(provider, read), application, (
                                                                                                                              invocation,
                                                                                                                              attempt
                                                                                                                      ) -> lookup(spec,
                    targetBroker, targetDeployment, executor, invocation, attempt.deadline()));
            var readSlot = release.credentialSlots().get(READ_CREDENTIAL);
            ResourceBinding readResource = new ResourceBinding(READ_RESOURCE, spec.target().authorityId(),
                    spec.target().tenantId(), spec.target().applicationId(), spec.accountId(), RESOURCE_NAMESPACE,
                    READ_CREDENTIAL, spec.targetBroker(), readSlot.resolverContract().content().digest(), READ_AUDIENCE);
            var modelSlot = release.credentialSlots().get(MODEL_CREDENTIAL);
            ResolvedModelBinding modelResolution = new ResolvedModelBinding(MODEL_BINDING, spec.model().endpointUri(),
                    spec.model().endpointAuthorityId(), spec.model().accountId(), MODEL_CREDENTIAL,
                    spec.model().credential(), modelSlot.resolverContract().content().digest(), MODEL_AUDIENCE);
            var config = new RegisteredManagedRefundHost.Configuration(spec.source(), security, executor, content,
                    measured, qualifications, compatibilityRef, release.policies().context().configuration(),
                    Map.of(READ_RESOURCE, readResource, REFUND_RESOURCE, refund),
                    List.of(
                            new RegisteredManagedRefundHost.ModelRegistration(MODEL_BINDING, modelResolution, resolved -> {
                                if (!resolved.equals(modelResolution)) {
                                    throw new IllegalArgumentException("Model resolution changed");
                                }
                                return model;
                            })),
                    List.of(
                            new RegisteredManagedRefundHost.ReadRegistration(READ_TOOL, READ_RESOURCE,
                                    resolved -> {
                                        if (!resolved.equals(readResource)) {
                                            throw new IllegalArgumentException("Read resource changed");
                                        }
                                        return readBinding;
                                    },
                                    (original, frozen) -> {
                                        try {
                                            String orderId = orderId(original.sourceCall().input().raw());
                                            return Optional.of(
                                                    TargetResource.order(frozen.targetAuthorityId(), frozen.tenantId(),
                                                            frozen.applicationId(), frozen.accountId(),
                                                            frozen.namespace(), orderId));
                                        } catch (IllegalArgumentException invalid) {
                                            return Optional.empty();
                                        }
                                    })),
                    List.of(
                            new ManagedRefundHost.ToolLink(REFUND_TOOL, provider, application, REFUND_TOOL,
                                    REFUND_RESOURCE, spec.operationNamespace())));
            AtomicBoolean bound = new AtomicBoolean();
            var registration =
                    new RegisteredManagedRefundHost.Registration(release, prepared.closure(), config, bindings -> {
                if (!bound.compareAndSet(false, true) || bindings.models().get(MODEL_BINDING) != model
                        || bindings.reads().get(READ_TOOL) != readBinding) {
                    throw new IllegalStateException("Exact application handles may be bound once");
                }
                String policyDigest = EvidenceDigests.sha256(ReleaseAuthoring.json(Map.of("implementationRef",
                        "sha256:" + application, "releaseRef", release.digest(), "policy",
                        "REQUIRE_EXACT_WRITE_APPROVAL")));
                DurableAgentHostPolicy policy = new DurableAgentHostPolicy(Optional.of(context -> CompletableFuture.completedFuture(
                                context.tool().effectKind() == EffectKind.READ_ONLY
                                ? DurableToolAdmissionDecision.accept()
                                : DurableToolAdmissionDecision.requireApproval("refund.approval-required",
                                        "Approve the exact prepared refund", "approval",
                                        Instant.now().plusMillis(spec.approvalWindowMillis()).truncatedTo(
                                                ChronoUnit.MILLIS)))), Optional.empty(), policyDigest);
                return new DurableAgentDeployment(agent, AgentHarness.builder().build(), application, List.of(model),
                        List.of(readBinding,
                                DurableToolBinding.reconcile(new ResolvedTool(provider, write), application,
                                        EffectRecoveryPlan.reconcile(1, 3, Duration.ofSeconds(2), Duration.ofSeconds(30)),
                                        bindings.runtime(), bindings.runtime())), policy);
            });
            return new OrdersDefinition(owned, registration);
        } catch (RuntimeException | Error failure) {
            try {
                owned.close();
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    public RegisteredManagedRefundHost.Registration registration() {
        return registration;
    }

    @Override
    public void close() {
        modelResources.close();
    }

    private static int timeoutSeconds(long remainingMillis) {
        return (int) Math.max(1, Math.min(300, (remainingMillis + 999) / 1000));
    }

    private static ToolResult expiredRead() {
        return ToolResult.failure("order.deadline", "Read deadline elapsed before query");
    }

    static ToolResult lookup(OrdersReleaseSpec spec, DataSource database,
            PostgresRefundDeployment.Binding binding, ActorRef executor, ToolInvocation invocation, Instant deadline) {
        String orderId;
        try {
            if (!READ_TOOL.equals(invocation.toolName())) {
                throw new IllegalArgumentException();
            }
            orderId = orderId(invocation.input().raw());
        } catch (IllegalArgumentException invalid) {
            return ToolResult.failure("order.invalid-input", "Invalid order request");
        }
        Instant localDeadline = Instant.now().plusMillis(spec.toolTimeoutMillis());
        Instant end = deadline.isBefore(localDeadline) ? deadline : localDeadline;
        if (!Instant.now().isBefore(end)) return expiredRead();
        Connection connection = null;
        boolean ownsTransaction = false;
        boolean originalReadOnly = false;
        try {
            connection = database.getConnection();
            long remaining = Duration.between(Instant.now(), end).toMillis();
            if (remaining <= 0) return expiredRead();
            PostgresRefundDatabaseAccess.verifyBorrowed(connection, binding, timeoutSeconds(remaining));
            originalReadOnly = connection.isReadOnly();
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            ownsTransaction = true;
            try (var limits = connection.prepareStatement(
                    "SELECT pg_catalog.set_config('search_path','pg_catalog,pg_temp',true),"
                    + "pg_catalog.set_config('statement_timeout',?,true),pg_catalog.set_config('lock_timeout',?,true)")) {
                remaining = Duration.between(Instant.now(), end).toMillis();
                if (remaining <= 0) return expiredRead();
                limits.setQueryTimeout(timeoutSeconds(remaining));
                limits.setString(1, Long.toString(remaining));
                limits.setString(2, Long.toString(Math.min(remaining, 5000)));
                limits.execute();
            }
            try (var query = connection.prepareStatement(READ_SQL)) {
                Object[] values = {spec.target().authorityId(), spec.target().tenantId(),
                        spec.target().applicationId(), spec.accountId(), orderId, executor.issuerId(),
                        executor.subjectId(), executor.kind().name()};
                for (int i = 0; i < values.length; i++) {
                    query.setObject(i + 1, values[i]);
                }
                remaining = Duration.between(Instant.now(), end).toMillis();
                if (remaining <= 0) return expiredRead();
                query.setQueryTimeout(timeoutSeconds(remaining));
                if (!Instant.now().isBefore(end)) return expiredRead();
                try (var row = query.executeQuery()) {
                    if (!row.next()) {
                        return ToolResult.failure("order.not-available",
                                "Order is absent or current read access is denied");
                    }
                    String observed = new String(ReleaseAuthoring.json(Map.of("orderId", row.getString(1),
                                    "refundableMinor", Long.toString(row.getLong(2)), "version",
                                    Long.toString(row.getLong(3)), "currency", row.getString(4))),
                            StandardCharsets.UTF_8);
                    if (row.next()) {
                        throw new SQLException("Ambiguous order identity");
                    }
                    return ToolResult.successStructured(observed, observed);
                }
            }
        } catch (SQLException | RuntimeException unavailable) {
            // SQL/driver messages can contain credentials. An unconfirmed observation stays unknown.
            return ToolResult.unknown("order.read-unconfirmed", "Order observation could not be confirmed");
        } finally {
            release(connection, ownsTransaction, originalReadOnly);
        }
    }

    private static void release(Connection connection, boolean ownsTransaction, boolean originalReadOnly) {
        if (connection == null) {
            return;
        }
        boolean reusable = false;
        if (ownsTransaction) {
            try {
                connection.rollback();
                connection.setAutoCommit(true);
                connection.setReadOnly(originalReadOnly);
                reusable = true;
            } catch (SQLException | RuntimeException failure) {
                /* discard below */
            }
        }
        if (!reusable) {
            try {
                connection.abort(Runnable::run);
            } catch (SQLException | RuntimeException failure) {
                return;
            }
        }
        // Never abort after close: a pool may have returned this connection before throwing.
        try {
            connection.close();
        } catch (SQLException | RuntimeException failure) {
            /* result remains authoritative */
        }
    }

    private static String orderId(String raw) {
        var input = ReleaseSpecJson.object(StrictJsonReader.read(raw.getBytes(StandardCharsets.UTF_8), 4096).root(),
                Set.of("orderId"));
        return WireScalars.opaqueRef(ReleaseSpecJson.string(input, "orderId"), "orderId");
    }

    public static byte[] readInputSchemaBytes() {
        return ReleaseAuthoring.json(Map.of("type", "object", "additionalProperties", false, "required",
                List.of("orderId"), "properties",
                Map.of("orderId", Map.of("type", "string", "pattern", "^[A-Za-z0-9._~-]{1,256}$"))));
    }

    public static byte[] readOutputSchemaBytes() {
        Map<String, Object> uint = Map.of("type", "string", "pattern", "^(0|[1-9][0-9]*)$");
        return ReleaseAuthoring.json(Map.of("type", "object", "additionalProperties", false, "required",
                List.of("orderId", "refundableMinor", "version", "currency"), "properties",
                Map.of("orderId", Map.of("type", "string"), "refundableMinor", uint, "version", uint, "currency",
                        Map.of("type", "string", "const", "CNY"))));
    }
}
