package io.github.ohyusu.longo.http;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import static org.junit.jupiter.api.Assertions.*;

/** Real HTTP routing checks. Stub authorities establish transport isolation, not database availability. */
class SessionHttpRecoveryObservationIsolationTest {
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static final SessionPrincipal OWNER = new SessionPrincipal("tenant", "app",
            new IntentActor("issuer", "subject", ActorKind.HUMAN), "sha256:" + "a".repeat(64),
            EnumSet.allOf(SessionPrincipal.Permission.class));
    private static final SessionPrincipal NO_READ = new SessionPrincipal("tenant", "app", OWNER.actor(),
            OWNER.ownerBindingRef(), Set.of(SessionPrincipal.Permission.CANCEL_TURN));
    private static final ManagementPrincipal OPERATOR = new ManagementPrincipal("tenant", "app", OWNER.actor(),
            Set.of(ManagementPrincipal.Permission.READ_OPERATIONS));
    private static final String RELEASE = "sha256:" + "b".repeat(64);

    @TestFactory
    Stream<DynamicTest> originalBusinessReadsRemainAvailableWhileOrdinaryIsBlocked() {
        return businessReads().stream().map(read -> DynamicTest.dynamicTest(read.name(), () -> verifyBusinessRead(read)));
    }

    @TestFactory
    Stream<DynamicTest> originalManagementReadsRemainAvailableWhileOrdinaryIsBlocked() {
        return List.of(
                new ManagementRead("original management command", "/v1/management/commands/management-key",
                        ManagementEndpoint.Operation.COMMAND, "management-key", null),
                new ManagementRead("current release admission policy", "/v1/management/release-admission-policy",
                        ManagementEndpoint.Operation.CURRENT_POLICY, null, null),
                new ManagementRead("exact release execution eligibility",
                        "/v1/management/releases/" + RELEASE + "/execution-eligibility",
                        ManagementEndpoint.Operation.RELEASE_EXECUTION_ELIGIBILITY, null, RELEASE))
                .stream().map(read -> DynamicTest.dynamicTest(read.name(), () -> verifyManagementRead(read)));
    }

    @Test
    void blockedRecoveryObserversCannotConsumeCancellationOrOrdinaryWorkers() throws Exception {
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var observed = new ConcurrentLinkedQueue<SessionEndpoint.Request>();
        var cancellations = new AtomicInteger();
        var ordinaryCalls = new AtomicInteger();
        var authorityDenied = new AtomicBoolean();
        try (var fixture = new Fixture((principal, request, current) -> {
            if (request.operation() == SessionEndpoint.Operation.COMMAND) {
                observed.add(request);
                if (!current.test(SessionPrincipal.Permission.READ)) authorityDenied.set(true);
                entered.countDown();
                awaitRelease(release);
            } else if (request.operation() == SessionEndpoint.Operation.CANCEL_TURN) {
                cancellations.incrementAndGet();
                if (!current.test(SessionPrincipal.Permission.CANCEL_TURN)) authorityDenied.set(true);
            } else if (request.operation() == SessionEndpoint.Operation.CREATION_SCOPE) {
                ordinaryCalls.incrementAndGet();
                if (!current.test(SessionPrincipal.Permission.READ)) authorityDenied.set(true);
            } else {
                return new SessionEndpoint.Response(500, bytes());
            }
            return response();
        }, null, release)) {
            var first = fixture.businessGet("/v1/sessions/session/commands", "scope", "first-original", "owner");
            var second = fixture.businessGet("/v1/sessions/session/commands", "scope", "second-original", "owner");
            assertTrue(entered.await(3, TimeUnit.SECONDS), "Both recovery observation workers must enter independently");
            var cancel = fixture.cancel("cancel-during-observation");
            var ordinary = fixture.ordinary();
            assertEquals(200, completed(cancel).statusCode());
            assertEquals(200, completed(ordinary).statusCode());
            assertFalse(first.isDone());
            assertFalse(second.isDone());
            assertEquals(1, cancellations.get());
            assertEquals(1, ordinaryCalls.get());
            assertFalse(authorityDenied.get());
            assertEquals(Set.of("first-original", "second-original"),
                    observed.stream().map(request -> request.key().orElseThrow()).collect(java.util.stream.Collectors.toSet()));
            for (var request : observed) {
                assertEquals(Optional.of("scope"), request.scope());
                assertEquals(Optional.of("session"), request.sessionId());
                assertEquals(SessionEndpoint.Operation.COMMAND, request.operation());
            }
        }
    }

    @Test
    void blockedCancellationWorkersCannotConsumeOriginalReceiptOrPauseObservationWorkers() throws Exception {
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var observations = new ConcurrentLinkedQueue<SessionEndpoint.Request>();
        var authorityDenied = new AtomicBoolean();
        try (var fixture = new Fixture((principal, request, current) -> {
            if (request.operation() == SessionEndpoint.Operation.CANCEL_TURN) {
                if (!current.test(SessionPrincipal.Permission.CANCEL_TURN)) authorityDenied.set(true);
                entered.countDown();
                awaitRelease(release);
            } else {
                observations.add(request);
                if (!current.test(SessionPrincipal.Permission.READ)) authorityDenied.set(true);
            }
            return response();
        }, null, release)) {
            var first = fixture.cancel("first-cancel");
            var second = fixture.cancel("second-cancel");
            assertTrue(entered.await(3, TimeUnit.SECONDS), "Both mutation control workers must remain occupied");
            var receipt = fixture.businessGet("/v1/sessions/session/commands", "scope", "original-control", "owner");
            assertEquals(200, completed(receipt).statusCode());
            var pause = fixture.businessGet("/v1/sessions/session/turns/turn/pause", "scope", null, "owner");
            assertEquals(200, completed(pause).statusCode());
            assertFalse(first.isDone());
            assertFalse(second.isDone());
            assertFalse(authorityDenied.get());
            assertEquals(2, observations.size());
            for (var request : observations) {
                assertEquals(Optional.of("scope"), request.scope());
                assertEquals(Optional.of("session"), request.sessionId());
                if (request.operation() == SessionEndpoint.Operation.COMMAND) {
                    assertEquals(Optional.of("original-control"), request.key());
                    assertTrue(request.turnId().isEmpty());
                } else {
                    assertEquals(SessionEndpoint.Operation.PAUSE_STATE, request.operation());
                    assertEquals(Optional.of("turn"), request.turnId());
                    assertTrue(request.key().isEmpty());
                }
            }
        }
    }

    @Test
    void recoveryClassificationDoesNotBypassReadPermissionOrManagementAuthentication() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var businessRecoveryCalls = new AtomicInteger();
        var managementCalls = new AtomicInteger();
        try (var fixture = new Fixture((principal, request, current) -> {
            if (request.operation() == SessionEndpoint.Operation.CREATION_SCOPE) {
                entered.countDown();
                awaitRelease(release);
            } else {
                businessRecoveryCalls.incrementAndGet();
            }
            return response();
        }, (principal, request, current) -> {
            managementCalls.incrementAndGet();
            return managementResponse();
        }, release)) {
            var ordinary = fixture.ordinary();
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var forbidden = fixture.businessGet("/v1/sessions/session/turns/turn/pause", "scope", null, "no-read");
            assertEquals(403, completed(forbidden).statusCode());
            var unauthenticated = fixture.managementGet("/v1/management/commands/management-key", "owner");
            assertEquals(401, completed(unauthenticated).statusCode());
            assertEquals(0, businessRecoveryCalls.get());
            assertEquals(0, managementCalls.get());
            assertFalse(ordinary.isDone());
        }
    }

    @Test
    void unknownManagementReadsKeepFramingErrorsAheadOfRouteErrors() throws Exception {
        var authorityCalls = new AtomicInteger();
        try (var fixture = new Fixture((principal, request, current) -> {
            authorityCalls.incrementAndGet();
            return response();
        }, (principal, request, current) -> {
            authorityCalls.incrementAndGet();
            return managementResponse();
        }, new CountDownLatch(0))) {
            var withKey = fixture.send(HttpRequest.newBuilder(fixture.server.uri().resolve("/v1/management/unknown"))
                    .header("Authorization", "Bearer operator").header("Idempotency-Key", "original-management-key")
                    .timeout(Duration.ofSeconds(10)).GET().build());
            var keyResponse = completed(withKey);
            assertEquals(400, keyResponse.statusCode());
            assertTrue(keyResponse.body().matches("(?s).*\"code\"\\s*:\\s*\"INVALID_REQUEST\".*"), keyResponse.body());
            var withBody = fixture.send(HttpRequest.newBuilder(fixture.server.uri().resolve("/v1/management/unknown"))
                    .header("Authorization", "Bearer operator").header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(10)).method("GET", HttpRequest.BodyPublishers.ofString("{}")).build());
            var bodyResponse = completed(withBody);
            assertEquals(400, bodyResponse.statusCode());
            assertTrue(bodyResponse.body().matches("(?s).*\"code\"\\s*:\\s*\"INVALID_REQUEST\".*"), bodyResponse.body());
            assertEquals(0, authorityCalls.get());
        }
    }

    private static void verifyBusinessRead(BusinessRead expected) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var actual = new AtomicReference<SessionEndpoint.Request>();
        var actor = new AtomicReference<SessionPrincipal>();
        var freshRead = new AtomicBoolean();
        try (var fixture = new Fixture((principal, request, current) -> {
            if (request.operation() == SessionEndpoint.Operation.CREATION_SCOPE) {
                entered.countDown();
                awaitRelease(release);
            } else {
                actor.set(principal);
                actual.set(request);
                freshRead.set(current.test(SessionPrincipal.Permission.READ));
            }
            return response();
        }, null, release)) {
            var ordinary = fixture.ordinary();
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var observed = fixture.businessGet(expected.path(), expected.scope(), expected.key(), "owner");
            assertEquals(200, completed(observed).statusCode(), expected.name());
            assertFalse(ordinary.isDone(), "The recovery read must finish before ordinary work is released");
            assertSame(OWNER, actor.get());
            assertTrue(freshRead.get());
            var request = actual.get();
            assertNotNull(request);
            assertAll(
                    () -> assertEquals(expected.operation(), request.operation()),
                    () -> assertEquals(Optional.of(expected.scope()), request.scope()),
                    () -> assertEquals(Optional.ofNullable(expected.key()), request.key()),
                    () -> assertEquals(Optional.ofNullable(expected.session()), request.sessionId()),
                    () -> assertEquals(Optional.ofNullable(expected.turn()), request.turnId()),
                    () -> assertEquals(Optional.ofNullable(expected.interaction()), request.interactionId()),
                    () -> assertEquals(Optional.ofNullable(expected.contextCommand()), request.contextCommandId()),
                    () -> assertEquals(Optional.ofNullable(expected.childCommand()), request.childCommandId()),
                    () -> assertTrue(request.body().isEmpty()),
                    () -> assertTrue(request.query().isEmpty()),
                    () -> assertTrue(request.materialRef().isEmpty()),
                    () -> assertTrue(request.snapshotId().isEmpty()),
                    () -> assertTrue(request.pageId().isEmpty()));
        }
    }

    private static void verifyManagementRead(ManagementRead expected) throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var actual = new AtomicReference<ManagementEndpoint.Request>();
        var actor = new AtomicReference<ManagementPrincipal>();
        var freshRead = new AtomicBoolean();
        try (var fixture = new Fixture((principal, request, current) -> {
            entered.countDown();
            awaitRelease(release);
            return response();
        }, (principal, request, current) -> {
            actor.set(principal);
            actual.set(request);
            freshRead.set(current.test(ManagementPrincipal.Permission.READ_OPERATIONS));
            return managementResponse();
        }, release)) {
            var ordinary = fixture.ordinary();
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            var observed = fixture.managementGet(expected.path(), "operator");
            assertEquals(200, completed(observed).statusCode(), expected.name());
            assertFalse(ordinary.isDone(), "Management recovery must finish before ordinary work is released");
            assertSame(OPERATOR, actor.get());
            assertTrue(freshRead.get());
            var request = actual.get();
            assertNotNull(request);
            assertAll(
                    () -> assertEquals(expected.operation(), request.operation()),
                    () -> assertEquals(Optional.ofNullable(expected.key()), request.key()),
                    () -> assertEquals(Optional.ofNullable(expected.releaseRef()), request.releaseRef()),
                    () -> assertTrue(request.body().isEmpty()));
        }
    }

    private static List<BusinessRead> businessReads() {
        return List.of(
                new BusinessRead("original Session command", "/v1/sessions/session/commands",
                        SessionEndpoint.Operation.COMMAND, "scope", "original-command", "session", null, null, null, null),
                new BusinessRead("original creation command", "/v1/session-creations/commands",
                        SessionEndpoint.Operation.CREATION_COMMAND, "parent-scope", "original-create", null, null, null, null, null),
                new BusinessRead("exact Turn pause state", "/v1/sessions/session/turns/turn/pause",
                        SessionEndpoint.Operation.PAUSE_STATE, "scope", null, "session", "turn", null, null, null),
                new BusinessRead("exact Turn state", "/v1/sessions/session/turns/turn",
                        SessionEndpoint.Operation.TURN, "scope", null, "session", "turn", null, null, null),
                new BusinessRead("exact interaction state", "/v1/sessions/session/turns/turn/interactions/interaction",
                        SessionEndpoint.Operation.INTERACTION, "scope", null, "session", "turn", "interaction", null, null),
                new BusinessRead("original Context preparation", "/v1/sessions/session/context/work/preparation",
                        SessionEndpoint.Operation.CONTEXT_WORK, "scope", null, "session", null, null, "preparation", null),
                new BusinessRead("original Child work", "/v1/sessions/session/child-work/child",
                        SessionEndpoint.Operation.CHILD_WORK, "scope", null, "session", null, null, null, "child"));
    }

    private record BusinessRead(String name, String path, SessionEndpoint.Operation operation,
            String scope, String key, String session, String turn, String interaction, String contextCommand, String childCommand) {}

    private record ManagementRead(String name, String path, ManagementEndpoint.Operation operation,
            String key, String releaseRef) {}

    private static HttpResponse<String> completed(CompletableFuture<HttpResponse<String>> response) throws Exception {
        return response.get(3, TimeUnit.SECONDS);
    }

    private static byte[] bytes() {
        return "{}".getBytes(StandardCharsets.UTF_8);
    }

    private static SessionEndpoint.Response response() {
        return new SessionEndpoint.Response(200, bytes());
    }

    private static ManagementEndpoint.Response managementResponse() {
        return new ManagementEndpoint.Response(200, bytes());
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            if (!release.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Fixture release was not observed");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Fixture authority was interrupted", interrupted);
        }
    }

    /** Releases every authority wait and awaits every offered request, including after an assertion fails. */
    private static final class Fixture implements AutoCloseable {
        private final SessionHttpServer server;
        private final CountDownLatch release;
        private final List<CompletableFuture<HttpResponse<String>>> pending = new ArrayList<>();

        private Fixture(SessionEndpoint business, ManagementEndpoint management, CountDownLatch release) throws Exception {
            this.release = release;
            server = new SessionHttpServer(business,
                    token -> token.equals("owner") ? Optional.of(OWNER)
                            : token.equals("no-read") ? Optional.of(NO_READ) : Optional.empty(),
                    management, management == null ? null
                            : token -> token.equals("operator") ? Optional.of(OPERATOR) : Optional.empty(),
                    new InetSocketAddress("127.0.0.1", 0), 1, 1);
        }

        private CompletableFuture<HttpResponse<String>> ordinary() {
            return businessGet("/v1/session-scope", null, null, "owner");
        }

        private CompletableFuture<HttpResponse<String>> businessGet(String path, String scope, String key, String token) {
            var request = HttpRequest.newBuilder(server.uri().resolve(path))
                    .header("Authorization", "Bearer " + token).timeout(Duration.ofSeconds(10));
            if (scope != null) request.header("CFA-Command-Scope", scope);
            if (key != null) request.header("Idempotency-Key", key);
            return send(request.GET().build());
        }

        private CompletableFuture<HttpResponse<String>> managementGet(String path, String token) {
            return send(HttpRequest.newBuilder(server.uri().resolve(path))
                    .header("Authorization", "Bearer " + token).timeout(Duration.ofSeconds(10)).GET().build());
        }

        private CompletableFuture<HttpResponse<String>> cancel(String key) {
            return send(HttpRequest.newBuilder(server.uri().resolve("/v1/sessions/session/turns/turn/cancel"))
                    .header("Authorization", "Bearer owner").header("CFA-Command-Scope", "scope")
                    .header("Idempotency-Key", key).header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.ofString("{}")).build());
        }

        private CompletableFuture<HttpResponse<String>> send(HttpRequest request) {
            var response = CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofString());
            pending.add(response);
            return response;
        }

        @Override public void close() throws Exception {
            release.countDown();
            try {
                CompletableFuture.allOf(pending.toArray(CompletableFuture<?>[]::new)).get(10, TimeUnit.SECONDS);
            } finally {
                server.close();
            }
        }
    }
}
