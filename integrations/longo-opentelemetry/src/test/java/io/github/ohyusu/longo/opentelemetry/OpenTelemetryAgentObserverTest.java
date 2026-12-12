package io.github.ohyusu.longo.opentelemetry;

import io.github.ohyusu.longo.api.event.EventCode;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunState;
import io.github.ohyusu.longo.api.runtime.ControlResult;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.testkit.EventProbe;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenTelemetryAgentObserverTest {
    private static final AttributeKey<String> OUTCOME = AttributeKey.stringKey("longo.outcome");
    private static final AttributeKey<String> TOOL_OUTCOME = AttributeKey.stringKey("longo.tool.outcome");
    private static final AttributeKey<String> TOOL_DISPOSITION =
            AttributeKey.stringKey("longo.tool.disposition");
    private InMemorySpanExporter spanExporter;
    private InMemoryMetricReader metricReader;
    private OpenTelemetrySdk openTelemetry;
    private OpenTelemetryAgentObserver observer;

    @BeforeEach
    void setUp() {
        spanExporter = InMemorySpanExporter.create();
        metricReader = InMemoryMetricReader.create();
        SdkTracerProvider tracerProvider =
                SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(spanExporter)).build();
        SdkMeterProvider meterProvider = SdkMeterProvider.builder().registerMetricReader(metricReader).build();
        openTelemetry = OpenTelemetrySdk
            .builder()
            .setTracerProvider(tracerProvider)
            .setMeterProvider(meterProvider)
            .build();
        observer = new OpenTelemetryAgentObserver(openTelemetry);
    }

    @AfterEach
    void tearDown() {
        openTelemetry.close();
    }

    @Test
    void incompleteProjectionReportsTruncationForMissingPairsAndUnfinishedChildren() {
        for (boolean partial : List.of(false, true)) {
            RunId id = RunId.of("run_partial");
            var events = new java.util.ArrayList<AgentEvent>();
            events.add(event(id, 1, 0, AgentEventCodes.RUN_STARTED, null, null,
                    Map.of("agentId", "agent-a", "agentVersion", "v1", "modelId", "model-a")));
            if (partial) {
                events.add(event(id, 2, 1, AgentEventCodes.MODEL_STARTED, TurnId.of("turn"), null,
                        Map.of("modelId", "model-a")));
            }
            var attributes = new java.util.HashMap<>(completedAttributes("not-exported"));
            attributes.put("eventProjectionComplete", "false");
            events.add(event(id, events.size() + 1, 2, AgentEventCodes.RUN_COMPLETED, null, null, attributes));
            assertThatThrownBy(() -> observer.observe(new FixedHandle(id, events)).toCompletableFuture().join())
                    .hasRootCauseMessage("Agent event projection was truncated");
            var root = span(spanExporter.getFinishedSpanItems(), "longo.run");
            assertThat(root.getAttributes().get(OUTCOME)).isEqualTo("completed");
            spanExporter.reset();
        }
    }

    @Test
    void observesARealRunnerWithoutExportingConversationContent() {
        String inputSecret = "prompt-secret-64bd";
        String instructionSecret = "instruction-secret-48ac";
        String outputSecret = "answer-secret-15f2";
        ScriptedModel model = new ScriptedModel("test:model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("msg_answer"), outputSecret, List.of())));
        Agent agent =
                Agent
            .builder()
            .id("support-agent")
            .version("2026.08")
            .instructions(instructionSecret)
            .model(model)
            .build();
        Span upstream = openTelemetry.getTracer("test").spanBuilder("upstream.request").startSpan();
        EventProbe events = new EventProbe();

        try (var runner = AgentRunners.create()) {
            AgentRunHandle handle = runner.start(agent, AgentRequest.text(inputSecret));
            handle.events().subscribe(events);
            CompletionStage<Void> observed = observer.observe(handle, upstream.storeInContext(Context.root()));

            assertThat(handle.await().text()).isEqualTo(outputSecret);
            observed.toCompletableFuture().join();
            events.await(Duration.ofSeconds(5));
        } finally {
            upstream.end();
        }

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertThat(spans)
            .extracting(SpanData::getName)
            .containsExactlyInAnyOrder("upstream.request", "longo.run", "longo.model");
        SpanData parent = span(spans, "upstream.request");
        SpanData run = span(spans, "longo.run");
        SpanData modelSpan = span(spans, "longo.model");
        AgentEvent accepted = events
            .events()
            .stream()
            .filter(event -> event.code().equals(AgentEventCodes.MODEL_RESPONSE_OBSERVED))
            .findFirst()
            .orElseThrow();
        assertThat(accepted.schemaVersion()).isEqualTo(2);
        assertThat(accepted.attributes())
            .containsEntry("contentDigestVersion", "compileflow.message-content.v2")
            .containsEntry("contentSha256", "5a0d8a6892906f44eeb7f1aa940e3d1f7e07bd32bb98bf9a772af80eac632680");
        assertThat(modelSpan.getAttributes().get(OUTCOME)).isEqualTo("observed");
        assertThat(run.getParentSpanId()).isEqualTo(parent.getSpanId());
        assertThat(modelSpan.getTraceId()).isEqualTo(run.getTraceId());
        assertThat(modelSpan.getParentSpanId()).isEqualTo(run.getSpanId());
        assertThat(run.getAttributes().get(AttributeKey.stringKey("longo.id"))).isEqualTo("support-agent");
        assertThat(run.getEvents()).allMatch(event -> event.getName().equals("longo.event"));

        String exported = exportedText(spans, metricReader.collectAllMetrics());
        assertThat(exported).doesNotContain(inputSecret).doesNotContain(instructionSecret).doesNotContain(outputSecret);
        assertThat(exported).doesNotContain("contentSha256").doesNotContain("contentDigestVersion");
        assertMetricLabelsAreOnlyOutcomes(metricReader.collectAllMetrics());
        assertThat(metricReader.collectAllMetrics())
            .extracting(MetricData::getName)
            .containsExactlyInAnyOrder("longo.run.duration", "longo.model.duration");
    }

    @Test
    void propagatesAnExplicitRequestContextIntoModelAndToolCallbacks() {
        var tracer = openTelemetry.getTracer("application");
        Span upstream = tracer.spanBuilder("request").startSpan();
        Context requestContext = upstream.storeInContext(Context.root());
        var call = new ToolCall(ToolCallId.of("lookup_1"), "lookup", "{}");
        var script = new ScriptedModel("test:model")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("proposal"), "", List.of(call))))
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("final"), "done", List.of())));

        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return script.id();
            }

            @Override
            public ModelCapabilities capabilities() {
                return script.capabilities();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> events) {
                try (var scope = requestContext.makeCurrent()) {
                    tracer.spanBuilder("application.model").startSpan().end();
                    return script.generate(request, context, events);
                }
            }
        };
        Tool tool = Tool.builder("lookup").description("Look up a value").inputSchema("{\"type\":\"object\"}")
            .effect(EffectKind.READ_ONLY).synchronous((invocation, context) -> {
                try (var scope = requestContext.makeCurrent()) {
                    tracer.spanBuilder("application.tool").startSpan().end();
                    return ToolResult.success("found");
                }
            }).build();
        Agent agent = Agent.builder().id("lookup-agent").version("1").instructions("Look up a value")
            .model(model).tool(tool).build();
        try (var runner = AgentRunners.create()) {
            var handle = runner.start(agent, AgentRequest.text("lookup"));
            var telemetry = observer.observe(handle, requestContext);
            assertThat(handle.await().text()).isEqualTo("done");
            telemetry.toCompletableFuture().join();
        } finally {
            upstream.end();
        }

        var spans = spanExporter.getFinishedSpanItems();
        String parentId = upstream.getSpanContext().getSpanId();
        assertThat(span(spans, "longo.run").getParentSpanId()).isEqualTo(parentId);
        assertThat(span(spans, "application.tool").getParentSpanId()).isEqualTo(parentId);
        assertThat(spans).filteredOn(span -> span.getName().equals("application.model"))
            .hasSize(2).allMatch(span -> span.getParentSpanId().equals(parentId));
    }

    @Test
    void mapsDispatchedOperationsButDropsSensitiveAndArbitraryAttributes() {
        String secretArguments = "arguments-secret-8e7a";
        String secretResult = "result-secret-b38c";
        String secretProvider = "provider-response-secret-748e";
        RunId runId = RunId.of("run_redaction");
        TurnId turnId = TurnId.of("turn_1");
        ToolCallId toolCallId = ToolCallId.of("call_tool");
        List<AgentEvent> events = new ArrayList<>();
        events.add(
                event(runId, 1, 0, AgentEventCodes.RUN_STARTED, null, null,
                        Map.of("agentId", "agent-a", "agentVersion", "v1", "modelId", "model-a")));
        events.add(event(runId, 2, 1, AgentEventCodes.MODEL_STARTED, turnId, null, Map.of("modelId", "model-a")));
        events.add(
                event(runId, 3, 2, AgentEventCodes.MODEL_PROVIDER_EVENT, turnId, null,
                        Map.of("providerResponseId", secretProvider, "payload", secretResult)));
        events.add(
                event(runId, 4, 3, AgentEventCodes.MODEL_RESPONSE_OBSERVED, turnId, null,
                        Map.of("finishReason", secretProvider, "inputTokens", "7", "outputTokens", "3",
                                "inputTokensReported", "true", "outputTokensReported", "true", "costReported", "false",
                                "usageComplete", "false", "toolCalls", "1", "prompt", secretArguments)));
        events.add(
                event(runId, 5, 4, AgentEventCodes.TOOL_STARTED, turnId, toolCallId,
                        Map.of("toolName", "lookup", "arguments", secretArguments)));
        events.add(
                event(runId, 6, 5, AgentEventCodes.TOOL_SUCCEEDED, turnId, toolCallId,
                        Map.of("toolName", "lookup", "outcome", "SUCCEEDED", "disposition", "CONTINUE", "errorCode",
                                secretResult, "handlerOutcome", secretResult, "structuredJson", secretResult)));
        events.add(event(runId, 7, 6, AgentEventCodes.RUN_COMPLETED, null, null, completedAttributes(secretResult)));

        observer.observe(new FixedHandle(runId, events)).toCompletableFuture().join();

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        assertThat(spans)
            .extracting(SpanData::getName)
            .containsExactlyInAnyOrder("longo.run", "longo.model", "longo.tool");
        SpanData tool = span(spans, "longo.tool");
        assertThat(tool.getAttributes().get(TOOL_OUTCOME)).isEqualTo("SUCCEEDED");
        assertThat(tool.getAttributes().get(TOOL_DISPOSITION)).isEqualTo("CONTINUE");
        String exported = exportedText(spans, metricReader.collectAllMetrics());
        assertThat(exported)
            .doesNotContain(secretArguments)
            .doesNotContain(secretResult)
            .doesNotContain(secretProvider)
            .doesNotContain("providerResponseId")
            .doesNotContain("structuredJson");
        assertMetricLabelsAreOnlyOutcomes(metricReader.collectAllMetrics());
        assertThat(metricReader.collectAllMetrics())
            .extracting(MetricData::getName)
            .containsExactlyInAnyOrder("longo.run.duration", "longo.model.duration",
                    "longo.tool.duration");
    }

    @Test
    void classifiesAnOpenModelAsUnknownWhenTheRunCannotProveOutcome() {
        RunId runId = RunId.of("run_unknown");
        TurnId turnId = TurnId.of("turn_unknown");
        List<AgentEvent> events = List.of(event(runId, 1, 0, AgentEventCodes.RUN_STARTED, null, null,
                        Map.of("agentId", "agent-a", "agentVersion", "v1", "modelId", "model-a")),
                event(runId, 2, 1, AgentEventCodes.MODEL_STARTED, turnId, null, Map.of("modelId", "model-a")),
                event(runId, 3, 2, AgentEventCodes.RUN_FAILED, null, null,
                        Map.of("termination", "MODEL_OUTCOME_UNKNOWN", "reasonCode", "untrusted-secret")));

        observer.observe(new FixedHandle(runId, events)).toCompletableFuture().join();

        List<SpanData> spans = spanExporter.getFinishedSpanItems();
        SpanData run = span(spans, "longo.run");
        SpanData model = span(spans, "longo.model");
        assertThat(run.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(model.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(model.getAttributes().get(OUTCOME)).isEqualTo("outcome_unknown");
        assertThat(exportedText(spans, metricReader.collectAllMetrics())).doesNotContain("untrusted-secret");
        assertMetricLabelsAreOnlyOutcomes(metricReader.collectAllMetrics());
    }

    @Test
    void malformedModelTerminalEvidenceClosesEveryOwnedSpanWithoutDurationMetrics() {
        RunId runId = RunId.of("run_invalid_usage");
        TurnId turnId = TurnId.of("turn_invalid_usage");
        for (Map<String, String> attributes :
                List.of(Map.of("inputTokens", "7", "outputTokens", "3"),
                        Map.of("inputTokens", "7", "outputTokens", "-1", "inputTokensReported", "true",
                                "outputTokensReported", "true", "costReported", "false", "usageComplete", "false"))) {
            List<AgentEvent> events = List.of(event(runId, 1, 0, AgentEventCodes.RUN_STARTED, null, null,
                            Map.of("agentId", "agent-a", "agentVersion", "v1", "modelId", "model-a")),
                    event(runId, 2, 1, AgentEventCodes.MODEL_STARTED, turnId, null, Map.of("modelId", "model-a")),
                    event(runId, 3, 2, AgentEventCodes.MODEL_RESPONSE_OBSERVED, turnId, null, attributes));

            assertThatThrownBy(() -> observer.observe(new FixedHandle(runId, events)).toCompletableFuture().join())
                .hasRootCauseInstanceOf(IllegalStateException.class);
            assertThat(spanExporter.getFinishedSpanItems())
                .extracting(SpanData::getName)
                .containsExactlyInAnyOrder("longo.run", "longo.model");
            assertThat(spanExporter.getFinishedSpanItems()).allSatisfy(span -> {
                assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
                assertThat(span.getAttributes().get(OUTCOME)).isEqualTo("invalid_event_stream");
            });
            assertThat(metricReader.collectAllMetrics()).isEmpty();
            spanExporter.reset();
        }
    }

    @Test
    void rejectsUnsupportedSchemasBeforeExportingTelemetry() {
        RunId runId = RunId.of("run_future");
        AgentEvent future = new AgentEvent(AgentEvent.CURRENT_SCHEMA_VERSION + 1, "event_future", runId, 1,
                Instant.parse("2026-08-02T00:00:00Z"), AgentEventCodes.RUN_STARTED, Optional.empty(), Optional.empty(),
                Map.of("agentId", "agent-a", "agentVersion", "v1", "modelId", "model-a"));

        CompletionStage<Void> observed = observer.observe(new FixedHandle(runId, List.of(future)));

        assertThatThrownBy(() -> observed.toCompletableFuture().join())
            .hasRootCauseMessage("Invalid Agent event stream: unsupported Agent event schema");
        assertThat(spanExporter.getFinishedSpanItems()).isEmpty();
        assertThat(metricReader.collectAllMetrics()).isEmpty();
    }

    @Test
    void rejectsSequenceGapsWithoutRecordingACompletedRunMetric() {
        RunId runId = RunId.of("run_gap");
        List<AgentEvent> events = List.of(event(runId, 1, 0, AgentEventCodes.RUN_STARTED, null, null,
                        Map.of("agentId", "agent-a", "agentVersion", "v1", "modelId", "model-a")),
                event(runId, 3, 1, AgentEventCodes.RUN_COMPLETED, null, null, completedAttributes("not-exported")));

        CompletionStage<Void> observed = observer.observe(new FixedHandle(runId, events));

        assertThatThrownBy(() -> observed.toCompletableFuture().join())
            .hasRootCauseMessage("Invalid Agent event stream: Agent event sequence is not contiguous");
        SpanData run = span(spanExporter.getFinishedSpanItems(), "longo.run");
        assertThat(run.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
        assertThat(run.getAttributes().get(OUTCOME)).isEqualTo("invalid_event_stream");
        assertThat(metricReader.collectAllMetrics()).isEmpty();
    }

    @Test
    void rejectsPublisherCompletionWithoutATerminalRunFact() {
        RunId runId = RunId.of("run_incomplete");
        List<AgentEvent> events = List.of(
                event(runId, 1, 0, AgentEventCodes.RUN_STARTED, null, null,
                        Map.of("agentId", "agent-a", "agentVersion", "v1", "modelId", "model-a")));

        CompletionStage<Void> observed = observer.observe(new FixedHandle(runId, events));

        assertThatThrownBy(() -> observed.toCompletableFuture().join())
            .hasRootCauseMessage("Agent event publisher completed without a terminal run event");
        assertThat(spanExporter.getFinishedSpanItems())
            .singleElement()
            .satisfies(run -> {
                assertThat(run.getName()).isEqualTo("longo.run");
                assertThat(run.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
            });
        assertThat(metricReader.collectAllMetrics()).isEmpty();
    }

    @Test
    void rejectsDuplicateRunStartWithoutPublishingSuccess() {
        RunId runId = RunId.of("run_duplicate_start");
        Map<String, String> start = Map.of("agentId", "agent-a", "agentVersion", "v1", "modelId", "model-a");
        List<AgentEvent> events = List.of(
                event(runId, 1, 0, AgentEventCodes.RUN_STARTED, null, null, start),
                event(runId, 2, 1, AgentEventCodes.RUN_STARTED, null, null, start),
                event(runId, 3, 2, AgentEventCodes.RUN_COMPLETED, null, null, completedAttributes("not-exported")));

        assertThatThrownBy(() -> observer.observe(new FixedHandle(runId, events)).toCompletableFuture().join())
            .hasRootCauseMessage("Invalid Agent event stream: duplicate run.started");
        assertThat(spanExporter.getFinishedSpanItems()).singleElement()
            .satisfies(run -> assertThat(run.getAttributes().get(OUTCOME)).isEqualTo("invalid_event_stream"));
        assertThat(metricReader.collectAllMetrics()).isEmpty();
    }

    @Test
    void rejectsInvalidToolClassificationAndIdentityWithoutExportingUntrustedValues() {
        RunId runId = RunId.of("run_tool_contract");
        TurnId turn = TurnId.of("turn_original");
        ToolCallId call = ToolCallId.of("call_original");
        String sensitive = "untrusted-classification-secret";
        List<AgentEvent> prefix = List.of(
                event(runId, 1, 0, AgentEventCodes.RUN_STARTED, null, null,
                        Map.of("agentId", "agent-a", "agentVersion", "v1", "modelId", "model-a")),
                event(runId, 2, 1, AgentEventCodes.TOOL_STARTED, turn, call, Map.of("toolName", "lookup")));
        List<AgentEvent> invalidTerminals = List.of(
                event(runId, 3, 2, AgentEventCodes.TOOL_SUCCEEDED, turn, call,
                        Map.of("toolName", "lookup", "outcome", sensitive, "disposition", "CONTINUE")),
                event(runId, 3, 2, AgentEventCodes.TOOL_SUCCEEDED, turn, call,
                        Map.of("toolName", "lookup", "outcome", "SUCCEEDED", "disposition", sensitive)),
                event(runId, 3, 2, AgentEventCodes.TOOL_SUCCEEDED, turn, call,
                        Map.of("toolName", sensitive, "outcome", "SUCCEEDED", "disposition", "CONTINUE")),
                event(runId, 3, 2, AgentEventCodes.TOOL_SUCCEEDED, TurnId.of("different_turn"), call,
                        Map.of("toolName", "lookup", "outcome", "SUCCEEDED", "disposition", "CONTINUE")),
                event(runId, 3, 2, AgentEventCodes.TOOL_FAILED, turn, call,
                        Map.of("toolName", "lookup", "outcome", "SUCCEEDED", "disposition", "CONTINUE")),
                event(runId, 3, 2, AgentEventCodes.TOOL_OUTCOME_UNKNOWN, turn, call,
                        Map.of("toolName", "lookup", "outcome", "UNKNOWN", "disposition", "CONTINUE")),
                event(runId, 3, 2, AgentEventCodes.TOOL_RESULT_REJECTED, turn, call,
                        Map.of("toolName", "lookup", "outcome", "SUCCEEDED", "disposition", "CONTINUE")));
        for (AgentEvent terminal : invalidTerminals) {
            List<AgentEvent> events = new ArrayList<>(prefix);
            events.add(terminal);
            assertThatThrownBy(() -> observer.observe(new FixedHandle(runId, events)).toCompletableFuture().join())
                .hasRootCauseInstanceOf(IllegalStateException.class)
                .hasStackTraceContaining("Invalid Agent event stream")
                .satisfies(failure -> assertThat(failure.getCause().getMessage()).doesNotContain(sensitive));
            List<SpanData> spans = spanExporter.getFinishedSpanItems();
            assertThat(spans).extracting(SpanData::getName).containsExactlyInAnyOrder("longo.run", "longo.tool");
            assertThat(spans).allSatisfy(span -> {
                assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
                assertThat(span.getAttributes().get(OUTCOME)).isEqualTo("invalid_event_stream");
            });
            assertThat(exportedText(spans, metricReader.collectAllMetrics())).doesNotContain(sensitive);
            assertThat(metricReader.collectAllMetrics()).isEmpty();
            spanExporter.reset();
        }
    }

    @Test
    void allowsUndispatchedKnownFailureButRejectsUndispatchedSuccess() {
        RunId runId = RunId.of("run_undispatched");
        TurnId turn = TurnId.of("turn_1");
        ToolCallId call = ToolCallId.of("call_1");
        AgentEvent started = event(runId, 1, 0, AgentEventCodes.RUN_STARTED, null, null,
                Map.of("agentId", "agent-a", "agentVersion", "v1", "modelId", "model-a"));
        AgentEvent failure = event(runId, 2, 1, AgentEventCodes.TOOL_FAILED, turn, call,
                Map.of("toolName", "lookup", "outcome", "KNOWN_FAILURE", "disposition", "CONTINUE"));

        observer.observe(new FixedHandle(runId, List.of(started, failure,
                event(runId, 3, 2, AgentEventCodes.RUN_COMPLETED, null, null, completedAttributes("not-exported")))))
            .toCompletableFuture().join();
        assertThat(spanExporter.getFinishedSpanItems()).extracting(SpanData::getName).containsExactly("longo.run");
        spanExporter.reset();

        AgentEvent success = event(runId, 2, 1, AgentEventCodes.TOOL_SUCCEEDED, turn, call,
                Map.of("toolName", "lookup", "outcome", "SUCCEEDED", "disposition", "CONTINUE"));
        assertThatThrownBy(() -> observer.observe(new FixedHandle(runId, List.of(started, success)))
                .toCompletableFuture().join())
            .hasRootCauseMessage("Invalid Agent event stream: tool terminal event has no tool.started");
        assertThat(spanExporter.getFinishedSpanItems()).singleElement()
            .satisfies(run -> assertThat(run.getAttributes().get(OUTCOME)).isEqualTo("invalid_event_stream"));
    }

    @Test
    void rejectsFailedRunWithCompletedOrCancelledTermination() {
        RunId runId = RunId.of("run_wrong_termination");
        AgentEvent started = event(runId, 1, 0, AgentEventCodes.RUN_STARTED, null, null,
                Map.of("agentId", "agent-a", "agentVersion", "v1", "modelId", "model-a"));
        for (String termination : List.of("COMPLETED", "CANCELLED")) {
            AgentEvent failed = event(runId, 2, 1, AgentEventCodes.RUN_FAILED, null, null,
                    Map.of("termination", termination));
            assertThatThrownBy(() -> observer.observe(new FixedHandle(runId, List.of(started, failed)))
                    .toCompletableFuture().join())
                .hasRootCauseMessage("Invalid Agent event stream: run.failed has a non-failure termination");
            assertThat(spanExporter.getFinishedSpanItems()).singleElement()
                .satisfies(run -> assertThat(run.getAttributes().get(OUTCOME)).isEqualTo("invalid_event_stream"));
            assertThat(metricReader.collectAllMetrics()).isEmpty();
            spanExporter.reset();
        }
    }

    private static AgentEvent event(RunId runId, long sequence, long seconds,
            EventCode code, TurnId turnId, ToolCallId toolCallId,
            Map<String, String> attributes) {
        return new AgentEvent("event_" + sequence, runId, sequence,
                Instant.parse("2026-08-02T00:00:00Z").plusSeconds(seconds), code, Optional.ofNullable(turnId),
                Optional.ofNullable(toolCallId), attributes);
    }

    private static Map<String, String> completedAttributes(String secret) {
        return Map.ofEntries(Map.entry("providerTurns", "1"), Map.entry("toolCalls", "1"), Map.entry("inputTokens", "7"),
                Map.entry("outputTokens", "3"), Map.entry("inputTokensReported", "true"),
                Map.entry("outputTokensReported", "true"), Map.entry("costReported", "false"),
                Map.entry("usageComplete", "false"), Map.entry("finalOutput", secret));
    }

    private static SpanData span(List<SpanData> spans, String name) {
        return spans
            .stream()
            .filter(value -> value.getName().equals(name))
            .findFirst()
            .orElseThrow();
    }

    private static String exportedText(List<SpanData> spans, Collection<MetricData> metrics) {
        StringBuilder text = new StringBuilder();
        for (SpanData span : spans) {
            text.append(span.getName()).append(span.getAttributes());
            span
                .getEvents()
                .forEach(event -> text.append(event.getName()).append(event.getAttributes()));
        }
        for (MetricData metric : metrics) {
            text.append(metric.getName());
            metric
                .getHistogramData()
                .getPoints()
                .forEach(point -> text.append(point.getAttributes()));
        }
        return text.toString();
    }

    private static void assertMetricLabelsAreOnlyOutcomes(Collection<MetricData> metrics) {
        metrics.forEach(metric -> metric
            .getHistogramData()
            .getPoints()
            .forEach(point -> {
                Attributes attributes = point.getAttributes();
                assertThat(attributes.asMap().keySet()).containsExactly(OUTCOME);
                assertThat(attributes.get(OUTCOME)).isNotBlank();
            }));
    }

    private static final class FixedHandle implements AgentRunHandle {
        private final RunId id;
        private final List<AgentEvent> events;

        private FixedHandle(RunId id, List<AgentEvent> events) {
            this.id = id;
            this.events = List.copyOf(events);
        }

        @Override
        public RunId id() {
            return id;
        }

        @Override
        public AgentRunState state() {
            return AgentRunState.COMPLETED;
        }

        @Override
        public Flow.Publisher<AgentEvent> events() {
            return subscriber -> subscriber.onSubscribe(new FixedSubscription(subscriber, events));
        }

        @Override
        public CompletionStage<ControlResult> steer(AgentMessage message) {
            return unsupported();
        }

        @Override
        public CompletionStage<ControlResult> followUp(AgentMessage message) {
            return unsupported();
        }

        @Override
        public CompletionStage<ControlResult> cancel(String reason) {
            return unsupported();
        }

        @Override
        public CompletionStage<AgentResult> result() {
            return CompletableFuture.failedFuture(new UnsupportedOperationException("fixed test handle"));
        }

        private static CompletionStage<ControlResult> unsupported() {
            return CompletableFuture.failedFuture(new UnsupportedOperationException("fixed test handle"));
        }
    }

    private static final class FixedSubscription implements Flow.Subscription {
        private final Flow.Subscriber<? super AgentEvent> subscriber;
        private final List<AgentEvent> events;
        private final AtomicBoolean started = new AtomicBoolean();
        private volatile boolean cancelled;

        private FixedSubscription(Flow.Subscriber<? super AgentEvent> subscriber, List<AgentEvent> events) {
            this.subscriber = subscriber;
            this.events = events;
        }

        @Override
        public void request(long count) {
            if (count <= 0 || !started.compareAndSet(false, true)) {
                return;
            }
            for (AgentEvent event : events) {
                if (cancelled) {
                    return;
                }
                subscriber.onNext(event);
            }
            if (!cancelled) {
                subscriber.onComplete();
            }
        }

        @Override
        public void cancel() {
            cancelled = true;
        }
    }
}
