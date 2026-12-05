package io.github.ohyusu.longo.client;

import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.api.management.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.protocol.management.ManagementCodec;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;

class ManagementClientTest {
    private static final String R = "sha256:" + "1".repeat(64), OTHER = "sha256:" + "2".repeat(64);
    private static final IntentActor ACTOR = new IntentActor("issuer", "operator", ActorKind.HUMAN);
    private static final Instant TIME = Instant.parse("2026-10-27T01:02:03.123456Z");
    private static final ReleaseExecutionRevocationRequest REQUEST = new ReleaseExecutionRevocationRequest(0, R);
    private static final ReleaseAdmissionPolicyUpdate UPDATE = new ReleaseAdmissionPolicyUpdate(1, R, List.of(R));

    @Test void policyV1AndExecutionV2UseDistinctCommandsAndBothOriginalKeyLookupForms() throws Exception {
        var policy = policyReceipt("policy"); var revoke = revokeReceipt("domain", ACTOR, "revoke", REQUEST);
        try (Peer peer = new Peer(); ManagementClient client = peer.client()) {
            peer.action.set(exchange -> {
                assertNull(exchange.getRequestHeaders().getFirst("CFA-Command-Scope"));
                assertEquals("Bearer management-token", exchange.getRequestHeaders().getFirst("Authorization"));
                String path = exchange.getRequestURI().getRawPath();
                if (path.equals("/v1/management/release-admission-policy")) {
                    if (exchange.getRequestMethod().equals("GET")) reply(exchange, 200, ManagementCodec.policy(policy.policy()).bytes());
                    else { assertEquals("PUT", exchange.getRequestMethod()); assertEquals("policy", exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                        assertArrayEquals(ManagementCodec.update(UPDATE).bytes(), exchange.getRequestBody().readAllBytes()); reply(exchange, 200, wire(policy)); }
                } else if (path.equals("/v1/management/release-execution-revocations")) {
                    assertEquals("POST", exchange.getRequestMethod()); assertEquals("revoke", exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                    assertArrayEquals(ManagementCodec.revocationRequest(REQUEST).bytes(), exchange.getRequestBody().readAllBytes()); reply(exchange, 200, wire(revoke));
                } else if (path.equals("/v1/management/releases/" + R + "/execution-eligibility")) {
                    reply(exchange, 200, ManagementCodec.eligibility(new ReleaseExecutionEligibility("domain", R, 1,
                            ReleaseExecutionEligibility.State.REVOKED, TIME, Optional.of(ManagementCodec.receipt(revoke).digest()))).bytes());
                } else if (path.equals("/v1/management/commands/revoke")) reply(exchange, 200, wire(revoke));
                else if (path.equals("/v1/management/commands/policy")) reply(exchange, 200, wire(policy));
                else throw new AssertionError("unexpected route");
            });
            assertEquals(policy.policy(), await(client.policy()));
            assertEquals(policy, assertInstanceOf(ManagementClient.Accepted.class, await(client.replacePolicy(UPDATE, "policy"))).receipt());
            assertEquals(revoke, assertInstanceOf(ManagementClient.Accepted.class, await(client.revokeExecution(REQUEST, "revoke"))).receipt());
            assertEquals(ReleaseExecutionEligibility.State.REVOKED, await(client.executionEligibility(R)).state());
            assertEquals(revoke, assertInstanceOf(ManagementClient.Found.class, await(client.command("revoke"))).receipt());
            assertEquals(revoke, assertInstanceOf(ManagementClient.Found.class, await(client.command(client.revocationLookup(REQUEST, "revoke")))).receipt());
            assertEquals(policy, assertInstanceOf(ManagementClient.Found.class, await(client.command(client.policyLookup(UPDATE, "policy")))).receipt());
            assertEquals(7, peer.attempts.get());
        }
    }
    @Test void canonicalButWrongIdentityIntentKindAndStatusNeverBecomeAcceptance() throws Exception {
        List<ManagementReceipt> wrong = List.of(
                revokeReceipt("other-domain", ACTOR, "key", REQUEST),
                revokeReceipt("domain", new IntentActor("issuer", "other", ActorKind.HUMAN), "key", REQUEST),
                revokeReceipt("domain", ACTOR, "other-key", REQUEST),
                revokeReceipt("domain", ACTOR, "key", new ReleaseExecutionRevocationRequest(1, R)),
                revokeReceipt("domain", ACTOR, "key", new ReleaseExecutionRevocationRequest(0, OTHER)),
                policyReceipt("key"));
        try (Peer peer = new Peer(); ManagementClient client = peer.client()) {
            for (ManagementReceipt value : wrong) {
                peer.action.set(exchange -> reply(exchange, 200, wire(value)));
                assertInvalid(await(client.revokeExecution(REQUEST, "key")));
                assertReadInvalid(client.command(client.revocationLookup(REQUEST, "key")));
            }
            peer.action.set(exchange -> reply(exchange, 202, wire(revokeReceipt("domain", ACTOR, "key", REQUEST))));
            assertInvalid(await(client.revokeExecution(REQUEST, "key")));
            peer.action.set(exchange -> reply(exchange, 200, ManagementCodec.eligibility(new ReleaseExecutionEligibility("domain", OTHER,
                    0, ReleaseExecutionEligibility.State.NOT_REVOKED, TIME, Optional.empty())).bytes()));
            assertReadInvalid(client.executionEligibility(R));
            assertThrows(IllegalArgumentException.class, () -> client.command(new ManagementClient.LookupRef("other", ACTOR, "key", Optional.empty(), Optional.empty())));
        }
    }
    @Test void lostAcknowledgementIsOneSendThenOriginalKeyRecoversExactReceipt() throws Exception {
        var stored = new AtomicReference<ReleaseExecutionRevocationReceipt>(); var writes = new AtomicInteger();
        try (Peer peer = new Peer(); ManagementClient client = peer.client()) {
            peer.action.set(exchange -> {
                if (exchange.getRequestMethod().equals("POST")) {
                    writes.incrementAndGet(); assertArrayEquals(ManagementCodec.revocationRequest(REQUEST).bytes(), exchange.getRequestBody().readAllBytes());
                    stored.set(revokeReceipt("domain", ACTOR, "original", REQUEST));
                    byte[] body = wire(stored.get());
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length + 16L);
                    exchange.getResponseBody().write(body, 0, body.length / 2); exchange.close();
                } else reply(exchange, 200, wire(stored.get()));
            });
            var uncertain = assertInstanceOf(ManagementClient.Unconfirmed.class, await(client.revokeExecution(REQUEST, "original")));
            assertEquals(ManagementClient.UnconfirmedReason.TRANSPORT, uncertain.reason());
            assertEquals(1, writes.get());
            var recovered = assertInstanceOf(ManagementClient.Found.class, await(client.command("original")));
            assertEquals(stored.get(), recovered.receipt()); assertEquals(1, writes.get()); assertEquals(2, peer.attempts.get());
            assertArrayEquals(wire(stored.get()), wire(recovered.receipt()));
        }
    }
    @Test void errorsRequireKnownVersionStatusKeyAndKnowledgeAndLookupAbsenceIsSeparate() throws Exception {
        try (Peer peer = new Peer(); ManagementClient client = peer.client()) {
            for (var code : List.of(ManagementError.Code.EXECUTION_REVISION_CONFLICT, ManagementError.Code.RELEASE_ALREADY_REVOKED)) {
                var error = error(code, ManagementError.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, "key");
                peer.action.set(exchange -> reply(exchange, 409, ManagementCodec.error(error).bytes()));
                assertEquals(error, assertInstanceOf(ManagementClient.Rejected.class, await(client.revokeExecution(REQUEST, "key"))).error());
                if (code == ManagementError.Code.EXECUTION_REVISION_CONFLICT)
                    assertInvalid(await(client.replacePolicy(UPDATE, "key")));
            }
            peer.action.set(exchange -> reply(exchange, 409, ManagementCodec.error(error(ManagementError.Code.POLICY_REVISION_CONFLICT,
                    ManagementError.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, "key")).bytes()));
            assertInvalid(await(client.revokeExecution(REQUEST, "key")));
            var error = error(ManagementError.Code.OUTCOME_UNKNOWN, ManagementError.AdmissionKnowledge.UNKNOWN, "key");
            peer.action.set(exchange -> reply(exchange, 503, ManagementCodec.error(error).bytes()));
            assertEquals(ManagementClient.UnconfirmedReason.AUTHORITY_UNDETERMINED,
                    assertInstanceOf(ManagementClient.Unconfirmed.class, await(client.revokeExecution(REQUEST, "key"))).reason());
            byte[] conflict = ManagementCodec.error(error(ManagementError.Code.EXECUTION_REVISION_CONFLICT,
                    ManagementError.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, "key")).bytes();
            for (byte[] bad : List.of(bytes(text(conflict).replace("/v1", "/v9")), bytes(text(conflict).replace("EXECUTION_REVISION_CONFLICT", "FUTURE_ERROR")),
                    bytes(text(conflict).replace("\"key\"", "\"other\"")))) {
                peer.action.set(exchange -> reply(exchange, 409, bad)); assertInvalid(await(client.revokeExecution(REQUEST, "key")));
            }
            peer.action.set(exchange -> reply(exchange, 503, conflict)); assertInvalid(await(client.revokeExecution(REQUEST, "key")));
            var absent = error(ManagementError.Code.NOT_OBSERVED, ManagementError.AdmissionKnowledge.NOT_OBSERVED, "key");
            peer.action.set(exchange -> reply(exchange, 404, ManagementCodec.error(absent).bytes()));
            assertInstanceOf(ManagementClient.NotObserved.class, await(client.command("key")));
            assertInvalid(await(client.revokeExecution(REQUEST, "key")));
            var forbidden = error(ManagementError.Code.FORBIDDEN, ManagementError.AdmissionKnowledge.UNKNOWN, null);
            peer.action.set(exchange -> reply(exchange, 403, ManagementCodec.error(forbidden).bytes()));
            var failure = assertThrows(ExecutionException.class, () -> await(client.command("key")));
            assertEquals(ManagementClient.ReadFailure.Reason.AUTHORITY_ERROR, assertInstanceOf(ManagementClient.ReadFailure.class, failure.getCause()).reason());
        }
    }
    @Test void revokedReleaseIsKnownPolicyRefusalOnlyForTheMatchingStatusAndOriginalKey() throws Exception {
        var revoked = error(ManagementError.Code.RELEASE_ALREADY_REVOKED,
                ManagementError.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, "original");
        try (Peer peer = new Peer(); ManagementClient client = peer.client()) {
            peer.action.set(exchange -> {
                assertEquals("PUT", exchange.getRequestMethod());
                assertEquals("/v1/management/release-admission-policy", exchange.getRequestURI().getPath());
                assertEquals("original", exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                assertArrayEquals(ManagementCodec.update(UPDATE).bytes(), exchange.getRequestBody().readAllBytes());
                reply(exchange, 409, ManagementCodec.error(revoked).bytes());
            });
            var result = assertInstanceOf(ManagementClient.Rejected.class,
                    await(client.replacePolicy(UPDATE, "original")));
            assertEquals(revoked, result.error());
            assertEquals(client.policyLookup(UPDATE, "original"), result.lookupRef());
            assertEquals(1, peer.attempts.get());
            peer.action.set(exchange -> reply(exchange, 503, ManagementCodec.error(revoked).bytes()));
            assertInvalid(await(client.replacePolicy(UPDATE, "original")));
            peer.action.set(exchange -> reply(exchange, 409, ManagementCodec.error(error(
                    ManagementError.Code.RELEASE_ALREADY_REVOKED,
                    ManagementError.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, "other")).bytes()));
            assertInvalid(await(client.replacePolicy(UPDATE, "original")));
            assertEquals(3, peer.attempts.get());
        }
    }
    @Test void credentialsAreFreshReceiveBoundsAndMediaAreEnforcedAndCloseDoesNotSend() throws Exception {
        var credential = new AtomicReference<>("first"); var seen = new ArrayList<String>();
        try (Peer peer = new Peer(); ManagementClient client = peer.client(credential::get, 4096)) {
            var receipt = revokeReceipt("domain", ACTOR, "key", REQUEST);
            peer.action.set(exchange -> { seen.add(exchange.getRequestHeaders().getFirst("Authorization")); reply(exchange, 200, wire(receipt)); });
            await(client.command("key")); credential.set("second"); await(client.command("key"));
            assertEquals(List.of("Bearer first", "Bearer second"), seen);
            peer.action.set(exchange -> { exchange.getResponseHeaders().set("Content-Type", "text/plain"); byte[] body = wire(receipt);
                exchange.sendResponseHeaders(200, body.length); exchange.getResponseBody().write(body); exchange.close(); });
            assertInvalid(await(client.revokeExecution(REQUEST, "key")));
            peer.action.set(exchange -> reply(exchange, 200, new byte[4097]));
            assertEquals(ManagementClient.UnconfirmedReason.TRANSPORT,
                    assertInstanceOf(ManagementClient.Unconfirmed.class, await(client.revokeExecution(REQUEST, "key"))).reason());
            int before = peer.attempts.get(); client.close();
            assertThrows(ExecutionException.class, () -> await(client.command("key"))); assertEquals(before, peer.attempts.get());
        }
    }
    @Test void cancellingConsumerFutureDoesNotCancelOriginalCommandOrPreventLookup() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var completed = new CountDownLatch(1);
        var receipt = revokeReceipt("domain", ACTOR, "key", REQUEST);
        try (Peer peer = new Peer(); ManagementClient client = peer.client()) {
            peer.action.set(exchange -> {
                if (exchange.getRequestMethod().equals("POST")) { exchange.getRequestBody().readAllBytes(); entered.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS)); reply(exchange, 200, wire(receipt)); completed.countDown(); }
                else reply(exchange, 200, wire(receipt));
            });
            var future = client.revokeExecution(REQUEST, "key").toCompletableFuture(); assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(future.cancel(true)); release.countDown(); assertTrue(completed.await(5, TimeUnit.SECONDS));
            assertEquals(receipt, assertInstanceOf(ManagementClient.Found.class, await(client.command("key"))).receipt());
            assertEquals(2, peer.attempts.get());
        } finally { release.countDown(); }
    }
    @Test void dependenciesReadUsesExactReleaseWithoutCommandHeadersAndPreservesDeclaredBoundaries() throws Exception {
        try (Peer peer = new Peer(); ManagementClient client = peer.client()) {
            for (long count : List.of(7L, 0L)) {
                var observation = dependencies("domain", R, count);
                peer.action.set(exchange -> {
                    assertEquals("GET", exchange.getRequestMethod());
                    assertEquals("/v1/management/releases/" + R + "/dependencies", exchange.getRequestURI().getRawPath());
                    assertNull(exchange.getRequestURI().getRawQuery());
                    assertNull(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                    assertNull(exchange.getRequestHeaders().getFirst("CFA-Command-Scope"));
                    assertEquals(0, exchange.getRequestBody().readAllBytes().length);
                    reply(exchange, 200, ManagementCodec.dependencies(observation).bytes());
                });
                var actual = await(client.dependencies(R));
                assertEquals(observation, actual);
                assertEquals(ReleaseDependencies.Coverage.SOURCE_DATABASE_ONLY, actual.coverage());
                assertEquals(ReleaseDependencies.Qualification.NOT_EVALUATED, actual.local().qualification());
                assertNotEquals(actual.source().observedAt(), actual.local().observedAt());
            }
            assertEquals(2, peer.attempts.get());
        }
    }
    @Test void dependenciesRejectWrongDomainReleaseAndInvalidRequestDigest() throws Exception {
        try (Peer peer = new Peer(); ManagementClient client = peer.client()) {
            for (var wrong : List.of(dependencies("other-domain", R, 0), dependencies("domain", OTHER, 0))) {
                peer.action.set(exchange -> reply(exchange, 200, ManagementCodec.dependencies(wrong).bytes()));
                assertReadInvalid(client.dependencies(R));
            }
            int before = peer.attempts.get();
            for (String invalid : List.of("release", R + "/dependencies", "sha256:" + "A".repeat(64)))
                assertThrows(IllegalArgumentException.class, () -> client.dependencies(invalid));
            assertEquals(before, peer.attempts.get());
        }
    }
    @Test void dependenciesPreserveAuthorityErrorsWithoutRetryOrZeroFallback() throws Exception {
        try (Peer peer = new Peer(); ManagementClient client = peer.client()) {
            var codes = List.of(ManagementError.Code.UNAUTHENTICATED, ManagementError.Code.FORBIDDEN,
                    ManagementError.Code.SERVICE_UNAVAILABLE);
            var statuses = List.of(401, 403, 503);
            for (int i = 0; i < codes.size(); i++) {
                var expected = error(codes.get(i), ManagementError.AdmissionKnowledge.UNKNOWN, null);
                int status = statuses.get(i);
                peer.action.set(exchange -> reply(exchange, status, ManagementCodec.error(expected).bytes()));
                var failed = assertThrows(ExecutionException.class, () -> await(client.dependencies(R)));
                var failure = assertInstanceOf(ManagementClient.ReadFailure.class, failed.getCause());
                assertEquals(ManagementClient.ReadFailure.Reason.AUTHORITY_ERROR, failure.reason());
                assertEquals(Optional.of(expected), failure.error());
                assertEquals(i + 1, peer.attempts.get());
            }
        }
    }
    @Test void damagedAndOversizedDependenciesFailWithoutReplacingAnEarlierObservation() throws Exception {
        var original = dependencies("domain", R, 7);
        var observed = new AtomicReference<ReleaseDependencies>();
        try (Peer peer = new Peer(); ManagementClient client = peer.client(() -> "management-token", 4096)) {
            byte[] valid = ManagementCodec.dependencies(original).bytes();
            peer.action.set(exchange -> reply(exchange, 200, valid));
            await(client.dependencies(R).thenAccept(observed::set)); assertEquals(original, observed.get());
            for (byte[] broken : List.of(bytes("{"), bytes(text(valid).replace("SOURCE_DATABASE_ONLY", "GLOBAL")))) {
                peer.action.set(exchange -> reply(exchange, 200, broken));
                assertReadInvalid(client.dependencies(R).thenAccept(observed::set));
                assertEquals(original, observed.get());
            }
            peer.action.set(exchange -> reply(exchange, 200, new byte[4097]));
            var failed = assertThrows(ExecutionException.class, () -> await(client.dependencies(R).thenAccept(observed::set)));
            assertEquals(ManagementClient.ReadFailure.Reason.TRANSPORT,
                    assertInstanceOf(ManagementClient.ReadFailure.class, failed.getCause()).reason());
            assertEquals(original, observed.get()); assertEquals(7, observed.get().source().sessions().total());
            assertEquals(4, peer.attempts.get());
        }
    }
    @Test void dependencyReadsUseFreshCredentialsAndClosedClientDoesNotSend() throws Exception {
        var credential = new AtomicReference<>("first"); var fetched = new AtomicInteger(); var seen = new ArrayList<String>();
        try (Peer peer = new Peer(); ManagementClient client = peer.client(() -> { fetched.incrementAndGet(); return credential.get(); }, 4096)) {
            peer.action.set(exchange -> {
                seen.add(exchange.getRequestHeaders().getFirst("Authorization"));
                reply(exchange, 200, ManagementCodec.dependencies(dependencies("domain", R, 0)).bytes());
            });
            await(client.dependencies(R)); credential.set("second"); await(client.dependencies(R));
            assertEquals(List.of("Bearer first", "Bearer second"), seen);
            int before = peer.attempts.get(); client.close();
            var failed = assertThrows(ExecutionException.class, () -> await(client.dependencies(R)));
            assertInstanceOf(IllegalStateException.class, failed.getCause());
            assertEquals(before, peer.attempts.get()); assertEquals(2, fetched.get());
        }
    }
    private static ReleaseDependencies dependencies(String domain, String release, long count) {
        return new ReleaseDependencies(domain, release,
                new ReleaseDependencies.Source(TIME, Optional.empty(), new ReleaseDependencies.Sessions(count, count, 0, 0, count),
                        new ReleaseDependencies.Turns(count, count, count), new ReleaseDependencies.Runs(count, count, count), count,
                        new ReleaseDependencies.Effects(count, count, count, count, count),
                        new ReleaseDependencies.Interactions(count, count, count), new ReleaseDependencies.Commands(count, count, count),
                        new ReleaseDependencies.Projection(count, count, count, count, count), new ReleaseDependencies.Retention(count, count)),
                new ReleaseDependencies.Local(TIME.plusSeconds(1), ReleaseDependencies.ServiceState.RUNNING,
                        ReleaseDependencies.RoutingMode.REGISTERED, count, ReleaseDependencies.Qualification.NOT_EVALUATED),
                ReleaseDependencies.Coverage.SOURCE_DATABASE_ONLY);
    }
    private static void assertInvalid(Object value) {
        assertEquals(ManagementClient.UnconfirmedReason.INVALID_REPLY, assertInstanceOf(ManagementClient.Unconfirmed.class, value).reason());
    }
    private static void assertReadInvalid(CompletionStage<?> stage) {
        var error = assertThrows(ExecutionException.class, () -> await(stage));
        assertEquals(ManagementClient.ReadFailure.Reason.INVALID_REPLY, assertInstanceOf(ManagementClient.ReadFailure.class, error.getCause()).reason());
    }
    private static ManagementError error(ManagementError.Code code, ManagementError.AdmissionKnowledge knowledge, String key) {
        return new ManagementError(code, knowledge, Optional.ofNullable(key));
    }
    private static ReleaseExecutionRevocationReceipt revokeReceipt(String domain, IntentActor actor, String key, ReleaseExecutionRevocationRequest request) {
        var result = new ReleaseExecutionRevocationReceipt.Result(request.releaseRef(), request.expectedExecutionRevision() + 1, OTHER);
        return new ReleaseExecutionRevocationReceipt(domain, "command-" + key, key, actor,
                ManagementCodec.revocationIntent(domain, actor, request).digest(), TIME, ManagementCodec.revocationResult(result).digest(), result);
    }
    private static ManagementCommandReceipt policyReceipt(String key) {
        var policy = new ReleaseAdmissionPolicy("domain", 2, R, List.of(R), TIME, ReleaseAdmissionPolicy.Origin.COMMAND, Optional.of(ACTOR));
        return new ManagementCommandReceipt("domain", "command-" + key, key, ACTOR, ManagementCodec.intent("domain", ACTOR, UPDATE).digest(), TIME,
                ManagementCodec.policy(policy).digest(), policy);
    }
    private static <T> T await(CompletionStage<T> stage) throws Exception { return stage.toCompletableFuture().get(5, TimeUnit.SECONDS); }
    private static byte[] wire(ManagementReceipt value) { return ManagementCodec.receipt(value).bytes(); }
    private static byte[] bytes(String value) { return value.getBytes(StandardCharsets.UTF_8); }
    private static String text(byte[] value) { return new String(value, StandardCharsets.UTF_8); }
    private static void reply(HttpExchange exchange, int status, byte[] body) throws Exception {
        exchange.getResponseHeaders().set("Content-Type", "application/json"); exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body); exchange.close();
    }
    @FunctionalInterface private interface Action { void handle(HttpExchange exchange) throws Exception; }
    private static final class Peer implements AutoCloseable {
        final HttpServer server; final ExecutorService executor = Executors.newCachedThreadPool();
        final AtomicInteger attempts = new AtomicInteger(); final AtomicReference<Action> action = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        Peer() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8); server.setExecutor(executor);
            server.createContext("/", exchange -> { attempts.incrementAndGet(); try { action.get().handle(exchange); }
                catch (Throwable failed) { failure.compareAndSet(null, failed); exchange.close(); } }); server.start();
        }
        ManagementClient client() { return client(() -> "management-token", ManagementCodec.MAX_BYTES); }
        ManagementClient client(Supplier<String> credential, int max) {
            return ManagementClient.open(new ManagementClient.Options(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    credential, "domain", ACTOR, Duration.ofSeconds(3), max));
        }
        @Override public void close() throws Exception {
            server.stop(0); executor.shutdownNow(); assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            if (failure.get() != null) throw new AssertionError("Peer assertion failed", failure.get());
        }
    }
}
