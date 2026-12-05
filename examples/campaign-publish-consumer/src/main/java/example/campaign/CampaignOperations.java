package example.campaign;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentRecovery.ToolInspection;
import io.github.ohyusu.longo.durable.business.BusinessProof;
import io.github.ohyusu.longo.http.ManagementPrincipal;
import io.github.ohyusu.longo.http.ManagementPrincipal.Permission;
import io.github.ohyusu.longo.service.DomainKey;
import io.github.ohyusu.longo.service.operations.DurableAgentOperations;
import io.github.ohyusu.longo.service.operations.DurableOperationsHttpHandler;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.work.ActiveEffect;
import com.alibaba.compileflow.durable.api.work.ActiveWorkQuery;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import tools.jackson.databind.JsonNode;

/**
 * Real HTTP acceptance carrier over the application's original PostgreSQL Host and receipts.
 * Its loopback identity adapter and fault controls are owned test fixtures, not an SSO implementation.
 * Production mounts the same handler with the enterprise authenticator, ownership service and audit sink.
 */
final class CampaignOperations implements AutoCloseable {
    private final CampaignConsumer app;
    private final DurableAgentHost host;
    private final CampaignTarget target;
    private final ActiveEffect effect;
    private final DomainKey domain;
    private final RunId run;
    private final String binding;
    private final ManagementPrincipal original;
    private final AtomicReference<ManagementPrincipal> current;
    private final AtomicReference<String> credential = new AtomicReference<>(UUID.randomUUID().toString());
    private final AtomicReference<String> proofMode = new AtomicReference<>("ORIGINAL");
    private final AtomicBoolean dropAcknowledgement = new AtomicBoolean();
    private final AtomicInteger proofQueries = new AtomicInteger();
    private final List<String> audits = new CopyOnWriteArrayList<>();
    private final ThreadPoolExecutor executor;
    private final HttpServer server;
    private final URI origin;
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    private final String route;

    CampaignOperations(CampaignConsumer app, DurableAgentHost host, CampaignTarget target, ActiveEffect effect)
            throws IOException {
        this.app = app; this.host = host; this.target = target; this.effect = effect;
        run = app.run(); domain = DomainKey.of(app.scope, "campaigns");
        binding = CampaignConsumer.text(app.state, "deploymentBindingSha256");
        original = new ManagementPrincipal(domain.tenant(), domain.application(),
                new IntentActor("campaign-enterprise", CampaignConsumer.ACTOR, ActorKind.HUMAN),
                Set.of(Permission.READ_OPERATIONS, Permission.INSPECT_RECOVERY_PAYLOAD,
                        Permission.RECONCILE_TOOL_RESULT));
        current = new AtomicReference<>(original);
        DurableAgentOperations.AccessPolicy access = new DurableAgentOperations.AccessPolicy() {
            @Override public boolean mayAccessRun(ManagementPrincipal principal, DomainKey requested,
                    RunId requestedRun, Permission permission) {
                // The application retained this binding at original admission, independently of URL knowledge.
                return domain.equals(requested) && run.equals(requestedRun)
                        && principal.actor().equals(original.actor());
            }
            @Override public boolean mayAccessTool(ManagementPrincipal principal, DomainKey requested,
                    ToolInspection inspection, Permission permission) {
                return mayAccessRun(principal, requested, inspection.invocation().runId(), permission)
                        && binding.equals(inspection.bindingDigest())
                        && target.input(inspection.invocation()).campaignId().equals(target.campaignId);
            }
        };
        DurableAgentOperations operations = new DurableAgentOperations(domain, host, access, (requested, inspection) -> {
            // Original JAR and trusted configuration hashes are fenced by CampaignConsumer before Host creation.
            if (!domain.equals(requested) || !binding.equals(inspection.bindingDigest())
                    || proofMode.get().equals("MISSING_BINDING")) return null;
            var operation = target.identity(inspection.invocation());
            return new DurableAgentOperations.BoundProofQuery(binding, operation, () -> {
                proofQueries.incrementAndGet();
                if (proofMode.get().equals("UNKNOWN")) return BusinessProof.unresolved(operation, BusinessProof.Kind.UNKNOWN);
                if (proofMode.get().equals("CONFLICT")) return BusinessProof.unresolved(operation, BusinessProof.Kind.OPERATION_CONFLICT);
                BusinessProof proof = target.receipts().query(operation);
                if (proofMode.get().equals("REVOKE")) current.set(readOnly());
                return proof;
            });
        }, event -> audits.add(event.stage().name()));
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 16);
        executor = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(16),
                runnable -> new Thread(runnable, "campaign-operations-http"), new ThreadPoolExecutor.AbortPolicy());
        server.setExecutor(executor);
        origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        DurableOperationsHttpHandler handler = new DurableOperationsHttpHandler(operations,
                supplied -> credential.get().equals(supplied) ? Optional.ofNullable(current.get()) : Optional.empty(),
                "/agent-operations", origin);
        server.createContext("/agent-operations", exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/reconcile") && dropAcknowledgement.get()) {
                handler.handle(new DropResponse(exchange, dropAcknowledgement));
            } else handler.handle(exchange);
        });
        server.start();
        String effectRef = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(effect.effectId().getBytes(StandardCharsets.UTF_8));
        route = "/agent-operations/v1/runs/" + run.value() + "/tools/" + effectRef;
    }

    ProcessRun reconcile() throws Exception {
        String runRoute = "/agent-operations/v1/runs/" + run.value();
        String command = CampaignConsumer.JSON.writeValueAsString(Map.of(
                "expectedReviewRevision", Long.toString(effect.reviewRevision()),
                "reason", "Verify the original campaign publication receipt", "auditContextId", "campaign-original-recovery"));
        require(send("GET", runRoute, null, null, null).statusCode() == 401, "Unauthenticated operation denied");
        require(send("GET", "/agent-operations/", null, credential.get(), null).statusCode() == 200,
                "Formal same-origin operations page is packaged and authenticated");
        require(send("GET", "/agent-operations/operations.js", null, credential.get(), null).body().contains("retainedCommand"),
                "Operational UI retains the original retry command");
        require(send("GET", "/agent-operations/v1/runs/" + UUID.randomUUID(), null, credential.get(), null).statusCode() == 403,
                "Run UUID knowledge grants no cross-resource read");
        require(send("POST", route + "/reconcile", command, credential.get(), "https://foreign.invalid").statusCode() == 403,
                "Cross-origin reconciliation denied");
        current.set(readOnly());
        require(send("GET", runRoute, null, credential.get(), null).statusCode() == 200, "Payload-blind operator read allowed");
        require(send("GET", route + "/inspection", null, credential.get(), null).statusCode() == 403,
                "Payload permission independent of status read");
        require(send("POST", route + "/reconcile", command, credential.get(), null).statusCode() == 403,
                "Read permission cannot settle a business result");
        current.set(original);
        int beforeQueries = proofQueries.get();
        String forged = command.substring(0, command.length() - 1) + ",\"actor\":\"administrator\",\"result\":\"success\"}";
        require(send("POST", route + "/reconcile", forged, credential.get(), null).statusCode() == 400,
                "Client cannot supply actor or business success");
        String duplicated = command.substring(0, command.length() - 1) + ",\"expectedReviewRevision\":\"1\"}";
        require(send("POST", route + "/reconcile", duplicated, credential.get(), null).statusCode() == 400,
                "Duplicate command fields rejected before proof lookup");
        require(proofQueries.get() == beforeQueries, "Malformed requests never query proof or mutate recovery");
        String old = credential.getAndSet(UUID.randomUUID().toString());
        require(send("GET", runRoute, null, old, null).statusCode() == 401, "Rotated credential is no longer accepted");
        require(send("GET", runRoute, null, credential.get(), null).statusCode() == 200,
                "Current credential resolves the same stable business identity");
        JsonNode inspection = json(send("GET", route + "/inspection", null, credential.get(), null), 200);
        require(inspection.path("bindingDigest").asText().equals(binding)
                        && inspection.path("callId").asText().equals(CampaignConsumer.text(app.state, "callId"))
                        && !inspection.has("context"), "Exact original inspection omits trusted execution context");
        for (String mode : List.of("UNKNOWN", "CONFLICT")) {
            proofMode.set(mode);
            JsonNode unresolved = json(send("POST", route + "/reconcile", command, credential.get(), null), 200);
            require(!unresolved.path("resultSubmitted").asBoolean(), "Insufficient proof does not settle original effect");
            assertOriginalUnsettled();
        }
        proofMode.set("MISSING_BINDING");
        require(send("POST", route + "/reconcile", command, credential.get(), null).statusCode() == 503,
                "Missing original proof adapter does not use latest deployment");
        assertOriginalUnsettled();
        proofMode.set("REVOKE");
        require(send("POST", route + "/reconcile", command, credential.get(), null).statusCode() == 403,
                "Permission revoked during real receipt I/O blocks result submission");
        current.set(original); proofMode.set("ORIGINAL"); assertOriginalUnsettled();
        app.facts.put("httpAuthenticationAndCurrentPermissionsVerified", true);
        app.facts.put("httpUntrustedResultAndActorRejected", true);
        app.facts.put("httpUnknownConflictAndMissingVersionRemainUnsettled", true);
        dropAcknowledgement.set(true);
        loseHttpAcknowledgement(command);
        require(!dropAcknowledgement.get(), "Lost HTTP acknowledgement occurred after response construction");
        require(host.operator().listActiveWork(ActiveWorkQuery.firstPage(new ProcessRunId(run.value()), 200)).items()
                .stream().noneMatch(item -> item instanceof ActiveEffect active && active.effectId().equals(effect.effectId())),
                "Original effect is already settled before retry and no longer listed as active work");
        JsonNode replay = json(send("POST", route + "/reconcile", command, credential.get(), origin.toString()), 200);
        require(replay.path("resultSubmitted").asBoolean() && replay.path("toolOutcome").asText().equals("SUCCEEDED"),
                "Same original HTTP request reaches native idempotent result resolution");
        require(target.executorEntries.get() == 0, "HTTP reconciliation never invokes another business WRITE");
        require(audits.contains("PROOF_UNRESOLVED") && audits.contains("RESULT_SUBMITTED"),
                "Existing enterprise audit adapter receives proof and result boundaries");
        app.facts.put("httpLostResponseSameOriginalRequestReplayed", true);
        app.facts.put("httpReplayWorksAfterActiveWorkDisappears", true);
        app.facts.put("httpOriginalProofQueryCount", proofQueries.get());
        app.facts.put("httpToolOutcome", replay.path("toolOutcome").asText());
        app.facts.put("httpOperationsAuditStages", List.copyOf(audits));
        return host.operator().getRun(new ProcessRunId(run.value())).orElseThrow();
    }

    private ManagementPrincipal readOnly() {
        return new ManagementPrincipal(domain.tenant(), domain.application(), original.actor(), Set.of(Permission.READ_OPERATIONS));
    }

    private void assertOriginalUnsettled() {
        require(host.operator().listActiveWork(ActiveWorkQuery.firstPage(new ProcessRunId(run.value()), 200)).items()
                .stream().anyMatch(item -> item instanceof ActiveEffect active && active.effectId().equals(effect.effectId())
                        && active.reviewRevision() == effect.reviewRevision()), "Exact original review remains unresolved");
    }

    private HttpResponse<String> send(String method, String path, String body, String token, String requestOrigin)
            throws IOException, InterruptedException {
        var builder = HttpRequest.newBuilder(origin.resolve(path)).timeout(Duration.ofSeconds(10));
        if (token != null) builder.header("Authorization", "Bearer " + token);
        if (requestOrigin != null) builder.header("Origin", requestOrigin);
        if (body != null) builder.header("Content-Type", "application/json").header("X-CFA-Operations", "1");
        return client.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private void loseHttpAcknowledgement(String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", origin.getPort()), 3_000);
            socket.setSoTimeout(10_000);
            String head = "POST " + route + "/reconcile HTTP/1.1\r\nHost: 127.0.0.1:" + origin.getPort()
                    + "\r\nAuthorization: Bearer " + credential.get()
                    + "\r\nContent-Type: application/json\r\nX-CFA-Operations: 1\r\nContent-Length: "
                    + bytes.length + "\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().write(bytes); socket.getOutputStream().flush();
            require(socket.getInputStream().read() == -1, "Committed response is genuinely absent on the TCP connection");
        }
    }

    private static JsonNode json(HttpResponse<String> response, int expected) {
        require(response.statusCode() == expected, "Expected HTTP status " + expected + ", got " + response.statusCode());
        return CampaignConsumer.JSON.readTree(response.body());
    }

    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }

    @Override public void close() throws InterruptedException {
        server.stop(0); executor.shutdown();
        if (!executor.awaitTermination(10, TimeUnit.SECONDS)) throw new IllegalStateException("Owned HTTP handlers did not exit");
    }

    /** Drops only the response, after the real handler has obtained its successful native result. */
    private static final class DropResponse extends HttpExchange {
        private final HttpExchange original; private final AtomicBoolean armed;
        DropResponse(HttpExchange original, AtomicBoolean armed) { this.original = original; this.armed = armed; }
        @Override public Headers getRequestHeaders() { return original.getRequestHeaders(); }
        @Override public Headers getResponseHeaders() { return original.getResponseHeaders(); }
        @Override public URI getRequestURI() { return original.getRequestURI(); }
        @Override public String getRequestMethod() { return original.getRequestMethod(); }
        @Override public HttpContext getHttpContext() { return original.getHttpContext(); }
        @Override public void close() { original.close(); }
        @Override public InputStream getRequestBody() { return original.getRequestBody(); }
        @Override public OutputStream getResponseBody() { return original.getResponseBody(); }
        @Override public void sendResponseHeaders(int code, long length) throws IOException {
            if (code == 200 && armed.compareAndSet(true, false)) { original.close(); throw new IOException("Owned response loss"); }
            original.sendResponseHeaders(code, length);
        }
        @Override public InetSocketAddress getRemoteAddress() { return original.getRemoteAddress(); }
        @Override public int getResponseCode() { return original.getResponseCode(); }
        @Override public InetSocketAddress getLocalAddress() { return original.getLocalAddress(); }
        @Override public String getProtocol() { return original.getProtocol(); }
        @Override public Object getAttribute(String name) { return original.getAttribute(name); }
        @Override public void setAttribute(String name, Object value) { original.setAttribute(name, value); }
        @Override public void setStreams(InputStream input, OutputStream output) { original.setStreams(input, output); }
        @Override public HttpPrincipal getPrincipal() { return original.getPrincipal(); }
    }
}
