package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import io.github.ohyusu.longo.service.application.release.PreparedRelease;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.business.PostgresRefundAuthority;
import io.github.ohyusu.longo.durable.business.PostgresRefundToolContract;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.PostgresManagedRefundRuntime;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.openai.OpenAiResponsesModel;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.ManagedServiceMain;
import java.io.IOException;
import java.io.InputStream;
import java.util.*;

/**
 * Authors a Release from the actual ordered executable JARs. Never creates runtime qualification.
 */
public final class OrdersReleaseAuthor extends ReleaseAuthoring {
    private OrdersReleaseAuthor(OrderedRuntimeArtifacts actual) {
        super(actual);
    }

    public static PreparedRelease prepare(OrdersReleaseSpec spec, OrderedRuntimeArtifacts actual) {
        Objects.requireNonNull(spec);
        return new OrdersReleaseAuthor(actual).author(spec);
    }

    private PreparedRelease author(OrdersReleaseSpec spec) {
        SchemaContent definition = material("definition", OrdersReleaseSpec.SCHEMA, spec.bytes(), "application/json");
        SchemaContent environment = contract("environment",
                Map.of("databaseContract", "DEDICATED_SOURCE_AND_TARGET_POSTGRESQL", "databaseBoundary",
                        "TRUSTED_BROKER_TCB", "time", "UTC_INSTANT", "locale", "ROOT", "qualification",
                        "EXTERNAL_REGISTRY_REQUIRED"));
        SchemaContent defaults = material("session-defaults", OrdersDefinition.SESSION_DEFAULTS_SCHEMA,
                json(Map.of("contextPolicy", "AgentHarness default", "modelBinding", OrdersDefinition.MODEL_BINDING,
                        "resourceBindings", List.of(OrdersDefinition.READ_RESOURCE, OrdersDefinition.REFUND_RESOURCE))),
                "application/json");
        ModelBinding model = new ModelBinding(impl(OpenAiResponsesModel.class, "cfa.agent-model.v1"), "openai",
                spec.model().modelId(),
                contract("model-capability", Map.of("toolCalling", true, "responseTransport", "NON_STREAMING_RESPONSES")),
                contract("model-options",
                        Map.of("responseWindowMillis", Long.toString(spec.modelResponseWindowMillis()), "sdkRetries",
                                "0", "streaming", false, "promptCacheKeyEnabled", false)),
                contract("model-endpoint",
                        Map.of("endpointUri", spec.model().endpointUri(), "endpointAuthorityId",
                                spec.model().endpointAuthorityId(), "accountId", spec.model().accountId())),
                OrdersDefinition.MODEL_CREDENTIAL,
                contract("model-recovery", Map.of("kind", "MANUAL", "automaticAttempts", "1")),
                contract("model-cost",
                        Map.of("providerSpendAuthority", "EXTERNAL_PROVIDER_ACCOUNT", "providerTokenBudget",
                                "NOT_IMPLEMENTED_BY_THIS_REFERENCE_APP", "logicalToolReservation",
                                "ORIGINAL_CFA_RUN_BUDGET")));

        ReadToolBinding read = new ReadToolBinding(contract("order-read-tool",
                        Map.of("operation", OrdersDefinition.READ_TOOL, "writeAuthority", "NONE")),
                impl(OrdersDefinition.class, "cfa.orders-read.v1"),
                impl(OrdersDefinition.class, "cfa.orders-read-prepare.v1"),
                material("order-read-input", "cfa.example.orders-read-input/v1", OrdersDefinition.readInputSchemaBytes(),
                        "application/json"),
                material("order-read-output", "cfa.example.orders-read-output/v1",
                        OrdersDefinition.readOutputSchemaBytes(), "application/json"), OrdersDefinition.READ_RESOURCE,
                OrdersDefinition.READ_CREDENTIAL,
                contract("order-read-contract",
                        Map.of("sql", OrdersDefinition.READ_SQL, "selector", "EXACT_INPUT_ORDER_ID", "transaction",
                                "READ_ONLY", "authorization", "CURRENT_EXECUTOR_REFUND_DISCLOSE", "disclosure",
                                "CURRENT_VIEWER_REFUND_DISCLOSE")), new ReadRecovery(1));
        PgWriteToolBinding refund = new PgWriteToolBinding(contract("refund-tool",
                        Map.of("operation", OrdersDefinition.REFUND_TOOL, "currency", "CNY")),
                impl(PostgresRefundAuthority.class, "cfa.pg-refund.v1"),
                material("refund-input", "cfa.example.orders-refund-input/v1",
                        PostgresRefundToolContract.inputSchemaBytes(), "application/json"),
                material("refund-output", "cfa.example.orders-refund-output/v1",
                        PostgresRefundToolContract.outputSchemaBytes(), "application/json"),
                impl(PostgresManagedRefundRuntime.class, "cfa.pg-refund-prepare.v1"),
                impl(PostgresRefundAuthority.class, "cfa.pg-refund-query.v1"), OrdersDefinition.REFUND_RESOURCE,
                OrdersDefinition.REFUND_CREDENTIAL,
                contract("refund-semantics",
                        Map.of("operationNamespace", spec.operationNamespace(), "currency", "CNY", "originalKey",
                                "SUBMIT.metadata.refundRequestId", "mutation",
                                "ORIGINAL_TARGET_REQUEST_EXACT_EXPECTED_ORDER_VERSION", "approval",
                                "ORIGINAL_P_NATIVE_APPLIED_AF", "recovery", "QUERY_ORIGINAL_PERMANENT_RECEIPT")),
                blob(PostgresRefundAuthority.sqlTemplateBytes(), "text/plain"));

        Map<String, ResourceContract> resources = Map.of(OrdersDefinition.READ_RESOURCE,
                new ReadResourceContract(impl(OrdersDefinition.class, "cfa.orders-read-resource.v1"),
                        contract("order-read-resource",
                                Map.of("table", "cfa_refund.orders", "namespace", OrdersDefinition.RESOURCE_NAMESPACE,
                                        "selector", "EXACT_INPUT_ORDER_ID")), OrdersDefinition.READ_CREDENTIAL),
                OrdersDefinition.REFUND_RESOURCE,
                new PgResourceContract(impl(PostgresRefundAuthority.class, "cfa.pg-refund-resource.v1"),
                        contract("refund-resource",
                                Map.of("table", "cfa_refund.orders", "namespace", OrdersDefinition.RESOURCE_NAMESPACE,
                                        "effect", "WRITE")), OrdersDefinition.REFUND_CREDENTIAL));
        Map<String, CredentialSlot> credentials = Map.of(OrdersDefinition.MODEL_CREDENTIAL,
                new CredentialSlot(contract("model-credential",
                                Map.of("kind", "HOST_RESOLVED_SECRET", "credential",
                                        ReleaseSpecJson.credential(spec.model().credential()))),
                        OrdersDefinition.MODEL_AUDIENCE, List.of(CredentialSlot.RequiredActions.MODEL_INFER)),
                OrdersDefinition.READ_CREDENTIAL,
                new CredentialSlot(contract("read-credential",
                                Map.of("kind", "TRUSTED_BROKER_READ_ONLY_TRANSACTION", "credential",
                                        ReleaseSpecJson.credential(spec.targetBroker()))),
                        OrdersDefinition.READ_AUDIENCE, List.of(CredentialSlot.RequiredActions.READ_RESOURCE)),
                OrdersDefinition.REFUND_CREDENTIAL,
                new CredentialSlot(contract("refund-credential",
                                Map.of("kind", "TRUSTED_BROKER_FIXED_SQL", "credential",
                                        ReleaseSpecJson.credential(spec.targetBroker()))),
                        OrdersDefinition.REFUND_AUDIENCE,
                        List.of(CredentialSlot.RequiredActions.TARGET_EXECUTE,
                                CredentialSlot.RequiredActions.TARGET_RECONCILE,
                                CredentialSlot.RequiredActions.TARGET_REGISTER_APPROVAL)));
        Policies policies = new Policies(policy("step", Map.of("implementation", "AgentHarness default")),
                new PolicyBinding(impl(OrdersDefinition.class, "cfa.orders-policy.v1"), defaults),
                policy("approval",
                        Map.of("kind", "REQUIRE_EXACT_APPROVAL_FOR_EVERY_WRITE", "approvalWindowMillis",
                                Long.toString(spec.approvalWindowMillis()))),
                policy("finalization", Map.of("implementation", "AgentHarness default")), Optional.empty(),
                Optional.empty());
        SchemaContent process;
        try (InputStream input = DurableAgentProcess.class
            .getClassLoader()
            .getResourceAsStream("META-INF/longo/processes/durable-agent.tbbpm.xml")) {
            if (input == null) {
                throw new IllegalStateException("Bundled Longo Process is unavailable");
            }
            process = material("tbbpm", "compileflow.tbbpm.xml", input.readAllBytes(), "application/xml");
        } catch (IOException failure) {
            throw new IllegalStateException("Bundled Longo Process cannot be read");
        }
        SchemaContent recovery = contract("runtime-recovery",
                Map.of("kind", "CF_DURABLE_EFFECT_RECEIPTS", "frameSchema", "4", "providerUnknown", "MANUAL",
                        "refundUnknown", "QUERY_ORIGINAL_PERMANENT_RECEIPT"));
        register("submit-request", "cfa.submit-request/1");
        register("respond-request", "cfa.respond-request/1");
        register("step-context", "cfa.durable-materialization-observation/1");
        register("conversation", "cfa.durable-effective-conversation/1");
        register("provider-options", "cfa.durable-provider-options/1");
        register("tool-input", "cfa.refund-parameters/1");
        register(OrdersDefinition.RUNTIME_ENVIRONMENT_CODEC, OrdersDefinition.RUNTIME_ENVIRONMENT_SCHEMA);
        ReleaseManifest release = new ReleaseManifest(definition,
                new ExecutionArtifacts(actual.classpath(), impl(ManagedServiceMain.class, "cfa.managed-main.v1"),
                        platform(environment)), Map.of(OrdersDefinition.MODEL_BINDING, model),
                Map.of(OrdersDefinition.READ_TOOL, read, OrdersDefinition.REFUND_TOOL, refund), policies,
                Map.copyOf(codecs),
                new RuntimeContract("cfa.session.v1", "cf.durable.v1", process, List.copyOf(codecs.keySet()), recovery),
                resources, credentials);
        MaterialJoins.release(release);
        return PreparedRelease.of(release, closure);
    }

    private PolicyBinding policy(String id, Map<String, ?> config) {
        return new PolicyBinding(impl(OrdersDefinition.class, "cfa.orders-policy.v1"), contract("policy-" + id, config));
    }
}
