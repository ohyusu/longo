package example.enterprise;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.service.application.ManagedApplicationFactory;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import tools.jackson.databind.json.JsonMapper;

/** Real bounded HTTP reader; the deterministic model is only a verification fixture. */
public final class EnterpriseReadFactory implements ManagedApplicationFactory {
    public static final String SCHEMA = "example.enterprise-report/v1";
    public static final Credential MODEL_CREDENTIAL = new Credential("fixture", "model");
    public static final Credential READ_CREDENTIAL = new Credential("enterprise-secrets", "reports-reader");
    private static final Duration WINDOW = Duration.ofSeconds(20);
    private static final String INSTRUCTIONS = "Read today's published daily-sales report. Never invent another resource or actor.";
    private static final String INPUT = "{\"type\":\"object\",\"properties\":{\"period\":{\"type\":\"string\",\"enum\":[\"today\"]}},\"required\":[\"period\"],\"additionalProperties\":false}";
    private static final String OUTPUT = "{\"type\":\"object\",\"properties\":{\"reportId\":{\"type\":\"string\"},\"value\":{\"type\":\"string\"}},\"required\":[\"reportId\",\"value\"],\"additionalProperties\":false}";
    public static final ToolSpec SPEC = ToolSpec.builder("read_daily_sales").description("Read today's exact daily-sales report")
            .inputSchema(INPUT).outputSchema(OUTPUT).build();
    public final ConcurrentMap<String, AtomicInteger> modelCalls = new ConcurrentHashMap<>();

    public String definitionSchema() { return SCHEMA; }

    public Description describe(byte[] original) {
        URI endpoint = endpoint(original);
        return new Description("enterprise-report", "v1", INSTRUCTIONS,
                new Model("controlled-fixture", "controlled-model", "fixture-model", ControlledModel.class,
                        endpoint, "fixture-model-endpoint", "fixture-account", MODEL_CREDENTIAL, WINDOW,
                        ModelCapabilities.toolCallingModel()),
                List.of(new ReadTool(SPEC, WINDOW, "daily-sales")),
                List.of(Resource.online("daily-sales", "One daily-sales report for the bound merchant account",
                        new OnlineResource("REPORT", "reports-api", "merchant-account", "analytics", "daily-sales", READ_CREDENTIAL))),
                Map.of(), Map.of(), Optional.empty());
    }

    public Instance open(byte[] original, Credentials credentials) {
        Description declaration = describe(original);
        URI endpoint = endpoint(original);
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        try {
            var model = new ControlledModel(modelCalls);
            var agent = Agent.builder().id(declaration.agentId()).version(declaration.version())
                    .instructions(declaration.instructions()).model(model)
                    .tools(List.of(ManagedApplicationFactory.onlineTool(declaration.tools().get(0)))).build();
            return new Instance(agent, client::close,
                    Map.of(SPEC.name(), (request, execution) -> read(client, endpoint, credentials, request, execution)));
        } catch (RuntimeException | Error failure) { client.close(); throw failure; }
    }

    private static ToolResult read(HttpClient client, URI endpoint, Credentials credentials,
            OnlineReadRequest request, ToolExecutionContext execution) {
        if (!EnterpriseReadAccess.REPORT.equals(request.resource())) throw new IllegalArgumentException("Unexpected bound resource");
        Instant started = Instant.now();
        Instant maximum = started.plus(WINDOW);
        Instant deadline = execution.deadline().isBefore(maximum) ? execution.deadline() : maximum;
        Duration remaining = Duration.between(started, deadline);
        if (remaining.isNegative() || remaining.isZero() || Thread.currentThread().isInterrupted()
                || execution.cancellationToken().isCancellationRequested())
            return ToolResult.terminalFailure("read.cancelled", "Read stopped before dispatch");
        // Resource and actor come exclusively from the original Managed source. Input carries only the period.
        HttpRequest http = HttpRequest.newBuilder(endpoint.resolve("/reports/daily-sales"))
                .timeout(remaining)
                .header("Authorization", "Bearer " + credentials.resolve(READ_CREDENTIAL))
                .header("X-Actor-Issuer", request.actor().issuerId()).header("X-Actor-Subject", request.actor().subjectId())
                .header("X-Actor-Kind", request.actor().kind().name())
                .header("X-Tenant", request.resource().tenantId()).header("X-Application", request.resource().applicationId())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(request.invocation().input().raw(), StandardCharsets.UTF_8)).build();
        // Credential resolution consumes the same original budget; an expired reader must not dispatch.
        if (!Instant.now().isBefore(deadline) || Thread.currentThread().isInterrupted()
                || execution.cancellationToken().isCancellationRequested())
            return ToolResult.terminalFailure("read.cancelled", "Read stopped before dispatch");
        CompletableFuture<HttpResponse<byte[]>> original = client.sendAsync(http, ignored -> new BoundedBody());
        try {
            // Request.timeout may stop at response headers. Bound completion of this same body future.
            HttpResponse<byte[]> response;
            if (original.isDone()) response = original.get();
            else {
                long nanos = Duration.between(Instant.now(), deadline).toNanos();
                if (nanos <= 0) throw new TimeoutException();
                response = original.get(nanos, TimeUnit.NANOSECONDS);
            }
            if (response.statusCode() != 200) return ToolResult.terminalFailure("read.business-denied", "Business API rejected the read");
            // Preserve the observation. A later current-authority check decides whether Longo may adopt it.
            return ToolResult.successJson(new String(response.body(), StandardCharsets.UTF_8));
        } catch (InterruptedException interrupted) {
            original.cancel(true); Thread.currentThread().interrupt();
            return ToolResult.unknown("read.interrupted", "Dispatched business read outcome is unknown");
        } catch (TimeoutException timeout) {
            original.cancel(true);
            return ToolResult.unknown("read.timeout", "Dispatched business read outcome is unknown");
        } catch (CancellationException cancelled) {
            return ToolResult.unknown("read.cancelled", "Dispatched business read outcome is unknown");
        } catch (ExecutionException unavailable) {
            if (unavailable.getCause() instanceof HttpTimeoutException)
                return ToolResult.unknown("read.timeout", "Dispatched business read outcome is unknown");
            return ToolResult.terminalFailure("read.unavailable", "Business read unavailable");
        }
    }

    /** Enforces the receive-byte bound; the original exchange future also has a completion deadline. */
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private Flow.Subscription subscription;
        public CompletionStage<byte[]> getBody() { return result; }
        public void onSubscribe(Flow.Subscription value) { subscription = value; value.request(1); }
        public void onNext(List<ByteBuffer> values) {
            if (result.isDone()) return;
            for (ByteBuffer value : values) {
                if (value.remaining() > 65_536 - body.size()) {
                    subscription.cancel(); result.completeExceptionally(new java.io.IOException("Response bound exceeded")); return;
                }
                byte[] bytes = new byte[value.remaining()]; value.get(bytes); body.writeBytes(bytes);
            }
            subscription.request(1);
        }
        public void onError(Throwable failure) { result.completeExceptionally(failure); }
        public void onComplete() { result.complete(body.toByteArray()); }
    }

    @SuppressWarnings("unchecked") private static URI endpoint(byte[] original) {
        Map<String, Object> definition = JsonMapper.builder().build().readValue(original, Map.class);
        if (!definition.keySet().equals(Set.of("schema", "endpoint")) || !SCHEMA.equals(definition.get("schema")))
            throw new IllegalArgumentException("Invalid report definition");
        URI endpoint = URI.create((String) definition.get("endpoint"));
        if (!"http".equals(endpoint.getScheme()) || !"127.0.0.1".equals(endpoint.getHost()) || endpoint.getPort() < 1
                || endpoint.getUserInfo() != null || endpoint.getQuery() != null || endpoint.getFragment() != null)
            throw new IllegalArgumentException("Fixture requires its owned loopback API");
        return endpoint;
    }

    public static byte[] definition(URI endpoint) {
        return InternalMaterialCodec.encode(Map.of("schema", SCHEMA, "endpoint", endpoint.toString()), 4096).bytes();
    }

    /** Its counters verify dispatch, never authorize work or replace a persisted result. */
    public static final class ControlledModel implements AgentModel {
        private final ConcurrentMap<String, AtomicInteger> calls;
        ControlledModel(ConcurrentMap<String, AtomicInteger> calls) { this.calls = calls; }
        public String id() { return "controlled-model"; }
        public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> sink) {
            String run = context.runId().value();
            int number = calls.computeIfAbsent(run, key -> new AtomicInteger()).incrementAndGet();
            int user = -1;
            for (int i = 0; i < request.messages().size(); i++) if (request.messages().get(i).role() == MessageRole.USER) user = i;
            boolean observed = request.messages().subList(user + 1, request.messages().size()).stream()
                    .anyMatch(message -> message.role() == MessageRole.TOOL);
            String prompt = user < 0 ? "" : request.messages().get(user).requireTextOnly();
            String input = prompt.contains("forge-resource")
                    ? "{\"period\":\"today\",\"resourceId\":\"private-sales\",\"actor\":\"admin\"}"
                    : "{\"period\":\"today\"}";
            AgentMessage output = observed
                    ? AgentMessage.assistant(MessageId.of("answer-" + run + "-" + number), "The bound report was read.", List.of())
                    : AgentMessage.assistant(MessageId.of("proposal-" + run + "-" + number), "",
                            List.of(new ToolCall(ToolCallId.of("read-" + run + "-" + number), SPEC.name(), input)));
            return CompletableFuture.completedFuture(ModelResponse.completed(output));
        }
    }
}
