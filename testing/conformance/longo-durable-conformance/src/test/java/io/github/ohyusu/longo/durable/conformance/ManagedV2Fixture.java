package io.github.ohyusu.longo.durable.conformance;

import tools.jackson.databind.SerializationFeature;
import io.github.ohyusu.longo.durable.business.PostgresRefundToolContract;
import io.github.ohyusu.longo.service.RegisteredManagedRefundHost;
import java.nio.ByteBuffer;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.material.ActorRef;
import io.github.ohyusu.longo.durable.material.ScopeContext;
import io.github.ohyusu.longo.durable.postgres.PostgresManagedRefundRuntime;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import javax.sql.DataSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real SQL read first; the deterministic model only proposes writes from its adopted read observation.
 */
final class ManagedV2Fixture {
    static final long INITIAL_ORDER_VERSION = 7;
    static final String REVISED_REFUND_TOOL = "refund_order_revised";
    static final String REVISED_REFUND_INPUT = "Reconsider the rejected refund using the revised published proposal";
    static final String CHANGED_REFUND_INPUT = "Refund 200 CNY minor units from the original request";
    static final String READ_ONLY_INPUT = "Read the original order without proposing any refund";
    static final String READ_TOOL = "lookup_order";
    static final String READ_RESOURCE = "orders-read";
    static final String READ_CREDENTIAL = "order-read-slot";
    static final String READ_AUDIENCE = "refund-order-read";
    static final String READ_SQL =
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
    private static final JsonMapper JSON =
            JsonMapper
        .builder()
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .build();
    private final DataSource database;
    private final ScopeContext target;
    private final String account;
    private final ActorRef executor;
    private final AtomicInteger readExecutions = new AtomicInteger();
    private final AtomicInteger modelExecutions = new AtomicInteger();
    private final AtomicReference<String> readObservation = new AtomicReference<>();
    DurableAgentDeployment deployment;
    final Agent agent;
    private final AgentHarness harness = AgentHarness.builder().build();
    private final DurableModelBinding registeredModel;
    private final DurableToolBinding registeredRead;
    private final ResolvedTool refundTool, revisedTool;
    private final DurableAgentHostPolicy policy;
    final Duration approvalWindow;

    ManagedV2Fixture(DataSource database, ScopeContext target, String account, ActorRef executor,
            PostgresManagedRefundRuntime runtime) {
        this(database, target, account, executor, runtime, Duration.ofSeconds(120));
    }

    ManagedV2Fixture(DataSource database, ScopeContext target, String account, ActorRef executor,
            PostgresManagedRefundRuntime runtime, Duration approvalWindow) {
        this(database, target, account, executor, runtime, approvalWindow, null, null);
    }

    private ManagedV2Fixture(DataSource database, ScopeContext target, String account, ActorRef executor,
            PostgresManagedRefundRuntime runtime, Duration approvalWindow, AgentModel suppliedModel,
            String suppliedImplementation) {
        this.approvalWindow = Objects.requireNonNull(approvalWindow);
        if (approvalWindow.isZero() || approvalWindow.isNegative() || approvalWindow.toMillis() < 1
                || !approvalWindow.equals(Duration.ofMillis(approvalWindow.toMillis()))) {
            throw new IllegalArgumentException("Approval window must be a positive exact number of milliseconds");
        }
        this.database = Objects.requireNonNull(database);
        this.target = Objects.requireNonNull(target);
        this.account = WireScalars.opaqueRef(account, "account");
        this.executor = Objects.requireNonNull(executor);
        if (executor.kind() != ActorRef.Kind.SERVICE) {
            throw new IllegalArgumentException("Read executor must be a service");
        }
        AgentModel model = suppliedModel != null ? suppliedModel : new AgentModel() {
            public String id() {
                return "managed-v2-test-model";
            }

            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                modelExecutions.incrementAndGet();
                int latest = -1;
                for (int i = 0; i < request.messages().size(); i++) {
                    if (request.messages().get(i).role() == MessageRole.USER) {
                        latest = i;
                    }
                }
                if (latest < 0) {
                    throw new AssertionError("Original user input missing");
                }
                Map<ToolCallId, ToolCall> calls = new HashMap<>();
                String observedOrder = null;
                for (int i = latest + 1; i < request.messages().size(); i++) {
                    AgentMessage message = request.messages().get(i);
                    for (ToolCall call : message.toolCalls()) {
                        if (calls.putIfAbsent(call.id(), call) != null) {
                            throw new AssertionError("Duplicate source call");
                        }
                    }
                    if (message.role() != MessageRole.TOOL) {
                        continue;
                    }
                    ToolCall source = calls.get(message.inResponseTo().orElseThrow());
                    var fact = message.toolResult().orElseThrow();
                    if (source == null || !source.toolName().equals(fact.toolName())
                            || fact.outcome() == ToolResult.Outcome.UNKNOWN) {
                        throw new AssertionError("Model requires an original correlated known Tool observation");
                    }
                    boolean refundResult =
                            source.toolName().equals("refund") || source.toolName().equals(REVISED_REFUND_TOOL);
                    if (refundResult && fact.outcome() == ToolResult.Outcome.KNOWN_FAILURE) {
                        return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                        "answer-" + context.turnId().value()),
                                "Refund not executed: " + message.toolResultPayload().orElseThrow().requireTextOnly(),
                                List.of())));
                    }
                    if (fact.outcome() != ToolResult.Outcome.SUCCEEDED) {
                        throw new AssertionError("Order lookup must succeed before a write can be proposed");
                    }
                    if (refundResult) {
                        return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                        "answer-" + context.turnId().value()),
                                message.toolResultPayload().orElseThrow().requireTextOnly(), List.of())));
                    }
                    if (!source.toolName().equals(READ_TOOL) || observedOrder != null) {
                        throw new AssertionError("Unexpected order observation");
                    }
                    observedOrder = message.toolResultPayload().orElseThrow().structuredJson().orElseThrow();
                }
                if (observedOrder != null
                        && request
                            .messages()
                            .get(latest)
                            .content()
                            .equals(List.of(MessageContent.text(READ_ONLY_INPUT)))) {
                    return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                    "answer-" + context.turnId().value()), observedOrder, List.of())));
                }
                long requestedAmount = request
                    .messages()
                    .get(latest)
                    .content()
                    .equals(List.of(MessageContent.text(CHANGED_REFUND_INPUT)))
                        ? 200
                        : 100;
                boolean revised =
                        request
                    .messages()
                    .get(latest)
                    .content()
                    .equals(List.of(MessageContent.text(REVISED_REFUND_INPUT)));
                String toolName = observedOrder == null ? READ_TOOL : revised ? REVISED_REFUND_TOOL : "refund";
                String parameters =
                        observedOrder == null
                        ? "{\"orderId\":\"order\"}"
                        : refundFromObservation(observedOrder, requestedAmount);
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of(
                                "proposal-" + toolName + "-" + context.turnId().value()), "",
                        List.of(
                                new ToolCall(ToolCallId.of(toolName + "-" + context.turnId().value()), toolName,
                                        parameters)))));
            }
        };
        Tool read = Tool
            .builder(READ_TOOL)
            .description("Read current refundable balance and version of the configured order")
            .effect(EffectKind.READ_ONLY)
            .inputSchema(readInputSchema())
            .outputSchema(readOutputSchema())
            .synchronous((invocation, context) -> {
                throw new AssertionError("Managed read must use the native Effect");
            })
            .build();
        Tool refund = Tool
            .builder("refund")
            .description("Refund the original authorized order request")
            .effect(EffectKind.WRITE)
            .inputSchema(PostgresRefundToolContract.inputSchema())
            .outputSchema(PostgresRefundToolContract.outputSchema())
            .synchronous((invocation, context) -> {
                throw new AssertionError("Local fallback cannot execute a Managed refund");
            })
            .build();
        Tool revisedRefund = Tool
            .builder(REVISED_REFUND_TOOL)
            .description("Reconsider a previously rejected refund proposal under its distinct published semantics")
            .effect(EffectKind.WRITE)
            .inputSchema(PostgresRefundToolContract.inputSchema())
            .outputSchema(PostgresRefundToolContract.outputSchema())
            .synchronous((invocation, context) -> {
                throw new AssertionError("Local fallback cannot execute a Managed refund");
            })
            .build();
        agent = Agent
            .builder()
            .id("managed-v2-fixture")
            .version("1")
            .instructions(
                    "Read the original order, then refund the requested amount (100 CNY minor units by default)"
                    + " using the observed version after exact approval.")
            .model(model)
            .tool(read)
            .tool(refund)
            .tool(revisedRefund)
            .build();
        ContributionIdentity provider = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
        String implementation = classDigest();
        registeredModel = DurableModelBinding
            .agentDefault(agent, suppliedModel == null ? implementation : Objects.requireNonNull(suppliedImplementation))
            .withResponseWindow(Duration.ofSeconds(30));
        registeredRead = DurableToolBinding.manual(new ResolvedTool(provider, read), implementation, (invocation,
                                                                                                             attempt
                                                                                                     ) -> lookup(
                invocation));
        refundTool = new ResolvedTool(provider, refund);
        revisedTool = new ResolvedTool(provider, revisedRefund);
        policy = new DurableAgentHostPolicy(Optional.of(context -> CompletableFuture.completedFuture(
                        context.tool().effectKind() == EffectKind.READ_ONLY
                        ? DurableToolAdmissionDecision.accept()
                        : DurableToolAdmissionDecision.requireApproval("refund.approval-required",
                                "The exact refund requires B approval", "approval",
                                Instant.now().plus(approvalWindow).truncatedTo(ChronoUnit.MILLIS)))), Optional.empty(),
                implementation);
        if (runtime != null) {
            bindRuntime(runtime);
        }
    }

    static ManagedV2Fixture unbound(DataSource database, ScopeContext target, String account, ActorRef executor) {
        return new ManagedV2Fixture(database, target, account, executor, null);
    }

    static ManagedV2Fixture unbound(DataSource database, ScopeContext target, String account, ActorRef executor,
            AgentModel model, String implementation) {
        return new ManagedV2Fixture(database, target, account, executor, null, Duration.ofSeconds(300),
                Objects.requireNonNull(model), implementation);
    }

    DurableModelBinding modelHandle() {
        return registeredModel;
    }

    DurableToolBinding readHandle() {
        return registeredRead;
    }

    void bindRegistered(RegisteredManagedRefundHost.Bindings bindings) {
        if (bindings.models().size() != 1 || bindings.models().get("managed-v2-test-model") != registeredModel
                || bindings.reads().size() != 1 || bindings.reads().get(READ_TOOL) != registeredRead) {
            throw new IllegalArgumentException("Publisher did not receive its registered exact handles");
        }
        bindRuntime(bindings.runtime());
    }

    private void bindRuntime(PostgresManagedRefundRuntime runtime) {
        if (deployment != null) {
            throw new IllegalStateException("Fixture deployment already bound");
        }
        String implementation = classDigest();
        deployment = new DurableAgentDeployment(agent, harness, implementation, List.of(registeredModel),
                List.of(registeredRead,
                        DurableToolBinding.reconcile(refundTool, implementation,
                                EffectRecoveryPlan.reconcile(1, 3, Duration.ofSeconds(2), Duration.ofSeconds(30)),
                                runtime, runtime),
                        DurableToolBinding.reconcile(revisedTool, implementation,
                                EffectRecoveryPlan.reconcile(1, 3, Duration.ofSeconds(2), Duration.ofSeconds(30)),
                                runtime, runtime)), policy);
    }

    private ToolResult lookup(ToolInvocation invocation) {
        var input = object(invocation.input().raw(), Set.of("orderId"));
        String order = string(input, "orderId");
        if (!invocation.toolName().equals(READ_TOOL) || !order.equals("order")) {
            throw new IllegalArgumentException("Read is limited to the Host-configured fixture order");
        }
        readExecutions.incrementAndGet();
        try (var connection = database.getConnection()) {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            String observed;
            try (var query = connection.prepareStatement(READ_SQL)) {
                query.setQueryTimeout(10);
                Object[] values = {target.authorityId(), target.tenantId(), target.applicationId(), account, order,
                        executor.issuerId(),
                        executor.subjectId(), executor.kind().name()};
                for (int i = 0; i < values.length; i++) {
                    query.setObject(i + 1, values[i]);
                }
                try (var rows = query.executeQuery()) {
                    if (!rows.next()) {
                        throw new IllegalStateException("Order is missing or current read permission is denied");
                    }
                    observed = JSON.writeValueAsString(Map.of("orderId", rows.getString(1), "refundableMinor",
                            Long.toString(rows.getLong(2)), "version", Long.toString(rows.getLong(3)), "currency",
                            rows.getString(4)));
                    if (rows.next()) {
                        throw new IllegalStateException("Order read is not uniquely namespaced");
                    }
                }
            }
            connection.rollback();
            readObservation.set(observed);
            return ToolResult.successStructured(observed, observed);
        } catch (SQLException failure) {
            throw new IllegalStateException("Read-only order observation failed", failure);
        }
    }

    private static String refundFromObservation(String original, long requestedAmount) {
        var fields = object(original, Set.of("orderId", "refundableMinor", "version", "currency"));
        String order = string(fields, "orderId"), currency = string(fields, "currency");
        long available = WireScalars.parseWideUInt(string(fields, "refundableMinor"), "refundableMinor");
        long version = WireScalars.parseWideUInt(string(fields, "version"), "version");
        if (!order.equals("order") || !currency.equals("CNY") || available < requestedAmount) {
            throw new IllegalArgumentException("Observed order cannot satisfy the requested refund");
        }
        return JSON.writeValueAsString(Map.of("orderId", order, "amountMinor", Long.toString(requestedAmount),
                "currency", currency, "expectedOrderVersion", Long.toString(version)));
    }

    private static Map<String, RawJsonValue> object(String json, Set<String> fields) {
        var value = StrictJsonReader.read(json.getBytes(StandardCharsets.UTF_8), 4096).root();
        if (!value.members().keySet().equals(fields)) {
            throw new IllegalArgumentException("Exact read fields required");
        }
        return value.members();
    }

    private static String string(Map<String, RawJsonValue> fields, String name) {
        if (!(fields.get(name) instanceof RawJsonValue.StringValue value)) {
            throw new IllegalArgumentException("String required");
        }
        return value.value();
    }

    static String readInputSchema() {
        return "{\"type\":\"object\",\"additionalProperties\":false,\"required\":"
                + "[\"orderId\"],\"properties\":{\"orderId\":{\"type\":\"string\"," + "\"const\":\"order\"}}}";
    }

    static String readOutputSchema() {
        Map<String, Object> unsigned = Map.of("type", "string", "pattern", "^(0|[1-9][0-9]*)$");
        return JSON.writeValueAsString(Map.of("type", "object", "additionalProperties", false, "required",
                List.of("orderId", "refundableMinor", "version", "currency"), "properties",
                Map.of("orderId", Map.of("type", "string", "const", "order"), "refundableMinor", unsigned, "version",
                        unsigned, "currency", Map.of("type", "string", "const", "CNY"))));
    }

    int modelExecutions() {
        return modelExecutions.get();
    }

    int readExecutions() {
        return readExecutions.get();
    }

    String readObservation() {
        return Objects.requireNonNull(readObservation.get(), "No original SQL read observation");
    }

    static String classDigest() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String name : List.of("ManagedV2Fixture.class", "ManagedV2Fixture$1.class")) {
                try (InputStream input = ManagedV2Fixture.class.getResourceAsStream(name)) {
                    if (input == null) {
                        throw new AssertionError("Missing fixture implementation");
                    }
                    byte[] bytes = input.readAllBytes();
                    digest.update(name.getBytes(StandardCharsets.UTF_8));
                    digest.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                    digest.update(bytes);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }
}
