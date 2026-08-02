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
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Binds one exact Tool contract to one CompileFlow Durable Effect.
 *
 * <p>PURE and OBSERVE tools are recorded and may be safely re-executed after
 * an uncertain attempt. WRITE tools retain their declared keyed retry,
 * reconcile, or manual-review semantics. The ordinary Agent
 * {@code ToolHandler} deliberately is not reused: it cannot observe the
 * Durable occurrence identity or provider idempotency key. The explicit
 * executor below makes that safety boundary impossible to miss.
 */
public final class DurableToolEffectBinding implements ProcessEffectBinding {

    private static final Set<String> CALL_FIELDS =
            Set.of(
                    "runId", "turnId", "callId", "toolName",
                    "argumentsJson", "deadline", "context");
    private static final Set<String> OUTPUT_FIELDS =
            Set.of("toolResult", "agentFailure");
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
     * @param recovery authoritative provider lookup for an uncertain WRITE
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
        if (!definition.ref().equals(context.effect())) {
            throw new KnownEffectFailureException(
                    "AGENT_TOOL_CONTEXT_MISMATCH",
                    "Effect context does not match binding definition");
        }
        Invocation invocation;
        try {
            invocation = invocation(input, context);
        } catch (IllegalArgumentException rejected) {
            throw new KnownEffectFailureException(
                    "AGENT_TOOL_INPUT_INVALID",
                    rejected.getMessage(),
                    rejected);
        }
        if (!Instant.now().isBefore(invocation.runDeadline())) {
            return expired();
        }
        ProcessEffectContext effectiveContext = withDeadline(
                context, earlier(invocation.runDeadline(), context.deadline()));
        ToolResult result = Objects.requireNonNull(
                executor.execute(invocation.value(), effectiveContext),
                "Durable tool executor returned null");
        if (result.status() == ToolResult.Status.UNKNOWN) {
            throw new IllegalStateException(
                    "Durable tool reported an uncertain external outcome: "
                            + result.errorCode());
        }
        return output(result);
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
                    output(result));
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
     * @param runId owning logical Agent run
     * @param turnId owning Agent turn
     * @param deadline absolute logical Agent run deadline
     * @param requestContext bounded request metadata
     * @return deeply portable Effect input
     */
    public static Map<String, Object> input(
            ToolCall call,
            RunId runId,
            TurnId turnId,
            Instant deadline,
            Map<String, String> requestContext) {
        Objects.requireNonNull(call, "call");
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(deadline, "deadline");
        Map<String, Object> portable = new LinkedHashMap<>();
        portable.put("runId", runId.value());
        portable.put("turnId", turnId.value());
        portable.put("callId", call.id().value());
        portable.put("toolName", call.toolName());
        portable.put("argumentsJson", call.argumentsJson());
        portable.put("deadline", deadline.toString());
        portable.put(
                "context",
                Map.copyOf(Objects.requireNonNull(
                        requestContext, "requestContext")));
        return Map.of("toolCall", Map.copyOf(portable));
    }

    /** Decodes an Effect output back to the authoritative Agent result type. */
    public static ToolResult result(Map<String, Object> output) {
        Objects.requireNonNull(output, "output");
        if (!output.keySet().equals(OUTPUT_FIELDS)) {
            throw new IllegalArgumentException(
                    "Effect output has unsupported fields");
        }
        return decodeResult(output.get("toolResult"));
    }

    static ToolResult decodeResult(Object encoded) {
        Map<String, Object> value = DurableAgentCodec.map(
                encoded, "toolResult");
        Set<String> fields = value.keySet();
        if (!fields.equals(RESULT_FIELDS)
                && !fields.equals(STRUCTURED_RESULT_FIELDS)) {
            throw new IllegalArgumentException(
                    "toolResult contains unsupported fields: " + fields);
        }
        ToolResult.Status status = ToolResult.Status.valueOf(
                DurableAgentCodec.text(value, "status"));
        String content = DurableAgentCodec.text(value, "content");
        String errorCode = DurableAgentCodec.text(value, "errorCode");
        Map<String, String> metadata = DurableAgentCodec.stringMap(
                value.get("metadata"), "metadata");
        Object structured = value.get("structuredJson");
        Optional<String> structuredJson = structured == null
                ? Optional.empty()
                : Optional.of(DurableAgentCodec.requireString(
                        structured, "structuredJson"));
        return new ToolResult(status, content, errorCode, metadata, structuredJson);
    }

    private Invocation invocation(
            Map<String, Object> input, ProcessEffectContext context) {
        Map<String, Object> payload = DurableAgentCodec.exactMap(
                input, Set.of("toolCall"), "Effect input");
        Map<String, Object> call = DurableAgentCodec.exactMap(
                payload.get("toolCall"), CALL_FIELDS, "toolCall");
        String toolName = DurableAgentCodec.text(call, "toolName");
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
        return new Invocation(
                new ToolInvocation(
                        RunId.of(DurableAgentCodec.text(call, "runId")),
                        TurnId.of(DurableAgentCodec.text(call, "turnId")),
                        ToolCallId.of(DurableAgentCodec.text(call, "callId")),
                        toolName,
                        DurableAgentCodec.text(call, "argumentsJson"),
                        DurableAgentCodec.stringMap(
                                call.get("context"), "context")),
                instant(DurableAgentCodec.text(call, "deadline")));
    }

    private static ProcessEffectDefinition definition(
            ProcessEffectRef ref,
            Tool tool,
            EffectRetryDefinition retry,
            Recovery recovery) {
        EffectDescriptor effect = tool.spec().effect();
        if (effect.kind() != EffectKind.WRITE) {
            if (recovery != null) {
                throw new IllegalArgumentException(
                        "Only reconcilable WRITE tools may declare recovery");
            }
            return new ProcessEffectDefinition(
                    ref,
                    EffectExecutionKind.RECORDED,
                    EffectAttemptSemantics.AT_LEAST_ONCE,
                    EffectIdempotencyMode.NONE,
                    UnknownOutcomeStrategy.REEXECUTE,
                    retry,
                    effect.timeout(),
                    schemaDigest(tool, true),
                    schemaDigest(tool, false));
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
        StringBuilder canonical = new StringBuilder(input
                ? "compileflow-agent-durable/tool-input/v3\n"
                : "compileflow-agent-durable/tool-output/v2\n");
        DurableAgentContracts.append(canonical, "name", tool.spec().name());
        DurableAgentContracts.append(
                canonical, "dialect", tool.spec().schemaDialect().uri());
        DurableAgentContracts.append(
                canonical,
                "schema",
                input
                        ? tool.spec().inputJsonSchema()
                        : tool.spec().outputJsonSchema().orElse("<unstructured>"));
        DurableAgentContracts.appendEffect(
                canonical, "effect", tool.spec().effect());
        return DurableAgentContracts.digest(canonical.toString());
    }

    static Map<String, Object> encodeResult(ToolResult result) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("status", result.status().name());
        value.put("content", result.content());
        value.put("errorCode", result.errorCode());
        value.put("metadata", result.metadata());
        result.structuredJson().ifPresent(json -> value.put("structuredJson", json));
        return Map.copyOf(value);
    }

    private static Map<String, Object> output(ToolResult result) {
        return Map.of(
                "toolResult", encodeResult(result),
                "agentFailure", Map.of());
    }

    private static Map<String, Object> expired() {
        ToolResult result = ToolResult.terminalFailure(
                "budget.duration", "Run duration budget was exhausted");
        return Map.of(
                "toolResult", encodeResult(result),
                "agentFailure", Map.of(
                        "termination", "BUDGET_EXHAUSTED",
                        "reasonCode", "budget.duration",
                        "reason", "Run duration budget was exhausted"));
    }

    private static ProcessEffectContext withDeadline(
            ProcessEffectContext context, Instant deadline) {
        return new ProcessEffectContext(
                context.runId(),
                context.effectExecutionId(),
                context.effect(),
                context.boundarySequence(),
                context.attempt(),
                context.idempotencyKey(),
                deadline,
                context.application());
    }

    private static Instant earlier(Instant first, Instant second) {
        return first.isBefore(second) ? first : second;
    }

    private static Instant instant(String value) {
        try {
            return Instant.parse(value);
        } catch (java.time.format.DateTimeParseException invalid) {
            throw new IllegalArgumentException(
                    "deadline must be an ISO-8601 Instant", invalid);
        }
    }

    private record Invocation(
            ToolInvocation value, Instant runDeadline) {

        private Invocation {
            value = Objects.requireNonNull(value, "value");
            runDeadline = Objects.requireNonNull(
                    runDeadline, "runDeadline");
        }
    }

}
