package io.github.ohyusu.longo.opentelemetry;

import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.event.EventCode;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanBuilder;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;

/**
 * Projects one versioned Agent event stream into redacted OpenTelemetry spans
 * and low-cardinality duration metrics.
 *
 * <p>This observer never owns an OpenTelemetry SDK or exporter. Applications
 * configure those concerns and pass their {@link OpenTelemetry} instance. The
 * default mapping intentionally excludes prompts, generated text, tool
 * arguments and results, approval actors, provider response identities, event
 * IDs, exception details and adapter-specific attributes.</p>
 */
public final class OpenTelemetryAgentObserver {
    /**
     * Agent event envelope version understood by this mapping.
     */
    public static final int SUPPORTED_EVENT_SCHEMA_VERSION = AgentEvent.CURRENT_SCHEMA_VERSION;
    private static final String INSTRUMENTATION_SCOPE = "io.github.ohyusu.longo.opentelemetry";
    private static final String EVENT_NAME = "longo.event";
    private static final AttributeKey<String> RUN_ID = AttributeKey.stringKey("longo.run.id");
    private static final AttributeKey<String> TURN_ID = AttributeKey.stringKey("longo.turn.id");
    private static final AttributeKey<String> TOOL_CALL_ID = AttributeKey.stringKey("longo.tool_call.id");
    private static final AttributeKey<String> AGENT_ID = AttributeKey.stringKey("longo.id");
    private static final AttributeKey<String> AGENT_VERSION = AttributeKey.stringKey("longo.version");
    private static final AttributeKey<String> MODEL_ID = AttributeKey.stringKey("longo.model.id");
    private static final AttributeKey<String> TOOL_NAME = AttributeKey.stringKey("longo.tool.name");
    private static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("longo.outcome");
    private static final AttributeKey<String> RUN_TERMINATION =
            AttributeKey.stringKey("longo.run.termination");
    private static final AttributeKey<String> TOOL_OUTCOME = AttributeKey.stringKey("longo.tool.outcome");
    private static final AttributeKey<String> TOOL_DISPOSITION =
            AttributeKey.stringKey("longo.tool.disposition");
    private static final AttributeKey<String> EVENT_CODE = AttributeKey.stringKey("longo.event.code");
    private static final AttributeKey<Long> EVENT_SEQUENCE = AttributeKey.longKey("longo.event.sequence");
    private static final AttributeKey<Long> EVENT_SCHEMA_VERSION =
            AttributeKey.longKey("longo.event.schema_version");
    private static final AttributeKey<Long> INPUT_TOKENS = AttributeKey.longKey("longo.usage.input_tokens");
    private static final AttributeKey<Long> OUTPUT_TOKENS =
            AttributeKey.longKey("longo.usage.output_tokens");
    private static final AttributeKey<Boolean> INPUT_TOKENS_REPORTED =
            AttributeKey.booleanKey("longo.usage.input_tokens_reported");
    private static final AttributeKey<Boolean> OUTPUT_TOKENS_REPORTED =
            AttributeKey.booleanKey("longo.usage.output_tokens_reported");
    private static final AttributeKey<Boolean> COST_REPORTED =
            AttributeKey.booleanKey("longo.usage.cost_reported");
    private static final AttributeKey<Boolean> USAGE_COMPLETE =
            AttributeKey.booleanKey("longo.usage.complete");
    private static final AttributeKey<Long> PROVIDER_TURNS =
            AttributeKey.longKey("longo.run.provider_turns");
    private static final AttributeKey<Long> TOOL_CALLS = AttributeKey.longKey("longo.run.tool_calls");
    private final Tracer tracer;
    private final DoubleHistogram runDuration;
    private final DoubleHistogram modelDuration;
    private final DoubleHistogram toolDuration;

    /**
     * Creates a stateless observer backed by the application's OTel instance.
     *
     * @param openTelemetry application-owned OpenTelemetry API
     */
    public OpenTelemetryAgentObserver(OpenTelemetry openTelemetry) {
        Objects.requireNonNull(openTelemetry, "openTelemetry");
        this.tracer = openTelemetry.getTracer(INSTRUMENTATION_SCOPE);
        Meter meter = openTelemetry.getMeter(INSTRUMENTATION_SCOPE);
        this.runDuration = histogram(meter, "longo.run.duration", "Agent run duration");
        this.modelDuration = histogram(meter, "longo.model.duration", "Dispatched model call duration");
        this.toolDuration = histogram(meter, "longo.tool.duration", "Dispatched tool call duration");
    }

    /**
     * Observes a run using the caller's current OTel context as its parent.
     * Subscribe immediately after {@code AgentRunner.start}; late subscription
     * remains valid because the reference runner replays its bounded history.
     *
     * @param handle live run handle
     * @return observation stage completed after a valid terminal event and publisher end;
     *         completing, cancelling or timing out its future affects only the caller's wait
     */
    public CompletionStage<Void> observe(AgentRunHandle handle) {
        return observe(handle, Context.current());
    }

    /**
     * Observes a run beneath an explicit parent context.
     *
     * @param handle live run handle
     * @param parentContext parent used for the synthetic run span
     * @return observation stage completed after a valid terminal event and publisher end;
     *         completing, cancelling or timing out its future affects only the caller's wait
     */
    public CompletionStage<Void> observe(AgentRunHandle handle, Context parentContext) {
        Objects.requireNonNull(handle, "handle");
        Objects.requireNonNull(parentContext, "parentContext");
        Observation observation = new Observation(handle.id(), parentContext);
        try {
            handle.events().subscribe(observation);
        } catch (RuntimeException subscriptionFailure) {
            observation.subscriptionFailed(subscriptionFailure);
        }
        return observation.completion.minimalCompletionStage();
    }

    private static DoubleHistogram histogram(Meter meter, String name, String description) {
        return meter.histogramBuilder(name).setUnit("s").setDescription(description).build();
    }

    private final class Observation implements Flow.Subscriber<AgentEvent> {
        private final RunId expectedRunId;
        private final Context parentContext;
        private final CompletableFuture<Void> completion = new CompletableFuture<>();
        private final Map<TurnId, TimedSpan> models = new HashMap<>();
        private final Map<ToolCallId, ToolSpan> tools = new HashMap<>();
        private Flow.Subscription subscription;
        private Span root;
        private Instant rootStartedAt;
        private long nextSequence = 1;
        private boolean terminal;

        private Observation(RunId expectedRunId, Context parentContext) {
            this.expectedRunId = Objects.requireNonNull(expectedRunId, "handle.id");
            this.parentContext = parentContext;
        }

        @Override
        public void onSubscribe(Flow.Subscription value) {
            if (subscription != null) {
                value.cancel();
                return;
            }
            subscription = Objects.requireNonNull(value, "subscription");
            value.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(AgentEvent event) {
            if (completion.isDone()) {
                return;
            }
            Instant failureTime = event == null ? Instant.now() : event.occurredAt();
            try {
                accept(Objects.requireNonNull(event, "event"));
            } catch (RuntimeException invalidEvent) {
                if (subscription != null) {
                    subscription.cancel();
                }
                fail(failureTime, invalidEvent);
            }
        }

        @Override
        public void onError(Throwable failure) {
            fail(Instant.now(), new IllegalStateException("Agent event publisher failed", failure));
        }

        @Override
        public void onComplete() {
            if (completion.isDone()) {
                return;
            }
            if (!terminal) {
                fail(Instant.now(),
                        new IllegalStateException("Agent event publisher completed without " + "a terminal run event"));
                return;
            }
            completion.complete(null);
        }

        private void accept(AgentEvent event) {
            validateEnvelope(event);
            if (root == null) {
                if (!event.code().equals(AgentEventCodes.RUN_STARTED)) {
                    throw invalid("first event is not run.started");
                }
                startRoot(event);
            } else if (event.code().equals(AgentEventCodes.RUN_STARTED)) {
                throw invalid("duplicate run.started");
            }

            EventCode code = event.code();
            if (!isNoisy(code)) {
                root.addEvent(EVENT_NAME, eventAttributes(event), event.occurredAt());
            }

            if (code.equals(AgentEventCodes.MODEL_STARTED)) {
                startModel(event);
            } else if (code.equals(AgentEventCodes.MODEL_RESPONSE_OBSERVED)) {
                finishModel(event, "observed", false);
            } else if (code.equals(AgentEventCodes.MODEL_OUTCOME_UNKNOWN)) {
                finishModel(event, "outcome_unknown", true);
            } else if (code.equals(AgentEventCodes.TOOL_STARTED)) {
                startTool(event);
            } else if (isToolTerminal(code)) {
                finishTool(event);
            } else if (isRunTerminal(code)) {
                finishRun(event);
            }
        }

        private void validateEnvelope(AgentEvent event) {
            if (terminal) {
                throw invalid("event follows terminal event");
            }
            if (event.schemaVersion() != SUPPORTED_EVENT_SCHEMA_VERSION) {
                throw invalid("unsupported Agent event schema");
            }
            if (!event.runId().equals(expectedRunId)) {
                throw invalid("event run identity does not match handle");
            }
            if (event.sequence() != nextSequence) {
                throw invalid("Agent event sequence is not contiguous");
            }
            nextSequence++;
        }

        private void startRoot(AgentEvent event) {
            String agentId = required(event, "agentId");
            String agentVersion = required(event, "agentVersion");
            String modelId = required(event, "modelId");
            rootStartedAt = event.occurredAt();
            root = tracer
                .spanBuilder("longo.run")
                .setParent(parentContext)
                .setStartTimestamp(rootStartedAt)
                .setAttribute(RUN_ID, expectedRunId.value())
                .setAttribute(AGENT_ID, agentId)
                .setAttribute(AGENT_VERSION, agentVersion)
                .setAttribute(MODEL_ID, modelId)
                .startSpan();
        }

        private void startModel(AgentEvent event) {
            TurnId turnId = requiredTurn(event);
            if (models.containsKey(turnId)) {
                throw invalid("duplicate model.started");
            }
            SpanBuilder builder = childBuilder("longo.model", event.occurredAt())
                .setAttribute(TURN_ID, turnId.value())
                .setAttribute(MODEL_ID, required(event, "modelId"));
            models.put(turnId, new TimedSpan(builder.startSpan(), event.occurredAt()));
        }

        private void finishModel(AgentEvent event, String outcome, boolean error) {
            TurnId turnId = requiredTurn(event);
            TimedSpan model = models.get(turnId);
            if (model == null) {
                throw invalid("model terminal event has no model.started");
            }
            if (event.code().equals(AgentEventCodes.MODEL_RESPONSE_OBSERVED)) {
                model.span.setAttribute(INPUT_TOKENS, requiredLong(event, "inputTokens"));
                model.span.setAttribute(OUTPUT_TOKENS, requiredLong(event, "outputTokens"));
                model.span.setAttribute(INPUT_TOKENS_REPORTED, requiredBoolean(event, "inputTokensReported"));
                model.span.setAttribute(OUTPUT_TOKENS_REPORTED, requiredBoolean(event, "outputTokensReported"));
                model.span.setAttribute(COST_REPORTED, requiredBoolean(event, "costReported"));
                model.span.setAttribute(USAGE_COMPLETE, requiredBoolean(event, "usageComplete"));
            }
            end(model, event.occurredAt(), outcome, error, modelDuration);
            models.remove(turnId);
        }

        private void startTool(AgentEvent event) {
            TurnId turnId = requiredTurn(event);
            ToolCallId callId = requiredToolCall(event);
            if (tools.containsKey(callId)) {
                throw invalid("duplicate tool.started");
            }
            String toolName = required(event, "toolName");
            SpanBuilder builder = childBuilder("longo.tool", event.occurredAt())
                .setAttribute(TURN_ID, turnId.value())
                .setAttribute(TOOL_CALL_ID, callId.value())
                .setAttribute(TOOL_NAME, toolName);
            tools.put(callId, new ToolSpan(new TimedSpan(builder.startSpan(), event.occurredAt()), turnId, toolName));
        }

        private void finishTool(AgentEvent event) {
            ToolCallId callId = requiredToolCall(event);
            TurnId turnId = requiredTurn(event);
            String toolName = required(event, "toolName");
            ToolResult.Outcome toolOutcome = requiredEnum(event, "outcome", ToolResult.Outcome.class);
            ToolResult.Disposition disposition = requiredEnum(event, "disposition", ToolResult.Disposition.class);
            EventCode code = event.code();
            ToolResult.Outcome expected = code.equals(AgentEventCodes.TOOL_FAILED)
                    ? ToolResult.Outcome.KNOWN_FAILURE
                    : code.equals(AgentEventCodes.TOOL_OUTCOME_UNKNOWN)
                            ? ToolResult.Outcome.UNKNOWN : ToolResult.Outcome.SUCCEEDED;
            if (toolOutcome != expected
                    || ((code.equals(AgentEventCodes.TOOL_RESULT_REJECTED)
                            || toolOutcome == ToolResult.Outcome.UNKNOWN)
                            && disposition != ToolResult.Disposition.STOP)) {
                throw invalid("tool terminal classification is inconsistent");
            }
            ToolSpan tool = tools.get(callId);
            if (tool == null) {
                // Validation and admission may report a known failure without dispatch.
                if (!code.equals(AgentEventCodes.TOOL_FAILED)) {
                    throw invalid("tool terminal event has no tool.started");
                }
                return;
            }
            if (!tool.turnId().equals(turnId) || !tool.toolName().equals(toolName)) {
                throw invalid("tool terminal identity does not match tool.started");
            }
            String outcome;
            boolean error;
            if (event.code().equals(AgentEventCodes.TOOL_SUCCEEDED)) {
                outcome = "succeeded";
                error = false;
            } else if (event.code().equals(AgentEventCodes.TOOL_RESULT_REJECTED)) {
                outcome = "result_rejected";
                error = true;
            } else if (event.code().equals(AgentEventCodes.TOOL_OUTCOME_UNKNOWN)) {
                outcome = "outcome_unknown";
                error = true;
            } else {
                outcome = "failed";
                error = true;
            }
            tool.timed().span.setAttribute(TOOL_OUTCOME, toolOutcome.name());
            tool.timed().span.setAttribute(TOOL_DISPOSITION, disposition.name());
            end(tool.timed(), event.occurredAt(), outcome, error, toolDuration);
            tools.remove(callId);
        }

        private void finishRun(AgentEvent event) {
            String outcome;
            boolean error;
            RunTermination termination;
            // Older producers omit the flag. An explicit false is a valid but
            // incomplete projection, independent of whether child pairs line up.
            boolean truncated = event.attributes().containsKey("eventProjectionComplete")
                    && !requiredBoolean(event, "eventProjectionComplete");
            if (truncated) {
                models.values().forEach(span -> endWithoutMetric(span, event.occurredAt(), "projection_truncated"));
                tools.values().forEach(tool -> endWithoutMetric(tool.timed(), event.occurredAt(), "projection_truncated"));
                models.clear();
                tools.clear();
            }
            if (event.code().equals(AgentEventCodes.RUN_COMPLETED)) {
                if (!models.isEmpty() || !tools.isEmpty()) {
                    throw invalid("completed run has unfinished child operations");
                }
                termination = RunTermination.COMPLETED;
                outcome = "completed";
                error = false;
                addRunCounters(event);
            } else if (event.code().equals(AgentEventCodes.RUN_CANCELLED)) {
                termination = RunTermination.CANCELLED;
                outcome = "cancelled";
                error = false;
                interruptChildren(event.occurredAt(), termination);
            } else {
                termination = requiredEnum(event, "termination", RunTermination.class);
                if (termination == RunTermination.COMPLETED || termination == RunTermination.CANCELLED) {
                    throw invalid("run.failed has a non-failure termination");
                }
                outcome = "failed";
                error = true;
                interruptChildren(event.occurredAt(), termination);
            }
            root.setAttribute(OUTCOME, outcome);
            root.setAttribute(RUN_TERMINATION, termination.name());
            if (error) {
                root.setStatus(StatusCode.ERROR);
            }
            Instant endedAt = notBefore(event.occurredAt(), rootStartedAt);
            root.end(endedAt);
            runDuration.record(secondsBetween(rootStartedAt, endedAt), outcomeAttributes(outcome));
            terminal = true;
            if (truncated) {
                completion.completeExceptionally(new IllegalStateException("Agent event projection was truncated"));
            }
        }

        private void addRunCounters(AgentEvent event) {
            root.setAttribute(PROVIDER_TURNS, requiredLong(event, "providerTurns"));
            root.setAttribute(TOOL_CALLS, requiredLong(event, "toolCalls"));
            root.setAttribute(INPUT_TOKENS, requiredLong(event, "inputTokens"));
            root.setAttribute(OUTPUT_TOKENS, requiredLong(event, "outputTokens"));
            root.setAttribute(INPUT_TOKENS_REPORTED, requiredBoolean(event, "inputTokensReported"));
            root.setAttribute(OUTPUT_TOKENS_REPORTED, requiredBoolean(event, "outputTokensReported"));
            root.setAttribute(COST_REPORTED, requiredBoolean(event, "costReported"));
            root.setAttribute(USAGE_COMPLETE, requiredBoolean(event, "usageComplete"));
        }

        private void interruptChildren(Instant endedAt, RunTermination termination) {
            String modelOutcome = switch (termination) {
                case MODEL_OUTCOME_UNKNOWN -> "outcome_unknown";
                case MODEL_FAILURE -> "failed";
                default -> "interrupted";
            };
            boolean modelError = termination != RunTermination.CANCELLED;
            models
                .values()
                .forEach(model -> end(model, endedAt, modelOutcome, modelError, modelDuration));
            tools
                .values()
                .forEach(tool -> end(tool.timed(), endedAt, "interrupted", termination != RunTermination.CANCELLED, toolDuration));
            models.clear();
            tools.clear();
        }

        private SpanBuilder childBuilder(String name, Instant startedAt) {
            return tracer
                .spanBuilder(name)
                .setParent(root.storeInContext(parentContext))
                .setStartTimestamp(startedAt)
                .setAttribute(RUN_ID, expectedRunId.value());
        }

        private void fail(Instant failedAt, RuntimeException failure) {
            if (completion.isDone()) {
                return;
            }
            if (root != null && !terminal) {
                models
                    .values()
                    .forEach(span -> endWithoutMetric(span, failedAt, "invalid_event_stream"));
                tools
                    .values()
                    .forEach(tool -> endWithoutMetric(tool.timed(), failedAt, "invalid_event_stream"));
                root.setAttribute(OUTCOME, "invalid_event_stream");
                root.setStatus(StatusCode.ERROR);
                root.end(notBefore(failedAt, rootStartedAt));
            }
            completion.completeExceptionally(failure);
        }

        private void subscriptionFailed(RuntimeException failure) {
            fail(Instant.now(), new IllegalStateException("Could not subscribe to Agent events", failure));
        }

        private Attributes eventAttributes(AgentEvent event) {
            AttributesBuilder attributes = Attributes
                .builder()
                .put(EVENT_CODE, event.code().value())
                .put(EVENT_SEQUENCE, event.sequence())
                .put(EVENT_SCHEMA_VERSION, (long) event.schemaVersion());
            event
                .turnId()
                .ifPresent(value -> attributes.put(TURN_ID, value.value()));
            event
                .toolCallId()
                .ifPresent(value -> attributes.put(TOOL_CALL_ID, value.value()));
            return attributes.build();
        }

    }

    private static void end(TimedSpan timed, Instant requestedEnd, String outcome, boolean error,
            DoubleHistogram duration) {
        Instant endedAt = notBefore(requestedEnd, timed.startedAt);
        timed.span.setAttribute(OUTCOME, outcome);
        if (error) {
            timed.span.setStatus(StatusCode.ERROR);
        }
        timed.span.end(endedAt);
        duration.record(secondsBetween(timed.startedAt, endedAt), outcomeAttributes(outcome));
    }

    private static void endWithoutMetric(TimedSpan timed, Instant requestedEnd, String outcome) {
        timed.span.setAttribute(OUTCOME, outcome);
        timed.span.setStatus(StatusCode.ERROR);
        timed.span.end(notBefore(requestedEnd, timed.startedAt));
    }

    private static String required(AgentEvent event, String name) {
        String value = event.attributes().get(name);
        if (value == null || value.isBlank()) {
            throw invalid("required event attribute is missing: " + name);
        }
        return value;
    }

    private static <E extends Enum<E>> E requiredEnum(AgentEvent event, String name, Class<E> type) {
        try {
            return Enum.valueOf(type, required(event, name));
        } catch (IllegalArgumentException invalidValue) {
            throw invalid("invalid event classification: " + name);
        }
    }

    private static long requiredLong(AgentEvent event, String name) {
        try {
            long value = Long.parseLong(required(event, name));
            if (value < 0) {
                throw new NumberFormatException("negative");
            }
            return value;
        } catch (NumberFormatException invalidNumber) {
            throw invalid("event attribute is not a non-negative integer: " + name);
        }
    }

    private static boolean requiredBoolean(AgentEvent event, String name) {
        String value = required(event, name);
        if (value.equals("true")) {
            return true;
        }
        if (value.equals("false")) {
            return false;
        }
        throw invalid("event attribute is not a boolean: " + name);
    }

    private static TurnId requiredTurn(AgentEvent event) {
        return event
            .turnId()
            .orElseThrow(() -> invalid("event has no turn identity"));
    }

    private static ToolCallId requiredToolCall(AgentEvent event) {
        return event
            .toolCallId()
            .orElseThrow(() -> invalid("event has no tool-call identity"));
    }

    private static boolean isNoisy(EventCode code) {
        return code.equals(AgentEventCodes.MODEL_DELTA) || code.equals(AgentEventCodes.MODEL_TOOL_CALL_DELTA)
                || code.equals(AgentEventCodes.MODEL_PROVIDER_EVENT);
    }

    private static boolean isToolTerminal(EventCode code) {
        return code.equals(AgentEventCodes.TOOL_SUCCEEDED) || code.equals(AgentEventCodes.TOOL_FAILED)
                || code.equals(AgentEventCodes.TOOL_RESULT_REJECTED)
                || code.equals(AgentEventCodes.TOOL_OUTCOME_UNKNOWN);
    }

    private static boolean isRunTerminal(EventCode code) {
        return code.equals(AgentEventCodes.RUN_COMPLETED) || code.equals(AgentEventCodes.RUN_FAILED)
                || code.equals(AgentEventCodes.RUN_CANCELLED);
    }

    private static Attributes outcomeAttributes(String outcome) {
        return Attributes.of(OUTCOME, outcome);
    }

    private static Instant notBefore(Instant candidate, Instant floor) {
        return candidate.isBefore(floor) ? floor : candidate;
    }

    private static double secondsBetween(Instant start, Instant end) {
        Duration duration = Duration.between(start, end);
        if (duration.isNegative()) {
            return 0;
        }
        return duration.getSeconds() + duration.getNano() / 1_000_000_000d;
    }

    private static IllegalStateException invalid(String reason) {
        return new IllegalStateException("Invalid Agent event stream: " + reason);
    }

    private record ToolSpan(TimedSpan timed, TurnId turnId, String toolName) {}

    private record TimedSpan(Span span, Instant startedAt) {
        private TimedSpan {
            Objects.requireNonNull(span, "span");
            Objects.requireNonNull(startedAt, "startedAt");
        }
    }
}
