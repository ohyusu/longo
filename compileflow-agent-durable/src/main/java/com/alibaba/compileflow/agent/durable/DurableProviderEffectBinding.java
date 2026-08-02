package com.alibaba.compileflow.agent.durable;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.internal.AgentLoopState.Failure;
import com.alibaba.compileflow.agent.api.internal.AgentModelBudget;
import com.alibaba.compileflow.agent.api.internal.AgentTranscript;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelExecutionException;
import com.alibaba.compileflow.agent.api.model.ModelFailureKind;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.ModelTool;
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
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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

    private static final Set<String> INPUT_FIELDS =
            Set.of("runId", "turnId", "deadline", "messages");
    private static final Set<String> OUTPUT_FIELDS =
            Set.of("modelResult", "agentFailure");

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
                DurableAgentContracts.digest(
                        "compileflow-agent-durable/provider-input/v3\n" + contract),
                DurableAgentContracts.digest(
                        "compileflow-agent-durable/provider-output/v2\n" + contract));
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
            throw new KnownEffectFailureException(
                    "AGENT_PROVIDER_CONTEXT_MISMATCH",
                    "Effect context does not match provider binding definition");
        }
        RunId runId;
        TurnId turnId;
        Instant runDeadline;
        ModelRequest request;
        try {
            Map<String, Object> payload = DurableAgentCodec.exactMap(
                    input, INPUT_FIELDS, "provider input");
            runId = RunId.of(DurableAgentCodec.text(payload, "runId"));
            turnId = TurnId.of(DurableAgentCodec.text(payload, "turnId"));
            runDeadline = instant(
                    DurableAgentCodec.text(payload, "deadline"));
            List<AgentMessage> messages = DurableAgentCodec.decodeMessages(
                    payload.get("messages"));
            AgentTranscript.effectiveModelContext(messages);
            request = new ModelRequest(
                    messages,
                    tools,
                    agent.modelOptions(),
                    agent.outputSchema());
            AgentModelBudget.enforceInput(request, agent.budget());
        } catch (Failure rejected) {
            throw new KnownEffectFailureException(
                    rejected.reasonCode(), rejected.getMessage(), rejected);
        } catch (IllegalArgumentException rejected) {
            throw new KnownEffectFailureException(
                    "AGENT_PROVIDER_INPUT_INVALID",
                    rejected.getMessage(),
                    rejected);
        }
        if (!Instant.now().isBefore(runDeadline)) {
            return expired();
        }
        Instant effectiveDeadline = earlier(
                runDeadline, context.deadline());
        AtomicBoolean cancelled = new AtomicBoolean();
        ModelCallContext callContext = new ModelCallContext(
                runId,
                turnId,
                effectiveDeadline,
                cancelled::get);

        ModelResponse response;
        try {
            response = await(
                    agent.model().generate(request, callContext, ignored -> {
                        // Durable deltas require an explicit bounded Outbox adapter.
                    }),
                    effectiveDeadline,
                    cancelled);
        } catch (ModelExecutionException failure) {
            if (failure.kind() == ModelFailureKind.UNKNOWN) {
                throw failure;
            }
            throw new KnownEffectFailureException(
                    failure.errorCode(), failure.getMessage(), failure);
        }
        return Map.of(
                "modelResult", DurableAgentCodec.encodeResponse(response),
                "agentFailure", Map.of());
    }

    /**
     * Encodes the stable Provider Effect input used by generated topology.
     *
     * @param runId owning logical Agent run
     * @param turnId current Agent turn
     * @param deadline absolute logical Agent run deadline
     * @param messages effective model transcript
     * @return deeply portable Effect input
     */
    public static Map<String, Object> input(
            RunId runId,
            TurnId turnId,
            Instant deadline,
            List<AgentMessage> messages) {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(deadline, "deadline");
        Objects.requireNonNull(messages, "messages");
        if (messages.isEmpty()) {
            throw new IllegalArgumentException("messages must not be empty");
        }
        return Map.of(
                "runId", runId.value(),
                "turnId", turnId.value(),
                "deadline", deadline.toString(),
                "messages", DurableAgentCodec.encodeMessages(messages));
    }

    /** Decodes one committed Provider Effect output without losing metadata. */
    public static ModelResponse result(Map<String, Object> output) {
        Objects.requireNonNull(output, "output");
        if (!output.keySet().equals(OUTPUT_FIELDS)) {
            throw new IllegalArgumentException(
                    "Provider output has unsupported fields");
        }
        if (!DurableAgentCodec.map(
                        output.get("agentFailure"), "agentFailure")
                .isEmpty()) {
            throw new IllegalStateException(
                    "Provider Effect ended with an Agent failure");
        }
        return DurableAgentCodec.decodeResponse(
                output.get("modelResult"), "modelResult");
    }

    private static Map<String, Object> expired() {
        return Map.of(
                "modelResult", Map.of(),
                "agentFailure", Map.of(
                        "termination", "BUDGET_EXHAUSTED",
                        "reasonCode", "budget.duration",
                        "reason", "Run duration budget was exhausted"));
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

    private static String agentContract(Agent agent) {
        StringBuilder canonical = new StringBuilder("agent-model-contract/v1\n");
        DurableAgentContracts.append(canonical, "agent.id", agent.id().value());
        DurableAgentContracts.append(canonical, "agent.version", agent.version());
        DurableAgentContracts.append(canonical, "instructions", agent.instructions());
        DurableAgentContracts.append(canonical, "model.id", agent.modelId());
        DurableAgentContracts.appendBudget(canonical, "budget", agent.budget());
        DurableAgentContracts.append(
                canonical,
                "model.toolCalling",
                Boolean.toString(agent.modelCapabilities().toolCalling()));
        DurableAgentContracts.append(
                canonical,
                "model.structuredOutput",
                Boolean.toString(agent.modelCapabilities().structuredOutput()));
        for (Tool tool : agent.tools()) {
            ToolSpec spec = tool.spec();
            DurableAgentContracts.append(canonical, "tool.name", spec.name());
            DurableAgentContracts.append(
                    canonical, "tool.description", spec.description());
            DurableAgentContracts.append(
                    canonical, "tool.dialect", spec.schemaDialect().uri());
            DurableAgentContracts.append(
                    canonical, "tool.input", spec.inputJsonSchema());
            DurableAgentContracts.append(
                    canonical, "tool.output", spec.outputJsonSchema().orElse(""));
            DurableAgentContracts.appendEffect(
                    canonical, "tool.effect", spec.effect());
            spec.requiredCapabilities().forEach(
                    value -> DurableAgentContracts.append(
                            canonical, "tool.capability", value));
            spec.metadata().entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(entry -> DurableAgentContracts.append(
                            canonical,
                            "tool.metadata." + entry.getKey(),
                            entry.getValue()));
        }
        appendValue(canonical, "model.options", agent.modelOptions());
        agent.outputSchema().ifPresent(schema -> {
            DurableAgentContracts.append(canonical, "output.name", schema.name());
            DurableAgentContracts.append(
                    canonical, "output.description", schema.description());
            DurableAgentContracts.append(
                    canonical, "output.dialect", schema.dialect().uri());
            DurableAgentContracts.append(canonical, "output.schema", schema.schema());
        });
        return canonical.toString();
    }

    private static void appendValue(StringBuilder output, String name, Object value) {
        if (value == null) {
            DurableAgentContracts.append(output, name, "null");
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
            DurableAgentContracts.append(
                    output, name, value.getClass().getName() + ':' + value);
        }
    }

}
