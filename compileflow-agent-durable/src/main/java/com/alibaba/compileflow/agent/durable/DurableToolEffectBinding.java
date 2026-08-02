package com.alibaba.compileflow.agent.durable;

import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.tool.EffectDescriptor;
import com.alibaba.compileflow.agent.api.tool.EffectKind;
import com.alibaba.compileflow.agent.api.tool.IdempotencyMode;
import com.alibaba.compileflow.agent.api.tool.RecoveryStrategy;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.tool.ToolInvocation;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import com.alibaba.compileflow.durable.api.effect.EffectAttemptSemantics;
import com.alibaba.compileflow.durable.api.effect.EffectExecutionKind;
import com.alibaba.compileflow.durable.api.effect.EffectIdempotencyMode;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryContext;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryResult;
import com.alibaba.compileflow.durable.api.effect.EffectRetryDefinition;
import com.alibaba.compileflow.durable.api.effect.KnownEffectFailureException;
import com.alibaba.compileflow.durable.api.effect.ProcessEffectBinding;
import com.alibaba.compileflow.durable.api.effect.ProcessEffectContext;
import com.alibaba.compileflow.durable.api.effect.ProcessEffectDefinition;
import com.alibaba.compileflow.durable.api.effect.UnknownOutcomeStrategy;
import com.alibaba.compileflow.durable.api.model.ProcessEffectRef;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Binds one exact WRITE tool contract to one CompileFlow Durable Effect.
 *
 * <p>The ordinary Agent {@code ToolHandler} deliberately is not reused: it
 * cannot observe the Durable occurrence identity or provider idempotency key.
 * The explicit executor below makes that safety boundary impossible to miss.
 */
public final class DurableToolEffectBinding implements ProcessEffectBinding {

    private static final Set<String> CALL_FIELDS =
            Set.of("turnId", "callId", "toolName", "argumentsJson", "context");
    private static final Set<String> RESULT_FIELDS =
            Set.of("status", "content", "errorCode", "metadata");
    private static final Set<String> STRUCTURED_RESULT_FIELDS =
            Set.of("status", "content", "errorCode", "metadata", "structuredJson");

    private final Tool tool;
    private final ProcessEffectDefinition definition;
    private final Executor executor;
    private final Recovery recovery;

    /**
     * Executes a tool with the exact persisted Durable occurrence context.
     *
     * <p>A returned {@link ToolResult.Status#RECOVERABLE_FAILURE} is an
     * Agent-visible result and is therefore recorded. Implementations that
     * want the Durable runtime to retry a known-safe failure must throw
     * {@link KnownEffectFailureException}; any other exception is treated as
     * an uncertain external outcome by CompileFlow Durable.
     */
    @FunctionalInterface
    public interface Executor {

        ToolResult execute(ToolInvocation invocation, ProcessEffectContext context)
                throws Exception;
    }

    /** Reconciles one uncertain occurrence by its stable provider identity. */
    @FunctionalInterface
    public interface Recovery {

        ToolResult recover(EffectRecoveryContext context) throws Exception;
    }

    /**
     * Creates a non-reconciling binding.
     *
     * @param ref immutable Effect identity
     * @param tool exact Agent tool declaration
     * @param retry persisted retry budget
     * @param executor host implementation that consumes Durable context
     */
    public DurableToolEffectBinding(
            ProcessEffectRef ref,
            Tool tool,
            EffectRetryDefinition retry,
            Executor executor) {
        this(ref, tool, retry, executor, null);
    }

    /**
     * Creates a binding with explicit reconciliation support.
     *
     * @param ref immutable Effect identity
     * @param tool exact Agent tool declaration
     * @param retry persisted execution and recovery budget
     * @param executor host implementation that consumes Durable context
     * @param recovery authoritative provider lookup for an uncertain outcome
     */
    public DurableToolEffectBinding(
            ProcessEffectRef ref,
            Tool tool,
            EffectRetryDefinition retry,
            Executor executor,
            Recovery recovery) {
        this.tool = Objects.requireNonNull(tool, "tool");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.recovery = recovery;
        this.definition = definition(
                Objects.requireNonNull(ref, "ref"),
                tool,
                Objects.requireNonNull(retry, "retry"),
                recovery);
    }

    @Override
    public ProcessEffectDefinition definition() {
        return definition;
    }

    /** @return the exact Agent declaration paired with this Effect binding */
    public Tool tool() {
        return tool;
    }

    @Override
    public Map<String, Object> execute(
            Map<String, Object> input, ProcessEffectContext context) throws Exception {
        Objects.requireNonNull(context, "context");
        requireEffect(context.effect());
        ToolInvocation invocation = invocation(input, context);
        ToolResult result = Objects.requireNonNull(
                executor.execute(invocation, context), "Durable tool executor returned null");
        if (result.status() == ToolResult.Status.UNKNOWN) {
            throw new IllegalStateException(
                    "Durable tool reported an uncertain external outcome: "
                            + result.errorCode());
        }
        return Map.of("toolResult", encode(result));
    }

    @Override
    public EffectRecoveryResult recover(EffectRecoveryContext context) throws Exception {
        Objects.requireNonNull(context, "context");
        requireEffect(context.effect());
        if (recovery == null) {
            return EffectRecoveryResult.unsupported();
        }
        ToolResult result = Objects.requireNonNull(
                recovery.recover(context),
                "Durable tool recovery returned null");
        return switch (result.status()) {
            case SUCCESS -> EffectRecoveryResult.succeeded(
                    Map.of("toolResult", encode(result)));
            case RECOVERABLE_FAILURE, TERMINAL_FAILURE -> EffectRecoveryResult.failed(
                    result.errorCode(), result.content());
            case UNKNOWN -> EffectRecoveryResult.stillUnknown();
        };
    }

    @Override
    public boolean supportsRecovery() {
        return recovery != null;
    }

    private void requireEffect(ProcessEffectRef effect) {
        if (!definition.ref().equals(effect)) {
            throw new IllegalArgumentException(
                    "Effect context does not match binding definition");
        }
    }

    /**
     * Encodes the stable Effect input used by generated Agent topology.
     *
     * @param call exact model-proposed call
     * @param turnId owning Agent turn
     * @param requestContext bounded request metadata
     * @return deeply portable Effect input
     */
    public static Map<String, Object> input(
            ToolCall call, TurnId turnId, Map<String, String> requestContext) {
        Objects.requireNonNull(call, "call");
        Objects.requireNonNull(turnId, "turnId");
        Map<String, Object> portable = new LinkedHashMap<>();
        portable.put("turnId", turnId.value());
        portable.put("callId", call.id().value());
        portable.put("toolName", call.toolName());
        portable.put("argumentsJson", call.argumentsJson());
        portable.put(
                "context",
                Map.copyOf(Objects.requireNonNull(
                        requestContext, "requestContext")));
        return Map.of("toolCall", Map.copyOf(portable));
    }

    /** Decodes an Effect output back to the authoritative Agent result type. */
    public static ToolResult result(Map<String, Object> output) {
        Objects.requireNonNull(output, "output");
        if (!output.keySet().equals(Set.of("toolResult"))) {
            throw new IllegalArgumentException(
                    "Effect output must contain exactly toolResult");
        }
        Map<String, Object> value = map(output.get("toolResult"), "toolResult");
        Set<String> fields = value.keySet();
        if (!fields.equals(RESULT_FIELDS)
                && !fields.equals(STRUCTURED_RESULT_FIELDS)) {
            throw new IllegalArgumentException(
                    "toolResult contains unsupported fields: " + fields);
        }
        ToolResult.Status status = ToolResult.Status.valueOf(text(value, "status"));
        String content = text(value, "content");
        String errorCode = text(value, "errorCode");
        Map<String, String> metadata = stringMap(value.get("metadata"), "metadata");
        Object structured = value.get("structuredJson");
        Optional<String> structuredJson = structured == null
                ? Optional.empty()
                : Optional.of(requireString(structured, "structuredJson"));
        return new ToolResult(status, content, errorCode, metadata, structuredJson);
    }

    private ToolInvocation invocation(
            Map<String, Object> input, ProcessEffectContext context) {
        Objects.requireNonNull(input, "input");
        if (!input.keySet().equals(Set.of("toolCall"))) {
            throw new IllegalArgumentException(
                    "Effect input must contain exactly toolCall");
        }
        Map<String, Object> call = map(input.get("toolCall"), "toolCall");
        if (!call.keySet().equals(CALL_FIELDS)) {
            throw new IllegalArgumentException(
                    "toolCall must contain exactly " + CALL_FIELDS);
        }
        String toolName = text(call, "toolName");
        if (!tool.spec().name().equals(toolName)) {
            throw new IllegalArgumentException(
                    "Effect is bound to tool '" + tool.spec().name()
                            + "', not '" + toolName + "'");
        }
        if (definition.idempotency() == EffectIdempotencyMode.KEYED
                && context.idempotencyKey() == null) {
            throw new IllegalArgumentException(
                    "A keyed WRITE Effect requires a Durable idempotency key");
        }
        return new ToolInvocation(
                RunId.of(context.runId().value()),
                TurnId.of(text(call, "turnId")),
                ToolCallId.of(text(call, "callId")),
                toolName,
                text(call, "argumentsJson"),
                stringMap(call.get("context"), "context"));
    }

    private static ProcessEffectDefinition definition(
            ProcessEffectRef ref,
            Tool tool,
            EffectRetryDefinition retry,
            Recovery recovery) {
        EffectDescriptor effect = tool.spec().effect();
        if (effect.kind() != EffectKind.WRITE) {
            throw new IllegalArgumentException(
                    "DurableToolEffectBinding requires a WRITE tool");
        }
        if (effect.idempotency() == IdempotencyMode.NATURAL) {
            throw new IllegalArgumentException(
                    "CompileFlow Durable does not yet model natural idempotency; "
                            + "use an explicit keyed provider contract or manual review");
        }

        EffectAttemptSemantics attempts;
        EffectIdempotencyMode idempotency;
        UnknownOutcomeStrategy unknown;
        switch (effect.recovery()) {
            case RETRY -> {
                if (effect.idempotency() != IdempotencyMode.KEYED) {
                    throw new IllegalArgumentException(
                            "Retryable Durable WRITE tools require KEYED idempotency");
                }
                attempts = EffectAttemptSemantics.AT_LEAST_ONCE;
                idempotency = EffectIdempotencyMode.KEYED;
                unknown = UnknownOutcomeStrategy.RETRY_SAME_KEY;
                if (recovery != null) {
                    throw new IllegalArgumentException(
                            "Only RECONCILE tools may declare a recovery callback");
                }
            }
            case RECONCILE -> {
                if (effect.idempotency() != IdempotencyMode.KEYED) {
                    throw new IllegalArgumentException(
                            "Reconcilable Durable WRITE tools require KEYED idempotency");
                }
                if (recovery == null || retry.maxRecoveryAttempts() == 0) {
                    throw new IllegalArgumentException(
                            "RECONCILE requires a recovery callback and recovery budget");
                }
                attempts = EffectAttemptSemantics.AT_LEAST_ONCE;
                idempotency = EffectIdempotencyMode.KEYED;
                unknown = UnknownOutcomeStrategy.RECONCILE;
            }
            case MANUAL -> {
                if (recovery != null) {
                    throw new IllegalArgumentException(
                            "MANUAL recovery cannot declare an automatic callback");
                }
                if (retry.maxAttempts() != 1 || retry.maxRecoveryAttempts() != 0) {
                    throw new IllegalArgumentException(
                            "MANUAL recovery requires a no-retry budget");
                }
                attempts = EffectAttemptSemantics.AT_MOST_ONCE;
                idempotency = effect.idempotency() == IdempotencyMode.KEYED
                        ? EffectIdempotencyMode.KEYED
                        : EffectIdempotencyMode.NONE;
                unknown = UnknownOutcomeStrategy.MANUAL_REVIEW;
            }
            default -> throw new IllegalStateException(
                    "Unhandled recovery strategy: " + effect.recovery());
        }

        return new ProcessEffectDefinition(
                ref,
                EffectExecutionKind.EXTERNAL,
                attempts,
                idempotency,
                unknown,
                retry,
                effect.timeout(),
                schemaDigest(tool, true),
                schemaDigest(tool, false));
    }

    private static String schemaDigest(Tool tool, boolean input) {
        String canonical = input
                ? "compileflow-agent-durable/tool-input/v1\n"
                        + field("name", tool.spec().name())
                        + field("dialect", tool.spec().schemaDialect().uri())
                        + field("schema", tool.spec().inputJsonSchema())
                        + effectContract(tool.spec().effect())
                : "compileflow-agent-durable/tool-output/v1\n"
                        + field("name", tool.spec().name())
                        + field("dialect", tool.spec().schemaDialect().uri())
                        + field(
                                "schema",
                                tool.spec().outputJsonSchema().orElse("<unstructured>"))
                        + effectContract(tool.spec().effect());
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }

    private static String field(String name, String value) {
        return name.length() + ":" + name + "=" + value.length() + ":" + value + "\n";
    }

    private static String effectContract(EffectDescriptor effect) {
        return field("effect.kind", effect.kind().name())
                + field("effect.result", effect.resultPolicy().name())
                + field("effect.idempotency", effect.idempotency().name())
                + field("effect.idempotencyField", effect.idempotencyField().orElse(""))
                + field("effect.recovery", effect.recovery().name())
                + field("effect.reconcileTool", effect.reconcileTool().orElse(""))
                + field("effect.compensationTool", effect.compensationTool().orElse(""))
                + field("effect.risk", effect.risk().name())
                + field("effect.approvalPolicy", effect.approvalPolicy().orElse(""))
                + field("effect.concurrencyKey", effect.concurrencyKeyField().orElse(""))
                + field("effect.timeout", effect.timeout().toString());
    }

    private static Map<String, Object> encode(ToolResult result) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("status", result.status().name());
        value.put("content", result.content());
        value.put("errorCode", result.errorCode());
        value.put("metadata", result.metadata());
        result.structuredJson().ifPresent(json -> value.put("structuredJson", json));
        return Map.copyOf(value);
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

}
