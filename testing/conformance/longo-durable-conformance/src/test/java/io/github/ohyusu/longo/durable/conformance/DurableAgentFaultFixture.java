package io.github.ohyusu.longo.durable.conformance;

import io.github.ohyusu.longo.durable.DurableAgentPublication;

import java.nio.file.StandardCopyOption;
import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.evidence.PostgresDurableEvidenceStore;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.durable.effect.DurableEffectContext;
import io.github.ohyusu.longo.durable.effect.DurableToolExecutor;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.postgres.PostgresDurableStore;
import com.alibaba.compileflow.durable.runtime.DurableProcessEngineConfig;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import com.alibaba.compileflow.engine.config.ProcessRuntimeMode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import javax.sql.DataSource;

/**
 * Test-only independent HTTP business ledger and fresh Host assembly. No production hooks.
 */
final class DurableAgentFaultFixture implements AutoCloseable {
    static final String TOOL_RESULT = "confirmed-write:" + "凭据".repeat(6000);
    static final EffectRecoveryPlan RECOVERY =
            EffectRecoveryPlan.reconcile(2, 4, Duration.ofMillis(100), Duration.ofSeconds(30));
    final DataSource database;
    final String tenant = UUID.randomUUID().toString();
    final AtomicInteger dispatches = new AtomicInteger();
    final AtomicInteger queries = new AtomicInteger();
    final AtomicInteger models = new AtomicInteger();
    final AtomicInteger transientMissing = new AtomicInteger();
    final AtomicBoolean rejectBeforeExecution = new AtomicBoolean();
    private final HttpServer server;
    private final List<DurableAgentHost> hosts = new ArrayList<>();

    DurableAgentFaultFixture(DataSource database) throws Exception {
        this.database = database;
        try (var connection = database.getConnection();
                var statement = connection.createStatement()) {
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS cfa_test_tool_receipt (
                      service_id varchar(36) NOT NULL, effect_id varchar(36) NOT NULL,
                      request_digest varchar(64) NOT NULL, result text NOT NULL,
                      PRIMARY KEY (service_id, effect_id))
                    """);
            statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS cfa_test_tool_non_execution (
                      service_id varchar(36) NOT NULL, effect_id varchar(36) NOT NULL,
                      request_digest varchar(64) NOT NULL, PRIMARY KEY (service_id, effect_id))
                    """);
        }
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/tool/", this::tool);
            server.createContext("/model", exchange -> {
                models.incrementAndGet();
                respond(exchange, 200, "observed");
            });
            server.start();
        } catch (RuntimeException | Error failure) {
            try {
                server.stop(0);
            } catch (RuntimeException | Error cleanup) {
                if (cleanup != failure) {
                    failure.addSuppressed(cleanup);
                }
            }
            throw failure;
        }
    }

    String endpoint() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    PostgresDurableEvidenceStore evidence() {
        return new PostgresDurableEvidenceStore(database, tenant, 5);
    }

    DurableAgentHost host(ProcessRuntimeMode mode) {
        return host(mode, evidence(), new PostgresDurableStore(database), null, false);
    }

    DurableAgentHost host(ProcessRuntimeMode mode, DurableEvidenceStore evidence, DurableStore store,
            InvocationGate gate, boolean loseResponse) {
        DurableAgentHost host = createHost(mode, evidence, store, deployment(endpoint(), gate, loseResponse), gate != null);
        hosts.add(host);
        return host;
    }

    static DurableAgentHost createHost(ProcessRuntimeMode mode, DurableEvidenceStore evidence, DurableStore store,
            DurableAgentDeployment deployment) {
        return createHost(mode, evidence, store, deployment, false);
    }

    private static DurableAgentHost createHost(ProcessRuntimeMode mode, DurableEvidenceStore evidence, DurableStore store,
            DurableAgentDeployment deployment, boolean shortShutdownBudget) {
        return new DurableAgentHost(store, evidence, digest -> Optional.of(deployment), event -> {}, Clock.systemUTC(),
                config -> {
                    // Only the intentional blocked-invocation scenario owns the 150 ms deadline.
                    // Ordinary recovery tests exercise the runtime's normal shutdown contract.
                    if (shortShutdownBudget) config.shutdownTimeout(Duration.ofMillis(150));
                    config.runtimeMode(mode).worker(
                            new DurableProcessEngineConfig.Worker(true, null, Duration.ofSeconds(3),
                                    Duration.ofMillis(20), Duration.ofMillis(100), 10000, 32, 1, 1, 1))
                    .maintenance(new DurableProcessEngineConfig.Maintenance(Duration.ofMillis(100), 100));
                }, DurableAgentPublication.NONE);
    }

    static DurableAgentDeployment deployment(String endpoint, InvocationGate gate, boolean loseResponse) {
        Tool tool = Tool
            .builder("charge")
            .description("One queryable idempotent business write")
            .inputSchema("{\"type\":\"object\"}")
            .effect(EffectKind.WRITE)
            .synchronous((invocation, context) -> {
                throw new AssertionError("Use the pinned Durable adapter");
            })
            .build();
        Agent agent = Agent
            .builder()
            .id("durable-recovery-proof")
            .version("1")
            .instructions("Write once then finish")
            .model(new LedgerModel(endpoint))
            .tool(tool)
            .build();
        AtomicBoolean dropped = new AtomicBoolean();
        DurableToolExecutor executor =
                (invocation, attempt) -> {
            HttpResponse<String> response = request(endpoint, invocation, attempt, true);
            if (response.statusCode() != 200) {
                throw new IllegalStateException("External dispatch outcome is unknown: " + response.statusCode());
            }
            if (gate != null) {
                gate.block();
            }
            if (loseResponse && dropped.compareAndSet(false, true)) {
                throw new IllegalStateException("Remote committed; local response was lost");
            }
            return ToolResult.success(response.body());
        };
        var binding = DurableToolBinding.reconcile(new ResolvedTool(ContributionIdentity.of("harness.agent:"
                        + agent.id().value(), agent.version()), tool), "b".repeat(64), RECOVERY, executor, (invocation,
                                                                                                                   attempt
                                                                                                           ) -> {
            HttpResponse<String> response = request(endpoint, invocation, attempt, false);
            if (response.statusCode() == 200) {
                return new EffectReconcileOutcome.ConfirmedResult<>(ToolResult.success(response.body()));
            }
            // Only the service's exact, durable rejected-before-execution record proves CNE.
            if (response.statusCode() == 410 && response.body().equals("REJECTED_BEFORE_EXECUTION")) {
                return new EffectReconcileOutcome.ConfirmedNotExecuted<>();
            }
            return new EffectReconcileOutcome.StillUnknown<>();
        });
        return new DurableAgentDeployment(agent, AgentHarness.builder().build(), "0".repeat(64),
                List.of(DurableModelBinding.agentDefault(agent, "a".repeat(64))), List.of(binding),
                new DurableAgentHostPolicy(Optional.empty(), Optional.empty(), "c".repeat(64)));
    }

    RunId start(DurableAgentHost host) {
        host.start();
        return host.agents().start(deployment(endpoint(), null, false), AgentRequest.text("charge once")).id();
    }

    static void completed(DurableAgentHost host, RunId id) throws Exception {
        await(() -> !(host.agents().result(id) instanceof DurableAgentResult.NotCompleted), "Run terminal result");
        assertThat(host.agents().result(id)).isInstanceOfSatisfying(DurableAgentResult.Completed.class, result -> {
            assertThat(result.result().termination()).isEqualTo(RunTermination.COMPLETED);
            assertThat(result.result().text()).isEqualTo("settled");
        });
    }

    long businessCount() {
        return number("SELECT count(*) FROM cfa_test_tool_receipt WHERE service_id = ?", tenant);
    }

    long number(String sql, Object... parameters) {
        Object value = scalar(sql, parameters);
        return value == null ? 0 : ((Number) value).longValue();
    }

    Object scalar(String sql, Object... parameters) {
        try (var connection = database.getConnection();
                var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            try (var rows = statement.executeQuery()) {
                return rows.next() ? rows.getObject(1) : null;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    UUID toolEffect(RunId run) {
        return (UUID) scalar("SELECT effect_id FROM cf_durable_effect WHERE run_id = ? AND element_id = 'tool'",
                UUID.fromString(run.value()));
    }

    void assertSingleWrite(RunId run) {
        assertThat(dispatches).hasValue(1);
        assertThat(businessCount()).isOne();
        assertThat(models).hasValue(2);
        assertThat(number("SELECT dispatch_attempts FROM cf_durable_effect WHERE effect_id = ?", toolEffect(run))).isOne();
    }

    private void tool(HttpExchange exchange) throws IOException {
        String effect = exchange.getRequestURI().getPath().substring("/tool/".length());
        String digest = exchange.getRequestHeaders().getFirst("X-Request-Digest");
        try {
            if (exchange.getRequestMethod().equals("POST")) {
                dispatches.incrementAndGet();
                byte[] body = exchange.getRequestBody().readAllBytes();
                if (!EvidenceDigests.sha256(body).equals(digest)) {
                    respond(exchange, 400, "digest mismatch");
                    return;
                }
                if (rejectBeforeExecution.compareAndSet(true, false)) {
                    update("INSERT INTO cfa_test_tool_non_execution VALUES (?, ?, ?) ON CONFLICT DO NOTHING", tenant,
                            effect, digest);
                    respond(exchange, 503, "response is ambiguous to the caller");
                    return;
                }
                update("INSERT INTO cfa_test_tool_receipt VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING", tenant, effect,
                        digest, TOOL_RESULT);
            } else {
                queries.incrementAndGet();
                if (transientMissing.getAndUpdate(count -> Math.max(0, count - 1)) > 0) {
                    respond(exchange, 404, "temporarily absent from query replica");
                    return;
                }
            }
            Object savedDigest = scalar("SELECT request_digest FROM cfa_test_tool_receipt WHERE service_id=? AND "
                    + "effect_id=?", tenant, effect);
            if (savedDigest != null) {
                respond(exchange, savedDigest.equals(digest) ? 200 : 409,
                        savedDigest.equals(digest) ? TOOL_RESULT : "key reused with another request");
                return;
            }
            Object notExecuted = scalar("SELECT request_digest FROM cfa_test_tool_non_execution WHERE service_id=? "
                    + "AND effect_id=?", tenant, effect);
            respond(exchange, digest.equals(notExecuted) ? 410 : 404,
                    digest.equals(notExecuted) ? "REJECTED_BEFORE_EXECUTION" : "unknown");
        } catch (RuntimeException failure) {
            respond(exchange, 500, failure.getClass().getSimpleName());
        }
    }

    void update(String sql, Object... parameters) {
        try (var connection = database.getConnection();
                var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            statement.executeUpdate();
        } catch (SQLException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private static void respond(HttpExchange exchange, int status, String text) throws IOException {
        try (exchange) {
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        }
    }

    static HttpResponse<String> request(String endpoint, ToolInvocation invocation, DurableEffectContext attempt,
            boolean write) {
        // Adapter v1: exact request digest, stable key, no hidden retries; retained for the whole test.
        String body = invocation.runId().value() + '\n' + invocation.toolName() + '\n' + invocation.input().raw();
        Duration remaining = Duration.between(Instant.now(), attempt.deadline());
        if (remaining.isNegative() || remaining.isZero()) {
            throw new IllegalStateException("Adapter deadline expired before HTTP dispatch");
        }
        HttpRequest.Builder request = HttpRequest
            .newBuilder(URI.create(endpoint + "/tool/" + attempt.idempotencyKey()))
            .header("X-Request-Digest", EvidenceDigests.sha256(body.getBytes(StandardCharsets.UTF_8)))
            .timeout(remaining.compareTo(Duration.ofSeconds(5)) < 0 ? remaining : Duration.ofSeconds(5));
        if (write) {
            request.POST(HttpRequest.BodyPublishers.ofString(body));
        }
        return send(request.build());
    }

    private static HttpResponse<String> send(HttpRequest request) {
        try {
            return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException failure) {
            throw new IllegalStateException("External outcome is unknown", failure);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("External outcome is unknown", failure);
        }
    }

    static void await(BooleanSupplier condition, String description) throws Exception {
        Instant until = Instant.now().plusSeconds(40);
        boolean observed = condition.getAsBoolean();
        while (!observed && Instant.now().isBefore(until)) {
            Thread.sleep(20);
            observed = condition.getAsBoolean();
        }
        assertThat(observed).as(description).isTrue();
    }

    @Override
    public void close() {
        Throwable failure = null;
        for (DurableAgentHost host : hosts) {
            try {
                host.close();
            } catch (RuntimeException | Error cleanup) {
                if (failure == null) {
                    failure = cleanup;
                } else if (failure != cleanup) {
                    failure.addSuppressed(cleanup);
                }
            }
        }
        try {
            server.stop(0);
        } catch (RuntimeException | Error cleanup) {
            if (failure == null) {
                failure = cleanup;
            } else if (failure != cleanup) {
                failure.addSuppressed(cleanup);
            }
        }
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (failure instanceof Error error) {
            throw error;
        }
    }

    static final class InvocationGate {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        void block() {
            entered.countDown();
            boolean interrupted = false;
            while (true) {
                try {
                    release.await();
                    break;
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private record LedgerModel(String endpoint) implements AgentModel {
        public String id() {
            return "ledger-model-v1";
        }

        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> events) {
            send(HttpRequest
                .newBuilder(URI.create(endpoint + "/model"))
                .timeout(Duration.ofSeconds(5))
                .GET()
                .build());
            boolean hasResult = request
                .messages()
                .stream()
                .anyMatch(message -> message.toolResult().isPresent());
            AgentMessage answer = hasResult
                    ? AgentMessage.assistant(MessageId.of("final"), "settled", List.of())
                    : AgentMessage.assistant(MessageId.of("call"), "",
                            List.of(new ToolCall(ToolCallId.of("charge-call"), "charge", "{}")));
            return CompletableFuture.completedFuture(ModelResponse.completed(answer));
        }
    }

    enum Cut {
        BEFORE_RAW,
        AFTER_RAW,
        AFTER_RESULT
    }

    static DurableEvidenceStore cutStore(DurableEvidenceStore actual, Cut cut, Path marker) {
        return new DurableEvidenceStore() {
            public void put(String digest, byte[] bytes) {
                actual.put(digest, bytes);
            }

            public byte[] get(String digest) {
                return actual.get(digest);
            }

            public Optional<String> receipt(String run, String effect, String operation, String request) {
                return actual.receipt(run, effect, operation, request);
            }

            public void confirm(String run, String effect, String operation, String request, String result) {
                if (cut == Cut.BEFORE_RAW && operation.equals("tool")) {
                    park(run, effect, request, result);
                }
                actual.confirm(run, effect, operation, request, result);
                if ((cut == Cut.AFTER_RAW && operation.equals("tool"))
                        || (cut == Cut.AFTER_RESULT && operation.equals("tool:result"))) {
                    park(run, effect, request, result);
                }
            }

            private void park(String run, String effect, String request, String result) {
                try {
                    Path written = marker.resolveSibling(marker.getFileName() + ".tmp");
                    Files.writeString(written, String.join("\n", run, effect, request, result));
                    Files.move(written, marker, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException failure) {
                    throw new IllegalStateException(failure);
                }
                new InvocationGate().block();
            }
        };
    }

    /**
     * Only the tool completion transaction loses its ACK; all unrelated transactions remain real.
     */
    static final class CompletionAck {
        final AtomicInteger injections = new AtomicInteger();
        final List<DurableStore.Envelope> envelopes = Collections.synchronizedList(new ArrayList<>());
        volatile DurableStore.EffectLease lease;
        volatile DurableStore.EffectClaim claim;
        private final ThreadLocal<Boolean> completingTool = new ThreadLocal<>();
        private final DataSource database;

        CompletionAck(DataSource database) {
            this.database = database;
        }

        DurableStore store() {
            DataSource fault = (DataSource) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {DataSource.class}, (
                                                                                                                                           proxy,
                                                                                                                                           method,
                                                                                                                                           args
                                                                                                                                   ) -> {
                Object value = DurableJdbcFaults.invoke(method, database, args);
                if (!(value instanceof Connection connection)) {
                    return value;
                }
                return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Connection.class}, (unused,
                                                                                                                      operation,
                                                                                                                      parameters
                                                                                                              ) -> {
                    Object answer = DurableJdbcFaults.invoke(operation, connection, parameters);
                    if (operation.getName().equals("commit") && Boolean.TRUE.equals(completingTool.get())
                            && injections.compareAndSet(0, 1)) {
                        connection.close();
                        throw new SQLException("Injected ACK loss after CF commit", "08006");
                    }
                    return answer;
                });
            });
            DurableStore actual = new PostgresDurableStore(fault);
            return (DurableStore) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {DurableStore.class}, (
                                                                                                                                   proxy,
                                                                                                                                   method,
                                                                                                                                   args
                                                                                                                           ) -> {
                if (method.getName().equals("recordEffectResult")
                        && isTool(((DurableStore.EffectClaim) args[0]).lease())) {
                    claim = (DurableStore.EffectClaim) args[0];
                    lease = claim.lease();
                    envelopes.add((DurableStore.Envelope) args[1]);
                    completingTool.set(true);
                    try {
                        return DurableJdbcFaults.invoke(method, actual, args);
                    } finally {
                        completingTool.remove();
                    }
                }
                return DurableJdbcFaults.invoke(method, actual, args);
            });
        }

        private boolean isTool(DurableStore.EffectLease claimed) throws SQLException {
            try (var connection = database.getConnection();
                    var statement =
                    connection.prepareStatement("SELECT element_id FROM cf_durable_effect WHERE effect_id=?")) {
                statement.setObject(1, claimed.effectId());
                try (var rows = statement.executeQuery()) {
                    return rows.next() && rows.getString(1).equals("tool");
                }
            }
        }
    }
}
