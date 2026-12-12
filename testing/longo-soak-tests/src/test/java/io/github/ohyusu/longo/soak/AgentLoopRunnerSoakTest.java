package io.github.ohyusu.longo.soak;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.testkit.EventProbe;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reproducible correctness-first load evidence for the Agent loop runner.
 */
class AgentLoopRunnerSoakTest {
    private static final AgentRequest REQUEST = AgentRequest.text("ping");
    private static final Duration EVENT_TIMEOUT = Duration.ofSeconds(5);

    @Test
    void sustainsConcurrentTextAndToolRunsWithoutRetainingWorkers() throws Exception {
        Path report = Path.of("target", "longo-soak-report.json");
        Files.createDirectories(report.getParent());
        // A failed or interrupted invocation must not leave a previous success for CI to collect.
        Files.writeString(report, "{\"schemaVersion\":1,\"status\":\"INCOMPLETE\"}\n", StandardCharsets.UTF_8);
        int textRuns = boundedInt("longo.soak.textRuns", 5_000, 1, 10_000_000);
        int toolRuns = boundedInt("longo.soak.toolRuns", 1_000, 1, 10_000_000);
        int concurrency = boundedInt("longo.soak.concurrency", 32, 1, 1_024);
        int sampleEvery = positiveInt("longo.soak.eventSampleEvery", 1_000);
        long maxSeconds = positiveLong("longo.soak.maxSeconds", 120L);
        long maxRetainedBytes = positiveLong("longo.soak.maxRetainedBytes", 268_435_456L);
        double minTextThroughput = positiveDouble("longo.soak.minTextThroughput", 1_000.0d);
        double minToolThroughput = positiveDouble("longo.soak.minToolThroughput", 500.0d);
        long maxTextP99Nanos =
                TimeUnit.MILLISECONDS.toNanos(positiveLong("longo.soak.maxTextP99Millis", 100L));
        long maxToolP99Nanos =
                TimeUnit.MILLISECONDS.toNanos(positiveLong("longo.soak.maxToolP99Millis", 250L));

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(maxSeconds);
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        int threadCountBefore = threads.getThreadCount();
        int peakThreadCountBefore = threads.getPeakThreadCount();

        AgentRunnerOptions options =
                AgentRunnerOptions
            .builder()
            // racing the worker's immediately following permit release.
            .maxConcurrentRuns(Math.min(4_096, concurrency + 1))
            .build();
        Scenario text;
        Scenario tool;
        long heapBefore;
        try (AgentRunner runner = AgentRunners.create(options)) {
            Agent textAgent = textAgent();
            Agent toolAgent = toolAgent();

            runScenario(runner, textAgent, Math.min(256, textRuns), concurrency, Integer.MAX_VALUE, "ok", deadline);
            runScenario(runner, toolAgent, Math.min(64, toolRuns), concurrency, Integer.MAX_VALUE, "tool-ok", deadline);
            heapBefore = usedHeapAfterGc();

            text = runScenario(runner, textAgent, textRuns, concurrency, sampleEvery, "ok", deadline);
            tool = runScenario(runner, toolAgent, toolRuns, concurrency, sampleEvery, "tool-ok", deadline);
        }

        awaitOwnedWorkerRelease(Duration.ofSeconds(5));
        long heapAfter = usedHeapAfterGc();
        long retainedBytes = Math.max(0L, heapAfter - heapBefore);
        int threadCountAfter = threads.getThreadCount();
        int peakThreadDelta = Math.max(0, threads.getPeakThreadCount() - peakThreadCountBefore);

        assertFalse(hasOwnedWorker(), "owned longo workers must stop after close");
        assertTrue(retainedBytes <= maxRetainedBytes, () -> "retained heap delta " + retainedBytes + " exceeded "
                + maxRetainedBytes);
        assertTrue(text.throughputPerSecond() >= minTextThroughput, () -> "text throughput "
                + text.throughputPerSecond() + " fell below " + minTextThroughput);
        assertTrue(tool.throughputPerSecond() >= minToolThroughput, () -> "tool throughput "
                + tool.throughputPerSecond() + " fell below " + minToolThroughput);
        assertTrue(text.p99Nanos() <= maxTextP99Nanos, () -> "text p99 " + text.p99Nanos() + " exceeded "
                + maxTextP99Nanos);
        assertTrue(tool.p99Nanos() <= maxToolP99Nanos, () -> "tool p99 " + tool.p99Nanos() + " exceeded "
                + maxToolP99Nanos);
        assertTrue(System.nanoTime() <= deadline, "soak scenarios exceeded the configured wall-clock ceiling");

        writeReport(text, tool, concurrency, sampleEvery, maxSeconds, maxRetainedBytes, minTextThroughput,
                minToolThroughput, maxTextP99Nanos, maxToolP99Nanos, heapBefore, heapAfter, retainedBytes,
                threadCountBefore, threadCountAfter, peakThreadDelta);
    }

    private static Scenario runScenario(AgentRunner runner, Agent agent, int runs, int concurrency, int sampleEvery,
            String expectedText, long deadline) throws Exception {
        long[] latencies = new long[runs];
        long scenarioStarted = System.nanoTime();
        int completed = 0;
        int eventSamples = 0;
        while (completed < runs) {
            int batchSize = Math.min(concurrency, runs - completed);
            List<CompletableFuture<AgentResult>> results = new ArrayList<>(batchSize);
            List<AgentRunHandle> sampled = new ArrayList<>();
            for (int index = 0; index < batchSize; index++) {
                int resultIndex = completed + index;
                long started = System.nanoTime();
                AgentRunHandle handle = runner.start(agent, REQUEST);
                CompletableFuture<AgentResult> result = handle
                    .result()
                    .toCompletableFuture()
                    .whenComplete((ignored, failure) -> latencies[resultIndex] = System.nanoTime() - started);
                results.add(result);
                if (resultIndex % sampleEvery == 0) {
                    sampled.add(handle);
                }
            }

            long remaining = deadline - System.nanoTime();
            assertTrue(remaining > 0L, "soak wall-clock ceiling reached");
            CompletableFuture.allOf(results.toArray(CompletableFuture[]::new)).get(remaining, TimeUnit.NANOSECONDS);
            for (CompletableFuture<AgentResult> future : results) {
                AgentResult result = future.join();
                assertEquals(RunTermination.COMPLETED, result.termination());
                assertEquals(expectedText, result.text());
            }
            for (AgentRunHandle handle : sampled) {
                assertCompleteEventStream(handle);
                eventSamples++;
            }
            completed += batchSize;
        }
        long elapsed = System.nanoTime() - scenarioStarted;
        return Scenario.from(runs, eventSamples, elapsed, latencies);
    }

    private static void assertCompleteEventStream(AgentRunHandle handle) {
        EventProbe probe = new EventProbe();
        handle.events().subscribe(probe);
        List<AgentEvent> events = probe.await(EVENT_TIMEOUT).events();
        assertFalse(events.isEmpty());
        assertEquals(AgentEventCodes.RUN_COMPLETED, events.get(events.size() - 1).code());
        for (int index = 0; index < events.size(); index++) {
            AgentEvent event = events.get(index);
            assertEquals(handle.id(), event.runId());
            assertEquals(AgentEvent.CURRENT_SCHEMA_VERSION, event.schemaVersion());
            assertEquals(index + 1L, event.sequence());
        }
    }

    private static Agent textAgent() {
        return Agent
            .builder()
            .id("soak-text")
            .instructions("Return a deterministic response.")
            .model(new ImmediateTextModel())
            .build();
    }

    private static Agent toolAgent() {
        var calls = java.util.concurrent.ConcurrentHashMap.<ToolCallId>newKeySet();
        Tool tool = Tool
            .builder("observe")
            .description("Return a deterministic observation")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> {
                if (!calls.add(invocation.callId())) return ToolResult.failure("soak.duplicate", "duplicate");
                return ToolResult.success("observed");
            })
            .build();
        return Agent
            .builder()
            .id("soak-tool")
            .instructions("Call the observation tool once.")
            .model(new ImmediateToolModel(calls))
            .tool(tool)
            .build();
    }

    private static long usedHeapAfterGc() throws InterruptedException {
        System.gc();
        Thread.sleep(100L);
        MemoryMXBean memory = ManagementFactory.getMemoryMXBean();
        return memory.getHeapMemoryUsage().getUsed();
    }

    private static void awaitOwnedWorkerRelease(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (hasOwnedWorker() && System.nanoTime() < deadline) {
            Thread.sleep(10L);
        }
    }

    private static boolean hasOwnedWorker() {
        return Thread
            .getAllStackTraces()
            .keySet()
            .stream()
            .filter(Thread::isAlive)
            .map(Thread::getName)
            .anyMatch(name -> name.startsWith("longo-"));
    }

    private static int positiveInt(String property, int defaultValue) {
        return boundedInt(property, defaultValue, 1, Integer.MAX_VALUE);
    }

    private static int boundedInt(String property, int defaultValue, int minimum, int maximum) {
        int value = Integer.parseInt(System.getProperty(property, Integer.toString(defaultValue)));
        if (value < minimum || value > maximum) {
            throw new IllegalArgumentException(property + " must be between " + minimum + " and " + maximum);
        }
        return value;
    }

    private static long positiveLong(String property, long defaultValue) {
        long value = Long.parseLong(System.getProperty(property, Long.toString(defaultValue)));
        if (value < 1L) {
            throw new IllegalArgumentException(property + " must be positive");
        }
        return value;
    }

    private static double positiveDouble(String property, double defaultValue) {
        double value = Double.parseDouble(System.getProperty(property, Double.toString(defaultValue)));
        if (!Double.isFinite(value) || value <= 0.0d) {
            throw new IllegalArgumentException(property + " must be finite and positive");
        }
        return value;
    }

    private static void writeReport(Scenario text, Scenario tool, int concurrency, int sampleEvery, long maxSeconds,
            long maxRetainedBytes, double minTextThroughput, double minToolThroughput, long maxTextP99Nanos,
            long maxToolP99Nanos, long heapBefore, long heapAfter, long retainedBytes, int threadCountBefore,
            int threadCountAfter, int peakThreadDelta) throws IOException {
        String json = String.format(Locale.ROOT,
                """
                {
                  "schemaVersion": 1,
                  "runtime": {
                    "javaVersion": "%s",
                    "vmName": "%s",
                    "osName": "%s",
                    "osArch": "%s",
                    "processors": %d
                  },
                  "configuration": {
                    "concurrency": %d,
                    "eventSampleEvery": %d,
                    "maxSeconds": %d,
                    "maxRetainedBytes": %d,
                    "minimumThroughputPerSecond": {
                      "text": %.3f,
                      "tool": %.3f
                    },
                    "maximumP99Nanos": {
                      "text": %d,
                      "tool": %d
                    }
                  },
                  "scenarios": [
                    %s,
                    %s
                  ],
                  "resources": {
                    "heapBeforeBytes": %d,
                    "heapAfterBytes": %d,
                    "retainedHeapDeltaBytes": %d,
                    "threadCountBefore": %d,
                    "threadCountAfter": %d,
                    "peakThreadDelta": %d,
                    "ownedWorkersAfterClose": 0
                  }
                }
                """,
                jsonString(System.getProperty("java.version")), jsonString(System.getProperty("java.vm.name")),
                jsonString(System.getProperty("os.name")), jsonString(System.getProperty("os.arch")),
                Runtime.getRuntime().availableProcessors(), concurrency, sampleEvery, maxSeconds, maxRetainedBytes,
                minTextThroughput, minToolThroughput, maxTextP99Nanos, maxToolP99Nanos, text.toJson("text"),
                tool.toJson("tool"), heapBefore, heapAfter, retainedBytes, threadCountBefore, threadCountAfter,
                peakThreadDelta);
        Path report = Path.of("target", "longo-soak-report.json");
        Files.createDirectories(report.getParent());
        Files.writeString(report, json, StandardCharsets.UTF_8);
    }

    private static String jsonString(String value) {
        if (value == null) {
            return "";
        }
        return value
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t");
    }

    private record Scenario(int runs, int eventSamples, long elapsedNanos, double throughputPerSecond, long p50Nanos,
            long p95Nanos, long p99Nanos, long maxNanos) {
        private static Scenario from(int runs, int eventSamples, long elapsedNanos, long[] latencies) {
            long[] sorted = Arrays.copyOf(latencies, latencies.length);
            Arrays.sort(sorted);
            return new Scenario(runs, eventSamples, elapsedNanos, runs * 1_000_000_000.0d / elapsedNanos,
                    percentile(sorted, 50), percentile(sorted, 95), percentile(sorted, 99), sorted[sorted.length - 1]);
        }

        private static long percentile(long[] sorted, int percentile) {
            int rank = (int) Math.ceil(percentile / 100.0d * sorted.length);
            return sorted[Math.max(0, rank - 1)];
        }

        private String toJson(String name) {
            return String.format(Locale.ROOT,
                    """
                    {
                      "name": "%s",
                      "runs": %d,
                      "eventSamples": %d,
                      "elapsedNanos": %d,
                      "throughputPerSecond": %.3f,
                      "latencyNanos": {
                        "p50": %d,
                        "p95": %d,
                        "p99": %d,
                        "max": %d
                      },
                      "failures": 0
                    }""",
                    name, runs, eventSamples, elapsedNanos, throughputPerSecond, p50Nanos, p95Nanos, p99Nanos, maxNanos);
        }
    }

    private static final class ImmediateTextModel implements AgentModel {
        @Override
        public String id() {
            return "soak-immediate-text";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.minimal();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            AgentMessage message =
                    AgentMessage.assistant(MessageId.of("msg_" + context.runId().value()), "ok", List.of());
            return CompletableFuture.completedFuture(ModelResponse.completed(message));
        }
    }

    @Test
    void recoverableToolFailureIsNotAnObservation() {
        var call = ToolCallId.of("failed-call");
        AgentMessage failed = AgentMessage.tool(MessageId.of("failed-message"), call, "observed",
                new io.github.ohyusu.longo.api.tool.ToolResultFact("observe", ToolResult.Outcome.KNOWN_FAILURE,
                        ToolResult.Disposition.CONTINUE, "soak.failed"), java.util.Map.of());
        assertFalse(observed(List.of(failed), call));
    }

    private static boolean observed(List<AgentMessage> results, ToolCallId expected) {
        if (results.size() != 1) return false;
        var result = results.get(0);
        return result.inResponseTo().filter(expected::equals).isPresent()
                && result.toolResult().filter(fact -> fact.toolName().equals("observe")
                        && fact.outcome() == ToolResult.Outcome.SUCCEEDED).isPresent()
                && result.toolResultPayload().orElseThrow().requireTextOnly().equals("observed");
    }

    private record ImmediateToolModel(java.util.Set<ToolCallId> calls) implements AgentModel {
        @Override
        public String id() {
            return "soak-immediate-tool";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            var results = request.messages().stream().filter(message -> message.role() == MessageRole.TOOL).toList();
            AgentMessage message;
            if (!results.isEmpty()) {
                ToolCallId expected = ToolCallId.of("call_" + context.runId().value());
                if (!observed(results, expected) || !calls.remove(expected)) {
                    throw new IllegalStateException("Missing or failed observation in the tool scenario");
                }
                message = AgentMessage.assistant(MessageId.of("msg_final_" + context.runId().value()), "tool-ok",
                        List.of());
            } else {
                ToolCall call = new ToolCall(ToolCallId.of("call_" + context.runId().value()), "observe", "{}");
                message = AgentMessage.assistant(MessageId.of("msg_call_" + context.runId().value()), "", List.of(call));
            }
            return CompletableFuture.completedFuture(ModelResponse.completed(message));
        }
    }
}
