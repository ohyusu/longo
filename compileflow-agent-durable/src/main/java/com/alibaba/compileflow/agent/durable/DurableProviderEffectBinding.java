package com.alibaba.compileflow.agent.durable;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.message.MessageRole;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelExecutionException;
import com.alibaba.compileflow.agent.api.model.ModelFailureKind;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelTool;
import com.alibaba.compileflow.agent.api.model.ModelUsage;
import com.alibaba.compileflow.agent.api.tool.EffectDescriptor;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.tool.ToolSpec;
import com.alibaba.compileflow.durable.api.effect.EffectAttemptSemantics;
import com.alibaba.compileflow.durable.api.effect.EffectExecutionKind;
import com.alibaba.compileflow.durable.api.effect.EffectIdempotencyMode;
import com.alibaba.compileflow.durable.api.effect.EffectRetryDefinition;
import com.alibaba.compileflow.durable.api.effect.KnownEffectFailureException;
import com.alibaba.compileflow.durable.api.effect.ProcessEffectBinding;
import com.alibaba.compileflow.durable.api.effect.ProcessEffectContext;
import com.alibaba.compileflow.durable.api.effect.ProcessEffectDefinition;
import com.alibaba.compileflow.durable.api.effect.UnknownOutcomeStrategy;
import com.alibaba.compileflow.durable.api.model.ProcessEffectRef;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Records one provider turn as an exact, non-retriable Durable Effect.
 *
 * <p>Providers do not generally expose a proven request-deduplication or
 * result-lookup contract. A dispatch whose outcome is lost therefore remains
 * UNKNOWN and requires operator review; this binding never invents a retry.
 */
public final class DurableProviderEffectBinding implements ProcessEffectBinding {

    private static final Set<String> INPUT_FIELDS = Set.of("turnId", "messages");
    private static final Set<String> MESSAGE_REQUIRED_FIELDS =
            Set.of("id", "role", "text", "toolCalls", "metadata");
    private static final Set<String> TOOL_CALL_FIELDS =
            Set.of("id", "toolName", "argumentsJson", "metadata");
    private static final Set<String> RESPONSE_REQUIRED_FIELDS =
            Set.of("message", "finishReason", "usage", "metadata");
    private static final Set<String> USAGE_FIELDS =
            Set.of(
                    "inputTokens",
                    "outputTokens",
                    "cost",
                    "inputTokensReported",
                    "outputTokensReported",
                    "costReported");

    private final Agent agent;
    private final ProcessEffectDefinition definition;
    private final List<ModelTool> tools;

    /**
     * Creates a provider binding with a bounded single-attempt timeout.
     *
     * @param ref immutable Effect identity
     * @param agent exact immutable Agent definition
     * @param timeout provider occurrence timeout, at most one hour
     */
    public DurableProviderEffectBinding(
            ProcessEffectRef ref, Agent agent, Duration timeout) {
        this.agent = Objects.requireNonNull(agent, "agent");
        Duration boundedTimeout = Objects.requireNonNull(timeout, "timeout");
        String contract = agentContract(agent);
        this.definition = new ProcessEffectDefinition(
                Objects.requireNonNull(ref, "ref"),
                EffectExecutionKind.EXTERNAL,
                EffectAttemptSemantics.AT_MOST_ONCE,
                EffectIdempotencyMode.NONE,
                UnknownOutcomeStrategy.MANUAL_REVIEW,
                EffectRetryDefinition.noRetry(boundedTimeout),
                boundedTimeout,
                digest("compileflow-agent-durable/provider-input/v1\n" + contract),
                digest("compileflow-agent-durable/provider-output/v1\n" + contract));
        this.tools = agent.tools().stream()
                .map(tool -> ModelTool.from(tool.spec()))
                .toList();
    }

    @Override
    public ProcessEffectDefinition definition() {
        return definition;
    }

    /** @return the exact Agent definition paired with this Effect binding */
    public Agent agent() {
        return agent;
    }

    @Override
    public Map<String, Object> execute(
            Map<String, Object> input, ProcessEffectContext context) throws Exception {
        Objects.requireNonNull(context, "context");
        if (!definition.ref().equals(context.effect())) {
            throw new IllegalArgumentException(
                    "Effect context does not match provider binding definition");
        }
        Map<String, Object> payload = exactMap(input, INPUT_FIELDS, "provider input");
        TurnId turnId = TurnId.of(text(payload, "turnId"));
        List<AgentMessage> messages = messages(payload.get("messages"));
        ModelRequest request = new ModelRequest(
                messages,
                tools,
                agent.modelOptions(),
                agent.outputSchema());
        AtomicBoolean cancelled = new AtomicBoolean();
        ModelCallContext callContext = new ModelCallContext(
                RunId.of(context.runId().value()),
                turnId,
                context.deadline(),
                cancelled::get);

        ModelResponse response;
        try {
            response = await(
                    agent.model().generate(request, callContext, ignored -> {
                        // Durable deltas require an explicit bounded Outbox adapter.
                    }),
                    context.deadline(),
                    cancelled);
        } catch (ModelExecutionException failure) {
            if (failure.kind() == ModelFailureKind.UNKNOWN) {
                throw failure;
            }
            throw new KnownEffectFailureException(
                    failure.errorCode(), failure.getMessage(), failure);
        }
        validate(response);
        return Map.of("modelResult", encode(response));
    }

    /** Encodes the stable Provider Effect input used by generated topology. */
    public static Map<String, Object> input(
            TurnId turnId, List<AgentMessage> messages) {
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(messages, "messages");
        if (messages.isEmpty()) {
            throw new IllegalArgumentException("messages must not be empty");
        }
        return Map.of(
                "turnId", turnId.value(),
                "messages", messages.stream()
                        .map(DurableProviderEffectBinding::encode)
                        .toList());
    }

    /** Decodes one committed Provider Effect output without losing metadata. */
    public static ModelResponse result(Map<String, Object> output) {
        Objects.requireNonNull(output, "output");
        if (!output.keySet().equals(Set.of("modelResult"))) {
            throw new IllegalArgumentException(
                    "Provider output must contain exactly modelResult");
        }
        Map<String, Object> value = map(output.get("modelResult"), "modelResult");
        requireFields(value, RESPONSE_REQUIRED_FIELDS, Set.of("providerResponseId"), "modelResult");
        Optional<String> responseId = value.containsKey("providerResponseId")
                ? Optional.of(text(value, "providerResponseId"))
                : Optional.empty();
        return new ModelResponse(
                message(value.get("message")),
                responseId,
                text(value, "finishReason"),
                usage(value.get("usage")),
                stringMap(value.get("metadata"), "metadata"));
    }

    private void validate(ModelResponse response) throws KnownEffectFailureException {
        if (response.message().role() != MessageRole.ASSISTANT) {
            throw new KnownEffectFailureException(
                    "MODEL_INVALID_ROLE", "Provider response must have ASSISTANT role");
        }
        Set<ToolCallId> callIds = new HashSet<>();
        for (ToolCall call : response.message().toolCalls()) {
            if (!callIds.add(call.id())) {
                throw new KnownEffectFailureException(
                        "MODEL_DUPLICATE_TOOL_CALL_ID",
                        "Provider response contains a duplicate ToolCall identity");
            }
            if (agent.findTool(call.toolName()).isEmpty()) {
                throw new KnownEffectFailureException(
                        "MODEL_UNKNOWN_TOOL",
                        "Provider proposed a tool outside the Agent definition");
            }
        }
    }

    private static ModelResponse await(
            java.util.concurrent.CompletionStage<ModelResponse> stage,
            Instant deadline,
            AtomicBoolean cancelled) throws Exception {
        CompletableFuture<ModelResponse> future = Objects.requireNonNull(stage, "model stage")
                .toCompletableFuture();
        long remainingMillis = Duration.between(Instant.now(), deadline).toMillis();
        if (remainingMillis <= 0) {
            cancelled.set(true);
            future.cancel(true);
            throw new TimeoutException("Provider Effect deadline elapsed before completion");
        }
        try {
            return Objects.requireNonNull(
                    future.get(remainingMillis, TimeUnit.MILLISECONDS),
                    "AgentModel returned null");
        } catch (InterruptedException interrupted) {
            cancelled.set(true);
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw interrupted;
        } catch (TimeoutException timeout) {
            cancelled.set(true);
            future.cancel(true);
            throw timeout;
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof Error fatal) {
                throw fatal;
            }
            if (cause instanceof Exception exception) {
                throw exception;
            }
            throw new IllegalStateException("Provider Effect failed", cause);
        }
    }

    private static Map<String, Object> encode(ModelResponse response) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("message", encode(response.message()));
        response.providerResponseId().ifPresent(
                id -> value.put("providerResponseId", id));
        value.put("finishReason", response.finishReason());
        value.put("usage", encode(response.usage()));
        value.put("metadata", response.metadata());
        return Map.copyOf(value);
    }

    private static Map<String, Object> encode(ModelUsage usage) {
        return Map.of(
                "inputTokens", usage.inputTokens(),
                "outputTokens", usage.outputTokens(),
                "cost", usage.cost().toPlainString(),
                "inputTokensReported", usage.inputTokensReported(),
                "outputTokensReported", usage.outputTokensReported(),
                "costReported", usage.costReported());
    }

    private static Map<String, Object> encode(AgentMessage message) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("id", message.id().value());
        value.put("role", message.role().name());
        value.put("text", message.text());
        value.put("toolCalls", message.toolCalls().stream()
                .map(DurableProviderEffectBinding::encode)
                .toList());
        message.inResponseTo().ifPresent(
                id -> value.put("inResponseTo", id.value()));
        message.structuredJson().ifPresent(
                json -> value.put("structuredJson", json));
        value.put("metadata", message.metadata());
        return Map.copyOf(value);
    }

    private static Map<String, Object> encode(ToolCall call) {
        return Map.of(
                "id", call.id().value(),
                "toolName", call.toolName(),
                "argumentsJson", call.argumentsJson(),
                "metadata", call.metadata());
    }

    private static List<AgentMessage> messages(Object value) {
        if (!(value instanceof List<?> values) || values.isEmpty()) {
            throw new IllegalArgumentException("messages must be a non-empty List");
        }
        return values.stream().map(DurableProviderEffectBinding::message).toList();
    }

    private static AgentMessage message(Object value) {
        Map<String, Object> source = map(value, "message");
        requireFields(
                source,
                MESSAGE_REQUIRED_FIELDS,
                Set.of("inResponseTo", "structuredJson"),
                "message");
        List<ToolCall> calls = toolCalls(source.get("toolCalls"));
        Optional<ToolCallId> inResponseTo = source.containsKey("inResponseTo")
                ? Optional.of(ToolCallId.of(text(source, "inResponseTo")))
                : Optional.empty();
        Optional<String> structured = source.containsKey("structuredJson")
                ? Optional.of(text(source, "structuredJson"))
                : Optional.empty();
        return new AgentMessage(
                MessageId.of(text(source, "id")),
                MessageRole.valueOf(text(source, "role")),
                text(source, "text"),
                calls,
                inResponseTo,
                structured,
                stringMap(source.get("metadata"), "metadata"));
    }

    private static List<ToolCall> toolCalls(Object value) {
        if (!(value instanceof List<?> values)) {
            throw new IllegalArgumentException("toolCalls must be a List");
        }
        List<ToolCall> result = new ArrayList<>(values.size());
        for (Object item : values) {
            Map<String, Object> source = exactMap(item, TOOL_CALL_FIELDS, "toolCall");
            result.add(new ToolCall(
                    ToolCallId.of(text(source, "id")),
                    text(source, "toolName"),
                    text(source, "argumentsJson"),
                    stringMap(source.get("metadata"), "metadata")));
        }
        return List.copyOf(result);
    }

    private static ModelUsage usage(Object value) {
        Map<String, Object> source = exactMap(value, USAGE_FIELDS, "usage");
        return new ModelUsage(
                integer(source.get("inputTokens"), "inputTokens"),
                integer(source.get("outputTokens"), "outputTokens"),
                new BigDecimal(text(source, "cost")),
                bool(source.get("inputTokensReported"), "inputTokensReported"),
                bool(source.get("outputTokensReported"), "outputTokensReported"),
                bool(source.get("costReported"), "costReported"));
    }

    private static long integer(Object value, String field) {
        if (!(value instanceof Number number)) {
            throw new IllegalArgumentException(field + " must be an integer Number");
        }
        if (number instanceof Float || number instanceof Double) {
            throw new IllegalArgumentException(field + " must not be floating point");
        }
        try {
            return new BigDecimal(number.toString()).longValueExact();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException(field + " is outside long range", invalid);
        }
    }

    private static boolean bool(Object value, String field) {
        if (!(value instanceof Boolean flag)) {
            throw new IllegalArgumentException(field + " must be Boolean");
        }
        return flag;
    }

    private static String agentContract(Agent agent) {
        StringBuilder canonical = new StringBuilder("agent-model-contract/v1\n");
        append(canonical, "agent.id", agent.id().value());
        append(canonical, "agent.version", agent.version());
        append(canonical, "instructions", agent.instructions());
        append(canonical, "model.id", agent.modelId());
        append(
                canonical,
                "model.toolCalling",
                Boolean.toString(agent.modelCapabilities().toolCalling()));
        append(
                canonical,
                "model.structuredOutput",
                Boolean.toString(agent.modelCapabilities().structuredOutput()));
        for (Tool tool : agent.tools()) {
            ToolSpec spec = tool.spec();
            append(canonical, "tool.name", spec.name());
            append(canonical, "tool.description", spec.description());
            append(canonical, "tool.dialect", spec.schemaDialect().uri());
            append(canonical, "tool.input", spec.inputJsonSchema());
            append(canonical, "tool.output", spec.outputJsonSchema().orElse(""));
            appendEffect(canonical, spec.effect());
            spec.requiredCapabilities().forEach(
                    value -> append(canonical, "tool.capability", value));
            spec.metadata().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> append(
                            canonical,
                            "tool.metadata." + entry.getKey(),
                            entry.getValue()));
        }
        appendValue(canonical, "model.options", agent.modelOptions());
        agent.outputSchema().ifPresent(schema -> {
            append(canonical, "output.name", schema.name());
            append(canonical, "output.description", schema.description());
            append(canonical, "output.dialect", schema.dialect().uri());
            append(canonical, "output.schema", schema.schema());
        });
        return canonical.toString();
    }

    private static void appendEffect(
            StringBuilder canonical, EffectDescriptor effect) {
        append(canonical, "tool.effect.kind", effect.kind().name());
        append(canonical, "tool.effect.result", effect.resultPolicy().name());
        append(canonical, "tool.effect.idempotency", effect.idempotency().name());
        append(canonical, "tool.effect.idempotencyField", effect.idempotencyField().orElse(""));
        append(canonical, "tool.effect.recovery", effect.recovery().name());
        append(canonical, "tool.effect.reconcile", effect.reconcileTool().orElse(""));
        append(canonical, "tool.effect.compensation", effect.compensationTool().orElse(""));
        append(canonical, "tool.effect.risk", effect.risk().name());
        append(canonical, "tool.effect.approval", effect.approvalPolicy().orElse(""));
        append(canonical, "tool.effect.concurrency", effect.concurrencyKeyField().orElse(""));
        append(canonical, "tool.effect.timeout", effect.timeout().toString());
    }

    private static void appendValue(StringBuilder output, String name, Object value) {
        if (value == null) {
            append(output, name, "null");
        } else if (value instanceof Map<?, ?> values) {
            values.entrySet().stream()
                    .peek(entry -> {
                        if (!(entry.getKey() instanceof String)) {
                            throw new IllegalArgumentException(
                                    name + " keys must be Strings");
                        }
                    })
                    .sorted((left, right) -> ((String) left.getKey())
                            .compareTo((String) right.getKey()))
                    .forEach(entry -> appendValue(
                            output, name + '.' + entry.getKey(), entry.getValue()));
        } else if (value instanceof List<?> values) {
            for (int index = 0; index < values.size(); index++) {
                appendValue(output, name + '[' + index + ']', values.get(index));
            }
        } else {
            append(output, name, value.getClass().getName() + ':' + value);
        }
    }

    private static void append(StringBuilder output, String name, String value) {
        output.append(name.length())
                .append(':')
                .append(name)
                .append('=')
                .append(value.length())
                .append(':')
                .append(value)
                .append('\n');
    }

    private static String digest(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    private static Map<String, Object> exactMap(
            Object value, Set<String> fields, String name) {
        Map<String, Object> result = map(value, name);
        if (!result.keySet().equals(fields)) {
            throw new IllegalArgumentException(name + " must contain exactly " + fields);
        }
        return result;
    }

    private static void requireFields(
            Map<String, Object> value,
            Set<String> required,
            Set<String> optional,
            String name) {
        if (!value.keySet().containsAll(required)) {
            throw new IllegalArgumentException(name + " is missing required fields");
        }
        Set<String> allowed = new HashSet<>(required);
        allowed.addAll(optional);
        if (!allowed.containsAll(value.keySet())) {
            throw new IllegalArgumentException(name + " contains unsupported fields");
        }
    }

    private static Map<String, Object> map(Object value, String field) {
        if (!(value instanceof Map<?, ?> source)) {
            throw new IllegalArgumentException(field + " must be a Map");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, item) -> {
            if (!(key instanceof String name)) {
                throw new IllegalArgumentException(field + " keys must be Strings");
            }
            result.put(name, item);
        });
        return Map.copyOf(result);
    }

    private static Map<String, String> stringMap(Object value, String field) {
        Map<String, Object> source = map(value, field);
        Map<String, String> result = new LinkedHashMap<>();
        source.forEach((key, item) -> result.put(key, requireString(item, field + '.' + key)));
        return Map.copyOf(result);
    }

    private static String text(Map<String, Object> source, String field) {
        if (!source.containsKey(field)) {
            throw new IllegalArgumentException("Missing field: " + field);
        }
        return requireString(source.get(field), field);
    }

    private static String requireString(Object value, String field) {
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException(field + " must be a String");
        }
        return text;
    }
}
