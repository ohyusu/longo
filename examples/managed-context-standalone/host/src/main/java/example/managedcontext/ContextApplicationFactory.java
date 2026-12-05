package example.managedcontext;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.service.application.ManagedApplicationFactory;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Explicit source-only application using a controlled HTTP model peer. No product test classes. */
public final class ContextApplicationFactory implements ManagedApplicationFactory {
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final Credential CREDENTIAL = new Credential("context-peer", "model");
    static final String INSTRUCTIONS = "Preserve the complete conversation. Use only currently supplied evidence.";
    static final String DOCUMENT = "RETRIEVED_FACT: retention=30 days";
    private final Probe probe;
    public ContextApplicationFactory(Probe probe) { this.probe = Objects.requireNonNull(probe); }
    @Override public String definitionSchema() { return "example.managed-context-definition/1"; }
    @Override public Description describe(byte[] bytes) {
        URI endpoint = endpoint(bytes);
        return new Description("managed-context-example", "1", INSTRUCTIONS,
                new Model("controlled-context-http", "controlled-context-http:1", "controlled-context-model",
                        ControlledHttpModel.class, endpoint, "owned-loopback-peer", "integration-fixture", CREDENTIAL,
                        Duration.ofSeconds(45), ModelCapabilities.toolCallingModel()),
                List.of(new ReadTool(toolSpec(), Duration.ofSeconds(5), "published-retention")),
                List.of(new Resource("published-retention", "Immutable retention text retained in this definition")),
                Map.of(), Map.of(), Optional.empty());
    }
    @Override public Instance open(byte[] bytes, Credentials credentials) {
        var model = new ControlledHttpModel(endpoint(bytes), credentials.resolve(CREDENTIAL), probe);
        var tool = new Tool(toolSpec(), EffectKind.READ_ONLY, Duration.ofSeconds(5), (input, context) -> {
            probe.increment("toolEntries");
            return CompletableFuture.completedFuture(ToolResult.successStructured(DOCUMENT, "\"" + DOCUMENT + "\""));
        });
        return new Instance(Agent.builder().id("managed-context-example").version("1").instructions(INSTRUCTIONS)
                .model(model).tools(List.of(tool)).build(), model);
    }
    private static ToolSpec toolSpec() {
        return ToolSpec.builder("read_retention").description("Read the original published retention text")
                .inputSchema("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}")
                .outputSchema("{\"type\":\"string\"}").build();
    }
    private static URI endpoint(byte[] bytes) {
        JsonNode value = JSON.readTree(bytes);
        if (!value.propertyNames().equals(Set.of("schema", "endpoint", "document"))
                || !value.get("schema").stringValue().equals("example.managed-context-definition/1")
                || !value.get("document").stringValue().equals(DOCUMENT)) throw new IllegalArgumentException("Definition mismatch");
        URI endpoint = URI.create(value.get("endpoint").stringValue());
        if (!endpoint.getScheme().equals("http") || !Set.of("127.0.0.1", "localhost").contains(endpoint.getHost())
                || endpoint.getRawUserInfo() != null || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null)
            throw new IllegalArgumentException("Owned loopback peer required");
        return endpoint;
    }

    /** The fixture peer receives the actual model input over HTTP; no online model-quality claim. */
    public static final class ControlledHttpModel implements AgentModel, AutoCloseable {
        private final URI endpoint; private final String credential; private final Probe probe;
        private final ScheduledExecutorService executor = Executors.newScheduledThreadPool(2);
        private final Set<Call> activeCalls = ConcurrentHashMap.newKeySet();
        private boolean closed;
        private final HttpClient http = HttpClient.newBuilder().executor(executor).connectTimeout(Duration.ofSeconds(5)).build();
        ControlledHttpModel(URI endpoint, String credential, Probe probe) { this.endpoint=endpoint;this.credential=credential;this.probe=probe; }
        @Override public String id() { return "controlled-context-http:1"; }
        @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
        @Override public synchronized CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> sink) {
            if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Controlled provider is closed"));
            context.cancellationToken().throwIfCancellationRequested();
            var remaining = Duration.between(Instant.now(), context.deadline());
            if (remaining.isNegative() || remaining.isZero()) return CompletableFuture.failedFuture(new IllegalStateException("Original deadline elapsed"));
            var messages = request.messages().stream().map(m -> Map.of("id", m.id().value(), "role", m.role().name(), "text", m.requireTextOnly())).toList();
            byte[] bytes = JSON.writeValueAsBytes(Map.of("schema", "example.context-model-request/1", "runId", context.runId().value(),
                    "providerTurnId", context.turnId().value(), "messages", messages));
            probe.increment("providerEntries");
            HttpRequest wire = HttpRequest.newBuilder(endpoint).header("Authorization", "Bearer " + credential)
                    .header("Content-Type", "application/json").timeout(remaining)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
            return dispatch(wire, context, response -> {
                    byte[] data = response.body();
                    if (response.statusCode() != 200 || data.length > 65536) throw new IllegalStateException("Controlled peer response rejected");
                    JsonNode value = JSON.readTree(data);
                    if (!value.propertyNames().equals(Set.of("schema", "text")) || !value.get("schema").stringValue().equals("example.context-model-response/1"))
                        throw new IllegalStateException("Controlled peer response shape");
                    return ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer_" + context.turnId().value()),
                            value.get("text").stringValue(), List.of()));
            });
        }
        /** Keeps body completion, original deadline and the actual HTTP subscription under one owner. */
        private synchronized CompletionStage<ModelResponse> dispatch(HttpRequest wire, ModelCallContext context,
                Function<HttpResponse<byte[]>, ModelResponse> decode) {
            if (closed) return CompletableFuture.failedFuture(new IllegalStateException("Controlled provider is closed"));
            checkBoundary(context);
            var call = new Call();
            activeCalls.add(call);
            try {
                call.exchange = http.sendAsync(wire, ignored -> call.body);
                call.setMonitor(executor.scheduleAtFixedRate(() -> {
                    try { checkBoundary(context); }
                    catch (RuntimeException failure) { call.finish(null, failure); }
                }, 0, 10, TimeUnit.MILLISECONDS));
                call.exchange.whenComplete((response, failure) -> {
                    if (call.settled.get()) return;
                    if (failure != null) { call.finish(null, failure); return; }
                    try {
                        checkBoundary(context);
                        ModelResponse decoded = decode.apply(response);
                        checkBoundary(context);
                        call.finish(decoded, null);
                    } catch (RuntimeException invalid) { call.finish(null, invalid); }
                });
            } catch (RuntimeException failure) { call.finish(null, failure); }
            return call.result;
        }

        /** Physical cancellation precedes public completion, including caller cancellation. */
        private final class Call {
            private final BoundedBody body = new BoundedBody();
            private final AtomicBoolean settled = new AtomicBoolean();
            private final CompletableFuture<ModelResponse> result = new CompletableFuture<>() {
                @Override public boolean cancel(boolean mayInterruptIfRunning) {
                    return finish(null, new CancellationException("Controlled model call was cancelled")) || isCancelled();
                }
            };
            private CompletableFuture<HttpResponse<byte[]>> exchange;
            private volatile ScheduledFuture<?> monitor;

            private void setMonitor(ScheduledFuture<?> value) {
                monitor = value;
                if (settled.get()) value.cancel(false);
            }

            private boolean finish(ModelResponse response, Throwable failure) {
                if (!settled.compareAndSet(false, true)) return false;
                var currentMonitor = monitor;
                if (currentMonitor != null) currentMonitor.cancel(false);
                body.cancel();
                if (exchange != null) exchange.cancel(true);
                activeCalls.remove(this);
                // Cancelling the exchange can invoke its callback inline; the first outcome already owns this call.
                if (failure == null) result.complete(response);
                else result.completeExceptionally(failure);
                return true;
            }
        }

        private static void checkBoundary(ModelCallContext context) {
            context.cancellationToken().throwIfCancellationRequested();
            if (!Instant.now().isBefore(context.deadline()))
                throw new CompletionException(new HttpTimeoutException("Original provider deadline elapsed"));
        }

        private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
            private final CompletableFuture<byte[]> result = new CompletableFuture<>();
            private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            private Flow.Subscription subscription;
            private boolean cancelled;
            @Override public CompletionStage<byte[]> getBody() { return result; }
            @Override public synchronized void onSubscribe(Flow.Subscription value) {
                if (cancelled || subscription != null) { value.cancel(); return; }
                subscription = value;
                value.request(1);
            }
            @Override public synchronized void onNext(List<ByteBuffer> buffers) {
                if (cancelled) return;
                for (ByteBuffer buffer : buffers) {
                    int count = Math.min(buffer.remaining(), 65537 - bytes.size());
                    byte[] chunk = new byte[count];
                    buffer.get(chunk);
                    bytes.writeBytes(chunk);
                    if (bytes.size() == 65537) {
                        result.complete(bytes.toByteArray());
                        cancel();
                        return;
                    }
                }
                subscription.request(1);
            }
            @Override public synchronized void onError(Throwable failure) { result.completeExceptionally(failure); }
            @Override public synchronized void onComplete() { result.complete(bytes.toByteArray()); }
            private synchronized void cancel() {
                cancelled = true;
                if (subscription != null) subscription.cancel();
                result.cancel(false);
            }
        }

        @Override public synchronized void close() throws Exception {
            closed = true;
            for (var call : List.copyOf(activeCalls))
                call.finish(null, new IllegalStateException("Controlled provider is closed"));
            executor.shutdown();
            try {
                if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                    executor.shutdownNow();
                    if (!executor.awaitTermination(10, TimeUnit.SECONDS))
                        throw new IllegalStateException("Provider executor did not exit");
                }
            } catch (InterruptedException interrupted) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
                throw interrupted;
            }
        }

    }

    /** Counts actual model/tool/source/ranker entries; observations never modify this file. */
    public static final class Probe {
        private final Path path;
        private final Map<String, Long> counters = new TreeMap<>();
        public Probe(Path controls) throws Exception {
            path = controls.resolve("probe.json");
            if (Files.exists(path)) {
                JsonNode saved = JSON.readTree(Files.readAllBytes(path));
                for (String key : List.of("providerEntries", "toolEntries", "sourceReads", "rankerEntries")) counters.put(key, saved.get(key).longValue());
            } else {
                for (String key : List.of("providerEntries", "toolEntries", "sourceReads", "rankerEntries")) counters.put(key, 0L);
                persist();
            }
        }
        public synchronized long increment(String key) { long count = counters.compute(key, (k, v) -> Math.addExact(Objects.requireNonNull(v), 1)); persist(); return count; }
        private void persist() {
            try {
                Path temporary = Files.createTempFile(path.getParent(), ".probe-", ".json");
                Files.write(temporary, JSON.writeValueAsBytes(counters));
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException failure) { throw new IllegalStateException("Probe persistence failed", failure); }
        }
    }
}
