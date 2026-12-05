package io.github.ohyusu.longo.service.operations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.DurableAgentRecovery.ToolInspection;
import io.github.ohyusu.longo.durable.DurableAgentRecovery.ToolResultResolution;
import io.github.ohyusu.longo.durable.business.BusinessOperation;
import io.github.ohyusu.longo.durable.business.BusinessProof;
import io.github.ohyusu.longo.http.ManagementPrincipal;
import io.github.ohyusu.longo.http.ManagementPrincipal.Permission;
import io.github.ohyusu.longo.service.DomainKey;
import io.github.ohyusu.longo.service.operations.DurableAgentOperations.*;
import com.alibaba.compileflow.durable.api.DurableOperatorService;
import com.alibaba.compileflow.durable.api.audit.AuditPrincipal;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.run.ProcessRunControl;
import com.alibaba.compileflow.durable.api.run.ProcessRunControlState;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.run.ProcessRunStatus;
import com.alibaba.compileflow.durable.api.run.ProcessRunTermination;
import com.alibaba.compileflow.durable.api.run.ProcessStopPolicy;
import com.alibaba.compileflow.durable.api.run.ActiveWorkSummary;
import com.sun.net.httpserver.HttpServer;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Real loopback HTTP through the public handler and original authorization gate.
 * Native reads, proof queries and result submission are bounded recording collaborators;
 * these tests do not claim PostgreSQL transactions, native idempotence or browser behavior.
 */
@Timeout(15)
class DurableOperationsHttpHandlerTest {
    private static final DomainKey DOMAIN = DomainKey.of("tenant-http", "campaigns");
    private static final RunId RUN = new RunId("527995b0-870a-4f3b-905c-954c3ec5cf6d");
    private static final String EFFECT = "047995b0-870a-4f3b-905c-954c3ec5cf6d";
    private static final String BINDING = "a".repeat(64);
    private static final String TOKEN = "owned-http-test-token";
    private static final ManagementPrincipal PRINCIPAL = new ManagementPrincipal(
            DOMAIN.tenant(), DOMAIN.application(), new IntentActor("owned-idp", "operator-7", ActorKind.HUMAN),
            EnumSet.allOf(Permission.class));
    private static final String COMMAND =
            "{\"expectedReviewRevision\":\"9\",\"reason\":\"verify original publication\",\"auditContextId\":\"incident-27\"}";
    private static final Instant NOW = Instant.parse("2026-11-18T00:00:00Z");

    private final AtomicReference<ManagementPrincipal> current = new AtomicReference<>(PRINCIPAL);
    private final AtomicInteger inspections = new AtomicInteger(), proofQueries = new AtomicInteger();
    private final List<ToolResultResolution> submissions = new ArrayList<>();
    private final List<AuditEvent> audits = new ArrayList<>();
    private final ToolInspection original = new ToolInspection(BINDING, new ToolInvocation(
            RUN, new TurnId("turn-http"), new ToolCallId("call-http"), "publish",
            ToolInput.json("{\"campaignId\":\"campaign-http\",\"expectedRevision\":1}"), Map.of()));
    private final BusinessOperation operation = BusinessOperation.of(
            "campaign-scope", "campaign-http", "original-publication-key", original.invocation());
    private final ToolResult known = ToolResult.success("retained-business-receipt");
    private Supplier<BusinessProof> proof = () -> BusinessProof.result(operation, known);
    private BiFunction<ToolResultResolution, Runnable, ProcessRun> confirmation = (resolution, guard) -> {
        guard.run();
        submissions.add(resolution);
        return run(ProcessRunStatus.CANCELLED);
    };
    private DurableAgentOperations gate;
    private HttpServer server;
    private ThreadPoolExecutor executor;
    private URI origin;
    private HttpClient client;

    @BeforeEach
    void openOwnedHttpServer() throws Exception {
        DurableOperatorService operator = (DurableOperatorService) Proxy.newProxyInstance(
                DurableOperatorService.class.getClassLoader(), new Class<?>[] { DurableOperatorService.class },
                (proxy, method, arguments) -> {
                    if (method.getName().equals("getRun")) {
                        assertThat(arguments[0]).isEqualTo(new ProcessRunId(RUN.value()));
                        return Optional.of(run(ProcessRunStatus.CANCELLED));
                    }
                    throw new AssertionError("Unexpected native operation: " + method.getName());
                });
        AccessPolicy access = new AccessPolicy() {
            public boolean mayAccessRun(ManagementPrincipal principal, DomainKey domain, RunId runId,
                    Permission permission) {
                return DOMAIN.equals(domain) && RUN.equals(runId);
            }
            public boolean mayAccessTool(ManagementPrincipal principal, DomainKey domain, ToolInspection inspected,
                    Permission permission) {
                return DOMAIN.equals(domain) && original.equals(inspected);
            }
        };
        gate = new DurableAgentOperations(DOMAIN, operator, (runId, effectId) -> {
            assertThat(runId).isEqualTo(RUN);
            assertThat(effectId).isEqualTo(EFFECT);
            inspections.incrementAndGet();
            return original;
        }, (resolution, guard) -> confirmation.apply(resolution, guard), access,
                (domain, inspected) -> new BoundProofQuery(BINDING, operation, () -> {
                    proofQueries.incrementAndGet();
                    return proof.get();
                }), audits::add);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        server.createContext("/agent-operations", new DurableOperationsHttpHandler(gate,
                token -> TOKEN.equals(token) ? Optional.ofNullable(current.get()) : Optional.empty(),
                "/agent-operations", origin));
        executor = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8));
        server.setExecutor(executor);
        server.start();
        client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER).build();
    }

    @AfterEach
    void closeOwnedHttpServer() throws Exception {
        if (server != null) server.stop(0);
        if (executor != null) {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(3, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void authenticatedPageAndPayloadUseSeparateCurrentPermissions() throws Exception {
        assertThat(request("GET", "/", null, false).statusCode()).isEqualTo(401);
        current.set(new ManagementPrincipal(DOMAIN.tenant(), DOMAIN.application(), PRINCIPAL.actor(),
                Set.of(Permission.READ_OPERATIONS)));
        HttpResponse<String> page = request("GET", "/", null, true);
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.headers().firstValue("Content-Security-Policy").orElseThrow())
                .contains("default-src 'none'", "frame-ancestors 'none'");
        assertThat(page.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(page.body()).contains("运行处理").doesNotContain(TOKEN);
        assertThat(request("GET", "/operations.js", null, true).body())
                .contains("credentials: \"same-origin\"").doesNotContain(TOKEN, "localStorage");
        assertThat(request("GET", runPath(), null, true).statusCode()).isEqualTo(200);
        assertThat(request("GET", effectPath("inspection"), null, true).statusCode()).isEqualTo(403);
        assertThat(request("POST", effectPath("reconcile"), COMMAND, true).statusCode()).isEqualTo(403);
        assertThat(inspections.get()).isZero();
        assertThat(proofQueries.get()).isZero();
    }

    @Test
    void originalKnownResultIsSubmittedWithoutReopeningCancelledRun() throws Exception {
        HttpResponse<String> inspected = request("GET", effectPath("inspection"), null, true);
        assertThat(inspected.statusCode()).isEqualTo(200);
        assertThat(inspected.body()).contains(BINDING, "campaign-http").doesNotContain(TOKEN);
        HttpResponse<String> response = request("POST", effectPath("reconcile"), COMMAND, true);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"resultSubmitted\":true", "\"status\":\"CANCELLED\"",
                "\"toolOutcome\":\"SUCCEEDED\"").doesNotContain("retained-business-receipt", "campaign-http");
        assertThat(submissions).hasSize(1);
        ToolResultResolution submitted = submissions.get(0);
        assertThat(submitted.invocation()).isEqualTo(original.invocation());
        assertThat(submitted.effectId()).isEqualTo(EFFECT);
        assertThat(submitted.expectedReviewRevision()).isEqualTo(9);
        assertThat(submitted.actor()).isEqualTo(new AuditPrincipal("management:" + BusinessOperation.digest(
                DOMAIN.tenant(), DOMAIN.application(), PRINCIPAL.actor().issuerId(),
                PRINCIPAL.actor().subjectId(), PRINCIPAL.actor().kind().name())));
        assertThat(audits).extracting(AuditEvent::stage)
                .containsExactly(AuditStage.CONFIRMING_RESULT, AuditStage.RESULT_SUBMITTED);
    }

    @Test
    void bodyCannotSupplyActorResultProofOrAnotherBusinessIdentity() throws Exception {
        for (String field : List.of("actor", "result", "proof", "businessKey", "continuation", "bindingDigest")) {
            String body = COMMAND.substring(0, COMMAND.length() - 1) + ",\"" + field + "\":\"replacement\"}";
            HttpResponse<String> response = request("POST", effectPath("reconcile"), body, true);
            assertThat(response.statusCode()).as(field).isEqualTo(400);
            assertThat(response.body()).contains("\"reconciliationOutcome\":\"NOT_ATTEMPTED\"");
        }
        assertThat(proofQueries.get()).isZero();
        assertThat(submissions).isEmpty();
    }

    @Test
    void decimalRevisionCannotBeRoundedByJsonNumberConversion() throws Exception {
        String body = COMMAND.replace("\"9\"", "9007199254740993");
        HttpResponse<String> response = request("POST", effectPath("reconcile"), body, true);
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(submissions).isEmpty();
        assertThat(proofQueries.get()).isZero();
    }

    @Test
    void permissionRevokedDuringOriginalProofReadPreventsSubmission() throws Exception {
        proof = () -> {
            current.set(new ManagementPrincipal(DOMAIN.tenant(), DOMAIN.application(), PRINCIPAL.actor(),
                    Set.of(Permission.READ_OPERATIONS, Permission.INSPECT_RECOVERY_PAYLOAD)));
            return BusinessProof.result(operation, known);
        };
        HttpResponse<String> response = request("POST", effectPath("reconcile"), COMMAND, true);
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).contains("\"reconciliationOutcome\":\"UNKNOWN\"")
                .doesNotContain("retained-business-receipt");
        assertThat(proofQueries.get()).isEqualTo(1);
        assertThat(submissions).isEmpty();
    }

    @Test
    void sameTokenChangingStableActorDuringIoCannotBorrowOriginalAuthority() throws Exception {
        proof = () -> {
            current.set(new ManagementPrincipal(DOMAIN.tenant(), DOMAIN.application(),
                    new IntentActor("owned-idp", "another-operator", ActorKind.HUMAN), PRINCIPAL.permissions()));
            return BusinessProof.result(operation, known);
        };
        HttpResponse<String> response = request("POST", effectPath("reconcile"), COMMAND, true);
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).contains("\"reconciliationOutcome\":\"UNKNOWN\"");
        assertThat(submissions).isEmpty();
    }

    @Test
    void unknownAndConflictingTargetProofNeverSubmitAnInventedResult() throws Exception {
        for (BusinessProof.Kind kind : List.of(BusinessProof.Kind.UNKNOWN, BusinessProof.Kind.OPERATION_CONFLICT,
                BusinessProof.Kind.UNVERIFIABLE)) {
            proof = () -> BusinessProof.unresolved(operation, kind);
            HttpResponse<String> response = request("POST", effectPath("reconcile"), COMMAND, true);
            assertThat(response.statusCode()).as(kind.name()).isEqualTo(200);
            assertThat(response.body()).contains("\"resultSubmitted\":false", "\"proofKind\":\"" + kind + "\"")
                    .doesNotContain("toolOutcome");
        }
        assertThat(submissions).isEmpty();
    }

    @Test
    void lostConfirmationReplyKeepsUnknownAndRetryUsesSameOriginalCommand() throws Exception {
        confirmation = (resolution, guard) -> {
            guard.run();
            submissions.add(resolution);
            if (submissions.size() == 1) throw new IllegalStateException("private target response failure");
            return run(ProcessRunStatus.CANCELLED);
        };
        HttpResponse<String> lost = request("POST", effectPath("reconcile"), COMMAND, true);
        assertThat(lost.statusCode()).isEqualTo(503);
        assertThat(lost.body()).contains("\"reconciliationOutcome\":\"UNKNOWN\"",
                "INSPECT_OR_RETRY_SAME_ORIGINAL_REQUEST").doesNotContain("private target");
        HttpResponse<String> retry = request("POST", effectPath("reconcile"), COMMAND, true);
        assertThat(retry.statusCode()).isEqualTo(200);
        assertThat(retry.body()).contains("\"resultSubmitted\":true", "\"status\":\"CANCELLED\"");
        assertThat(submissions).hasSize(2);
        assertThat(submissions.get(1)).isEqualTo(submissions.get(0));
    }

    @Test
    void lateAuthorizationLossDoesNotMisreportEarlierSubmissionAsNotAttempted() throws Exception {
        confirmation = (resolution, guard) -> {
            guard.run();
            submissions.add(resolution);
            current.set(null);
            return run(ProcessRunStatus.CANCELLED);
        };
        HttpResponse<String> response = request("POST", effectPath("reconcile"), COMMAND, true);
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.body()).contains("\"reconciliationOutcome\":\"UNKNOWN\"");
        assertThat(submissions).hasSize(1);
        current.set(PRINCIPAL);
        HttpResponse<String> observed = request("GET", runPath(), null, true);
        assertThat(observed.statusCode()).isEqualTo(200);
        assertThat(observed.body()).contains("\"status\":\"CANCELLED\"");
        assertThat(submissions).hasSize(1);
    }

    @Test
    void foreignDomainAndCrossOriginCannotReachOriginalProof() throws Exception {
        current.set(new ManagementPrincipal("foreign-tenant", DOMAIN.application(),
                PRINCIPAL.actor(), PRINCIPAL.permissions()));
        assertThat(request("GET", runPath(), null, true).statusCode()).isEqualTo(403);
        current.set(PRINCIPAL);
        HttpRequest crossOrigin = builder(effectPath("reconcile"), true)
                .header("Origin", "https://foreign.example").header("Content-Type", "application/json")
                .header("X-CFA-Operations", "1").POST(HttpRequest.BodyPublishers.ofString(COMMAND)).build();
        HttpResponse<String> denied = client.send(crossOrigin, HttpResponse.BodyHandlers.ofString());
        assertThat(denied.statusCode()).isEqualTo(403);
        assertThat(denied.body()).contains("\"reconciliationOutcome\":\"NOT_ATTEMPTED\"");
        assertThat(proofQueries.get()).isZero();
        assertThat(submissions).isEmpty();
    }

    @Test
    void configuredOriginUsesTheBrowsersHostAndDefaultPortSerialization() throws Exception {
        for (Map.Entry<String, String> example : Map.of(
                "https://EXAMPLE.COM:443", "https://example.com",
                "http://EXAMPLE.COM:80", "http://example.com",
                "https://EXAMPLE.COM:8443", "https://example.com:8443",
                "http://[::1]:80", "http://[::1]").entrySet()) {
            replacePublicOrigin(URI.create(example.getKey()));
            HttpResponse<String> response = requestWithOrigin(example.getValue());
            assertThat(response.statusCode()).as(example.getKey()).isEqualTo(200);
            assertThat(response.body()).contains("\"resultSubmitted\":true");
        }
        assertThat(proofQueries.get()).isEqualTo(4);
        assertThat(submissions).hasSize(4);
    }

    @Test
    void canonicalOriginDoesNotAllowAnotherSchemePortOrHost() throws Exception {
        replacePublicOrigin(URI.create("https://EXAMPLE.COM:443"));
        for (String supplied : List.of("http://example.com", "https://example.com:444",
                "https://sub.example.com", "https://example.com.attacker.test", "null")) {
            HttpResponse<String> response = requestWithOrigin(supplied);
            assertThat(response.statusCode()).as(supplied).isEqualTo(403);
            assertThat(response.body()).contains("\"reconciliationOutcome\":\"NOT_ATTEMPTED\"");
        }
        assertThat(proofQueries.get()).isZero();
        assertThat(submissions).isEmpty();
    }

    @Test
    void configuredOriginRejectsPortsOutsideTheNetworkRange() {
        assertThatThrownBy(() -> new DurableOperationsHttpHandler(gate,
                token -> Optional.of(PRINCIPAL), "/agent-operations",
                URI.create("https://example.com:65536"))).isInstanceOf(IllegalArgumentException.class);
    }

    private void replacePublicOrigin(URI configuredOrigin) {
        server.removeContext("/agent-operations");
        server.createContext("/agent-operations", new DurableOperationsHttpHandler(gate,
                token -> TOKEN.equals(token) ? Optional.ofNullable(current.get()) : Optional.empty(),
                "/agent-operations", configuredOrigin));
    }

    private HttpResponse<String> requestWithOrigin(String supplied) throws Exception {
        HttpRequest request = builder(effectPath("reconcile"), true)
                .header("Origin", supplied).header("Content-Type", "application/json")
                .header("X-CFA-Operations", "1").POST(HttpRequest.BodyPublishers.ofString(COMMAND)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpRequest.Builder builder(String suffix, boolean authenticated) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(origin.resolve("/agent-operations" + suffix))
                .timeout(Duration.ofSeconds(4));
        if (authenticated) builder.header("Authorization", "Bearer " + TOKEN);
        return builder;
    }

    private HttpResponse<String> request(String method, String suffix, String body, boolean authenticated)
            throws Exception {
        HttpRequest.Builder builder = builder(suffix, authenticated);
        if (body != null) builder.header("Content-Type", "application/json").header("X-CFA-Operations", "1");
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String runPath() {
        return "/v1/runs/" + RUN.value();
    }

    private static String effectPath(String operation) {
        String reference = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(EFFECT.getBytes(StandardCharsets.UTF_8));
        return runPath() + "/tools/" + reference + "/" + operation;
    }

    private static ProcessRun run(ProcessRunStatus status) {
        ProcessRunTermination termination = new ProcessRunTermination(ProcessRunTermination.Kind.CANCELLED,
                NOW, null, null, java.util.UUID.fromString(RUN.value()), "USER",
                ProcessStopPolicy.waitConfirmed(), null, List.of());
        return new ProcessRun(new ProcessRunId(RUN.value()), "default", "agent", null, status,
                new ProcessRunControl(ProcessRunControlState.ACTIVE, 0), ActiveWorkSummary.NONE,
                NOW, null, null, null, termination, NOW, NOW, NOW);
    }
}
