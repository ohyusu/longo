package io.github.ohyusu.longo.durable.conformance;

import tools.jackson.core.json.JsonFactory;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.protocol.decode.ObservationReader;
import io.github.ohyusu.longo.service.ManagedServiceMain;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.concurrent.Future;
import javax.tools.ToolProvider;
import org.flywaydb.core.Flyway;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.ActorKind;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CancelTurn;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CreateRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.CreateSession;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.RequestedLimits;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.Submit;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.SubmitRequest;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.UserInput;
import io.github.ohyusu.longo.client.SessionClient;
import io.github.ohyusu.longo.client.SessionClientException;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.postgresql.ds.PGSimpleDataSource;
import tools.jackson.databind.json.JsonMapper;

/**
 * Independent HTTP consumer, two real execution databases and killable service JVMs.
 */
@EnabledIfEnvironmentVariable(named = "LONGO_MANAGED_TEST_URL_A", matches = ".+")
@Execution(ExecutionMode.SAME_THREAD)
@TestInstance(TestInstance.Lifecycle.PER_METHOD)
class ManagedV1ConsumerConformanceTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final String ownerSeed = key();
    private final IntentActor actor =
            new IntentActor("managed-test-issuer", "managed-test-user-" + ownerSeed, ActorKind.HUMAN);
    static DataSource databaseA;
    static DataSource databaseB;
    @TempDir
    Path temporary;

    @BeforeAll
    static void initializeIndependentDatabases() throws Exception {
        databaseA = database("LONGO_MANAGED_TEST_URL_A");
        databaseB = database("LONGO_MANAGED_TEST_URL_B");
        assertThat(System.getenv("LONGO_MANAGED_TEST_URL_A")).isNotEqualTo(System.getenv("LONGO_MANAGED_TEST_URL_B"));
        DurablePostgresFixture.migrate(databaseA);
        DurablePostgresFixture.migrate(databaseB);
        migrateSessions(databaseA);
        migrateSessions(databaseB);
        ManagedV1Fixture.seed(databaseA, "A");
        ManagedV1Fixture.seed(databaseB, "B");
    }

    @Test
    void typedClientCompilesWithOnlyApiProtocolAndClientAndResumesDetachedWorkAfterJvmRestart() throws Exception {
        Path classes = Files.createDirectories(temporary.resolve("independent-client"));
        Path source = classes.resolve("IndependentManagedClientProbe.java");
        try (var input = getClass().getResourceAsStream("/managed-client/IndependentManagedClientProbe.java")) {
            assertThat(input).isNotNull();
            Files.copy(input, source);
        }
        String consumerClasspath = String.join(File.pathSeparator,
                List.of(codeLocation(CommandReceipt.class),
                        codeLocation(ObservationReader.class),
                        codeLocation(AgentClient.class)));
        var compiler = ToolProvider.getSystemJavaCompiler();
        assertThat(compiler).isNotNull();
        var diagnostics = new ByteArrayOutputStream();
        assertThat(compiler.run(null, diagnostics, diagnostics, "--release", "21", "-classpath", consumerClasspath, "-d",
                classes.toString(), source.toString()))
            .withFailMessage("Independent API/client consumer compile failed: %s",
                    diagnostics.toString(StandardCharsets.UTF_8))
            .isZero();
        // Protocol declares jackson-core as its sole runtime library. It is unnecessary
        // for compiling this consumer's public API calls, but required to decode bytes.
        String runtimeClasspath =
                consumerClasspath + File.pathSeparator + codeLocation(JsonFactory.class);
        Path state = temporary.resolve("client-state.properties");
        long modelsBefore = calls(databaseA, "MODEL"), toolsBefore = calls(databaseA, "TOOL");
        try (Child child = launch(false, true)) {
            runTypedProbe(classes, runtimeClasspath, child.uri, "enqueue", state);
            assertThat(calls(databaseA, "MODEL")).isEqualTo(modelsBefore);
            assertThat(calls(databaseA, "TOOL")).isEqualTo(toolsBefore);
            child.kill();
        }
        try (Child restarted = launch(true, true)) {
            runTypedProbe(classes, runtimeClasspath, restarted.uri, "consume", state);
        }
        assertThat(calls(databaseA, "MODEL") - modelsBefore).isEqualTo(4);
        assertThat(calls(databaseA, "TOOL") - toolsBefore).isEqualTo(2);
        assertBusinessRows(databaseA, "A");
    }

    private static String codeLocation(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    private void runTypedProbe(Path classes, String classpath, URI endpoint, String mode, Path state) throws Exception {
        Path log = Files.createDirectories(temporary.resolve("typed-client-" + mode)).resolve("consumer.log");
        ProcessBuilder consumerProcess = new ProcessBuilder(Path
                    .of(System.getProperty("java.home"), "bin", "java")
                    .toString(), "-cp", classes + File.pathSeparator + classpath,
                "IndependentManagedClientProbe", endpoint.toString(), ownerSeed, mode, state.toString())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile());
        // The external HTTP consumer has no reason to receive fixture database credentials.
        consumerProcess
            .environment()
            .keySet()
            .removeIf(name -> name.startsWith("LONGO_") || name.startsWith("PG"));
        Process consumer = consumerProcess.start();
        Throwable failure = null;
        try {
            assertThat(consumer.waitFor(45, TimeUnit.SECONDS)).as("bounded independent client process").isTrue();
            assertThat(consumer.exitValue())
                .withFailMessage("Independent typed consumer failed: %s", Files.readString(log))
                .isZero();
            assertThat(Files.readString(log)).contains(
                    "TYPED_CLIENT_" + mode.toUpperCase(Locale.ROOT) + "_PASSED");
        } catch (Exception | Error primary) {
            failure = primary;
            throw primary;
        } finally {
            Throwable cleanupFailure = null;
            try {
                forceStop(consumer, 5);
            } catch (Exception | Error cleanup) {
                cleanupFailure = cleanup;
            }
            try {
                System.out.println("MANAGED_TYPED_CLIENT_SANITIZED_LOG " + retainLog(log));
            } catch (Exception | Error cleanup) {
                if (cleanupFailure == null) cleanupFailure = cleanup;
                else if (cleanup != cleanupFailure) cleanupFailure.addSuppressed(cleanup);
            }
            if (failure != null) {
                if (cleanupFailure != null && cleanupFailure != failure) failure.addSuppressed(cleanupFailure);
            } else if (cleanupFailure instanceof Exception exception) {
                throw exception;
            } else if (cleanupFailure instanceof Error error) {
                throw error;
            }
        }
    }

    @Test
    void namedMainLoadsTheTrustedBootstrapServesRealWorkAndClosesOwnedResourcesOnce() throws Exception {
        Path directory = Files.createDirectory(temporary.resolve(key()));
        Path cleanup = directory.resolve("cleanup.log");
        long before = calls(databaseA);
        try (Child child = launchNamedMain(directory, cleanup)) {
            SessionClient client = child.client("token-a");
            SessionRef session = session(client.command(key(), create(client, Optional.empty())));
            TurnRef turn = turn(client.command(key(), submit(session, "named-main-" + key())));
            assertMessage(client, turn, "A:first:1200");
            assertThat(Files.exists(cleanup)).isFalse();
            assertThat(calls(databaseA) - before).isEqualTo(3);
        }
        assertThat(Files.readAllLines(cleanup, StandardCharsets.UTF_8)).containsExactly("CLOSED");
        assertBusinessRows(databaseA, "A");
    }

    @Test
    void childJvmExecutesTwoReadToolTurnsWithTheCommittedFirstTurnInSecondContext() throws Exception {
        long before = calls(databaseA);
        long modelsBefore = calls(databaseA, "MODEL");
        long toolsBefore = calls(databaseA, "TOOL");
        try (Child child = launch(true, true)) {
            SessionClient client = child.client("token-a");
            SessionRef session = session(client.command(key(), create(client, Optional.empty())));
            TurnRef first = turn(client.command(key(), submit(session, "first-" + key())));
            assertMessage(client, first, "A:first:1200");
            String secondInput = "second-" + key();
            TurnRef second = turn(client.command(key(), submit(session, secondInput)));
            assertMessage(client, second, "A:second:3400");
            assertThat(calls(databaseA) - before).isEqualTo(6);
            assertThat(calls(databaseA, "MODEL") - modelsBefore).isEqualTo(4);
            assertThat(calls(databaseA, "TOOL") - toolsBefore).isEqualTo(2);
            assertThat(userCounts(databaseA, secondInput)).containsExactly(2, 2);
            assertBusinessRows(databaseA, "A");
        }
    }

    @Test
    void concurrentSameKeyReturnsOneOriginalReceiptAndChangedIntentCannotExecute() throws Exception {
        long before = calls(databaseA);
        try (Child child = launch(true, true)) {
            SessionClient client = child.client("token-a");
            SessionRef session = session(client.command(key(), create(client, Optional.empty())));
            String originalKey = key();
            Submit original = submit(session, "raced-" + key());
            CountDownLatch start = new CountDownLatch(1);
            var executor = Executors.newFixedThreadPool(8);
            List<Future<CommandReceipt>> results = new ArrayList<>();
            try {
                for (int i = 0; i < 8; i++) {
                    results.add(executor.submit(() -> {
                        start.await();
                        return child.client("token-a").command(originalKey, original);
                    }));
                }
                start.countDown();
                CommandReceipt receipt = results.get(0).get(20, TimeUnit.SECONDS);
                for (var result : results) {
                    assertThat(result.get(20, TimeUnit.SECONDS)).isEqualTo(receipt);
                }
                assertThat(lookup(client.command(session, originalKey))).isEqualTo(receipt);
                SessionClientException conflict =
                        assertThrows(SessionClientException.class, () -> client.command(originalKey,
                        submit(session, "changed")));
                assertThat(conflict.status()).isEqualTo(409);
                assertThat(conflict.errorDeclaration().orElseThrow().error().code()).isEqualTo("COMMAND_CONFLICT");
                assertMessage(client, turn(receipt), "A:first:1200");
                assertThat(calls(databaseA) - before).isEqualTo(3);
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void responseLossThenForcedJvmDeathRetainsReceiptAndExecutesQueuedTurnOnceAfterRestart() throws Exception {
        long before = calls(databaseA);
        CommandReceipt accepted;
        SessionRef session;
        String originalKey = key();
        try (Child stoppedWorkers = launch(false, true)) {
            SessionClient direct = stoppedWorkers.client("token-a");
            session = session(direct.command(key(), create(direct, Optional.empty())));
            Submit intent = submit(session, "lost-" + key());
            try (DropAcceptedResponse proxy = new DropAcceptedResponse(stoppedWorkers.uri)) {
                SessionClient behindProxy =
                        new SessionClient(proxy.uri(), () -> "token-a", actor, Duration.ofSeconds(5));
                SessionClientException lost =
                        assertThrows(SessionClientException.class, () -> behindProxy.command(originalKey, intent));
                assertThat(lost.reason()).isEqualTo(SessionClientException.Reason.TRANSPORT);
                accepted = proxy.upstream.get(10, TimeUnit.SECONDS);
                assertThat(lookup(direct.command(session, originalKey))).isEqualTo(accepted);
                assertThat(calls(databaseA)).isEqualTo(before);
                stoppedWorkers.kill();
            }
        }
        try (Child restarted = launch(true, true)) {
            SessionClient client = restarted.client("token-a");
            assertThat(lookup(client.command(session, originalKey))).isEqualTo(accepted);
            assertMessage(client, turn(accepted), "A:first:1200");
            assertThat(calls(databaseA) - before).isEqualTo(3);
        }
    }

    @Test
    void independentDomainsDoNotDiscloseEachOthersObjectsAndRotatingCredentialPreservesOwnership() throws Exception {
        try (Child child = launch(true, true)) {
            SessionClient a = child.client("token-a");
            SessionClient b = child.client("token-b");
            String originalKey = key();
            CreateSession original = create(a, Optional.empty());
            CommandReceipt created = a.command(originalKey, original);
            SessionRef sessionA = session(created);
            SessionRef sessionB = session(b.command(key(), create(b, Optional.empty())));
            CommandReceipt firstSubmit = a.command(key(), submit(sessionA, "isolation-a-" + key()));
            TurnRef turnA = turn(firstSubmit);
            TurnRef turnB = turn(b.command(key(), submit(sessionB, "isolation-b-" + key())));
            String publicMaterial = assertMessage(a, turnA, "A:first:1200");
            assertMessage(b, turnB, "B:first:1200");
            assertUndisclosed(() -> b.turn(turnA));
            assertUndisclosed(() -> b.material(sessionA.scope(), publicMaterial));
            assertUndisclosed(() -> b.command(sessionA, originalKey));
            HttpResponse<byte[]> snapshot =
                    get(child.uri, "token-a", sessionA.scope(), "/v1/sessions/" + sessionA.sessionId());
            assertThat(snapshot.statusCode()).isEqualTo(200);
            Map<String, Object> manifest = JSON.readValue(snapshot.body(), Map.class);
            String snapshotRef = (String) manifest.get("snapshotRef");
            String cursor = (String) manifest.get("tailCursor");
            Map<String, byte[]> originalPages = new LinkedHashMap<>();
            Map<String, String> pageRefs = new LinkedHashMap<>();
            for (String collection : List.of("commands", "turns", "interactions")) {
                String pageRef = (String) at(manifest, "collections", collection, "firstPageRef");
                pageRefs.put(collection, pageRef);
                RawJsonDocument rawPage = a.snapshotPage(sessionA, snapshotRef, pageRef);
                originalPages.put(collection, rawPage.bytes());
                Map<String, Object> page = map(rawPage);
                assertThat(page.get("snapshotRef")).isEqualTo(snapshotRef);
                assertThat(page.get("collection")).isEqualTo(collection);
                assertThat(page.get("readCut")).isEqualTo(manifest.get("readCut"));
                assertThat(page).doesNotContainKey("nextPageRef");
                List<?> items = (List<?>) page.get("items");
                assertThat(items.size()).isEqualTo(collection.equals("interactions") ? 0 : 1);
                assertThat(at(manifest, "collections", collection, "count")).isEqualTo(Integer.toString(items.size()));
                if (collection.equals("commands")) {
                    assertThat(CommandReceiptReader.read(JSON.writeValueAsBytes(((Map<?, ?>) items.get(0))
                        .get("receipt"))))
                        .isEqualTo(firstSubmit);
                } else if (collection.equals("turns")) {
                    assertThat(at(mapObject(items.get(0)), "turnRef", "turnId")).isEqualTo(turnA.turnId());
                }
            }
            CommandReceipt newSubmit = a.command(key(), submit(sessionA, "after-snapshot-" + key()));
            TurnRef newTurn = turn(newSubmit);
            assertMessage(a, newTurn, "A:second:3400");
            for (String collection : pageRefs.keySet()) {
                assertThat(a.snapshotPage(sessionA, snapshotRef, pageRefs.get(collection)).bytes())
                    .isEqualTo(originalPages.get(collection));
            }
            Map<String, Object> events = map(a.events(sessionA, cursor));
            List<?> newEvents = (List<?>) events.get("events");
            assertThat(newEvents).isNotEmpty();
            long originalRevision = Long.parseLong((String) at(manifest, "readCut", "revision"));
            long previous = originalRevision;
            boolean observedSubmit = false;
            boolean observedTurn = false;
            for (Object item : newEvents) {
                Map<String, Object> event = mapObject(item);
                long sequence = Long.parseLong((String) event.get("sequence"));
                assertThat(sequence).isGreaterThan(previous);
                previous = sequence;
                assertThat(Long.parseLong((String) event.get("revision"))).isGreaterThan(originalRevision);
                Map<String, Object> subject = mapObject(event.get("subject"));
                if ("COMMAND".equals(subject.get("type"))) {
                    observedSubmit |= "COMMAND_ADMITTED".equals(event.get("kind"))
                            && newSubmit.commandRef().commandId().equals(at(subject, "commandRef", "commandId"))
                            && newSubmit.commandRef().scope().equals(at(subject, "commandRef", "scope"));
                } else if ("TURN".equals(subject.get("type"))) {
                    observedTurn |= "TURN_OBSERVED".equals(event.get("kind"))
                            && newTurn.turnId().equals(at(subject, "turnRef", "turnId"))
                            && sessionA.scope().equals(at(subject, "turnRef", "sessionRef", "scope"))
                            && sessionA.sessionId().equals(at(subject, "turnRef", "sessionRef", "sessionId"));
                }
            }
            assertThat(observedSubmit).as("new accepted command appears in actual committed events").isTrue();
            assertThat(observedTurn).as("new bound/completed Turn appears in actual committed events").isTrue();
            assertThat(at(events, "coverage", "kind")).isEqualTo("COMPLETE_VISIBLE_PREFIX");
            long covered = Long.parseLong((String) at(events, "coverage", "throughSequence"));
            assertThat(covered)
                .isGreaterThanOrEqualTo(previous)
                .isLessThanOrEqualTo(Long.parseLong((String) at(events, "readCut", "revision")));
            String nextCursor = (String) events.get("nextCursor");
            assertThat(nextCursor).isNotEqualTo(cursor);
            Map<String, Object> afterTail = map(a.events(sessionA, nextCursor));
            assertThat((List<?>) afterTail.get("events")).isEmpty();
            assertThat(afterTail.get("nextCursor")).isEqualTo(nextCursor);
            String tampered = cursor.substring(0, cursor.length() - 1) + (cursor.endsWith("0") ? "1" : "0");
            SessionClientException invalidCursor =
                    assertThrows(SessionClientException.class, () -> a.events(sessionA, tampered));
            assertThat(invalidCursor.status()).isEqualTo(400);
            assertThat(invalidCursor.errorDeclaration().orElseThrow().error().code()).isEqualTo("INVALID_CURSOR");
            String query = "?cursor=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8);
            HttpResponse<byte[]> wrongDomainCursor =
                    get(child.uri, "token-b", sessionB.scope(),
                            "/v1/sessions/" + sessionB.sessionId() + "/events" + query);
            assertThat(wrongDomainCursor.statusCode()).isIn(403, 404, 410);
            assertThat(JSON.readValue(wrongDomainCursor.body(), Map.class).get("reply")).isEqualTo("error");
            child.rotateA();
            SessionClient rotated = child.client("token-a-rotated");
            assertThat(rotated.command(originalKey, original)).isEqualTo(created);
            assertThat(lookup(rotated.creationCommand(original.parentScope(), originalKey))).isEqualTo(created);
            assertMessage(rotated, turnA, "A:first:1200");
            SessionClientException revoked = assertThrows(SessionClientException.class, a::creationScope);
            assertThat(revoked.status()).isEqualTo(401);
            assertBusinessRows(databaseA, "A");
            assertBusinessRows(databaseB, "B");
        }
    }

    @Test
    void queuedCancellationAndRejectedDeadlineOrCanonicalInputDoNotDispatchOrConsumeTurnSlots() throws Exception {
        long before = calls(databaseA);
        int exactBytes = "{\"content\":[{\"text\":\"界\",\"type\":\"text\"}]}".getBytes(StandardCharsets.UTF_8).length;
        SessionRef session;
        List<CommandReceipt> submissions = new ArrayList<>();
        List<CommandReceipt> cancellations = new ArrayList<>();
        List<String> submitKeys = new ArrayList<>();
        List<String> cancelKeys = new ArrayList<>();
        try (Child child = launch(false, true)) {
            SessionClient client = child.client("token-a");
            RequestedLimits limits =
                    new RequestedLimits(OptionalLong.of(2), OptionalLong.of(1), OptionalLong.of(exactBytes));
            session = session(client.command(key(), create(client, Optional.of(limits))));
            Submit expired = new Submit(session, actor,
                    new SubmitRequest(input("界"), Optional.empty(), OptionalLong.empty(),
                            Optional.of(Instant.parse("2020-01-01T00:00:00Z"))), Optional.empty());
            assertRejectedWithoutReceipt(client, session, key(), expired, 409, "PRECONDITION_FAILED");
            assertRejectedWithoutReceipt(client, session, key(), submit(session, "界界"), 429, "COMMAND_CAPACITY");
            for (int i = 0; i < 2; i++) {
                String submitKey = key();
                CommandReceipt submitted = client.command(submitKey, submit(session, "界"));
                // The first Run retains the formal active slot until real CF workers finish its stop.
                // Consequently the second Turn cannot bind and exercises the actual before-bind path.
                String originalRun = i == 0 ? awaitBound(client, turn(submitted)) : null;
                if (i == 1) {
                    Map<String, Object> queued = map(client.turn(turn(submitted)));
                    assertThat(at(queued, "turn", "binding", "kind")).isEqualTo("UNBOUND");
                    assertThat(at(queued, "turn", "progress", "state")).isEqualTo("QUEUED");
                }
                String cancelKey = key();
                CommandReceipt cancellation =
                        client.command(cancelKey, new CancelTurn(turn(submitted), actor, Optional.empty()));
                assertThat(lookup(client.command(session, submitKey))).isEqualTo(submitted);
                Map<String, Object> control = awaitApplied(client, session, cancelKey, cancellation);
                assertThat(at(control, "commandView", "control", "application", "state")).isEqualTo("APPLIED");
                if (originalRun != null) {
                    assertThat(at(control, "commandView", "control", "application", "basis")).isEqualTo(
                            "CONTROL_AUTHORITY_ACK");
                    assertBoundCancellationEvidence(databaseA, cancellation, turn(submitted), originalRun);
                } else {
                    assertThat(at(control, "commandView", "control", "application", "basis")).isEqualTo(
                            "SESSION_ATOMIC");
                    assertQueuedCancellationEvidence(databaseA, cancellation, turn(submitted));
                }
                submissions.add(submitted);
                cancellations.add(cancellation);
                submitKeys.add(submitKey);
                cancelKeys.add(cancelKey);
            }
            assertThat(calls(databaseA)).isEqualTo(before);
        }
        try (Child restarted = launch(true, true)) {
            SessionClient client = restarted.client("token-a");
            for (int i = 0; i < submissions.size(); i++) {
                assertThat(lookup(client.command(session, submitKeys.get(i)))).isEqualTo(submissions.get(i));
                assertThat(lookup(client.command(session, cancelKeys.get(i)))).isEqualTo(cancellations.get(i));
                assertThat(
                        at(awaitTerminal(client, turn(submissions.get(i))), "turn", "progress", "termination", "reason"))
                    .isEqualTo("CANCELLED");
            }
            assertThat(calls(databaseA)).isEqualTo(before);
            try (var connection = databaseA.getConnection();
                    var query = connection.prepareStatement(
                            "SELECT accepted_turn_count,retained_input_bytes FROM cfa_durable_session_head WHERE "
                            + "command_scope_ref=? AND session_id=?")) {
                query.setString(1, session.scope());
                query.setString(2, session.sessionId());
                try (var rows = query.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isEqualTo(2);
                    assertThat(rows.getLong(2)).isEqualTo(2L * exactBytes);
                }
            }
        }
    }

    @Test
    void missingHistoricalDeploymentKeepsOriginalCreateReceiptButRejectsNewCreateBeforeAdmission() throws Exception {
        long before = calls(databaseA);
        CommandReceipt originalReceipt;
        CreateSession original;
        String originalKey = key();
        try (Child child = launch(false, true)) {
            SessionClient client = child.client("token-a");
            original = create(client, Optional.empty());
            originalReceipt = client.command(originalKey, original);
        }
        List<Long> beforeRestart = admissionCounts(databaseA);
        try (Child restarted = launch(false, false)) {
            SessionClient client = restarted.client("token-a");
            assertThat(client.command(originalKey, original)).isEqualTo(originalReceipt);
            assertThat(lookup(client.creationCommand(original.parentScope(), originalKey))).isEqualTo(originalReceipt);
            String newKey = key();
            SessionClientException unavailable =
                    assertThrows(SessionClientException.class, () -> client.command(newKey, original));
            assertThat(unavailable.status()).isEqualTo(422);
            ErrorInfo error = unavailable.errorDeclaration().orElseThrow().error();
            assertThat(error.code()).isEqualTo("MATERIAL_UNAVAILABLE");
            assertThat(error.phase()).isEqualTo(ErrorInfo.Phase.ADMIT);
            assertThat(error.admissionKnowledge()).isEqualTo(ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT);
            assertThat(at(map(client.creationCommand(original.parentScope(), newKey)), "status")).isEqualTo(
                    "ABSENT_AT_READ");
            assertThat(calls(databaseA)).isEqualTo(before);
            assertThat(admissionCounts(databaseA)).isEqualTo(beforeRestart);
        }
    }

    private CreateSession create(SessionClient client, Optional<RequestedLimits> limits) throws Exception {
        String scope = (String) at(map(client.creationScope()), "scope");
        return new CreateSession(scope, actor, new CreateRequest(Optional.empty(), Optional.empty(), limits),
                Optional.empty());
    }

    private static UserInput input(String text) {
        return new UserInput(List.of(MessageContent.text(text)), Optional.empty());
    }

    private Submit submit(SessionRef session, String text) {
        return new Submit(session, actor,
                new SubmitRequest(input(text), Optional.empty(), OptionalLong.empty(), Optional.empty()),
                Optional.empty());
    }

    private static SessionRef session(CommandReceipt receipt) {
        return ((CommandReceipt.SessionCreated) receipt.result()).sessionRef();
    }

    private static TurnRef turn(CommandReceipt receipt) {
        return ((CommandReceipt.TurnAccepted) receipt.result()).turnRef();
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    private static HttpResponse<byte[]> get(URI server, String token, String scope, String path) throws Exception {
        return HttpClient
            .newHttpClient()
            .send(HttpRequest
                        .newBuilder(server.resolve(path))
                        .timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer " + token)
                        .header("CFA-Command-Scope", scope)
                        .GET()
                        .build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static String assertMessage(SessionClient client, TurnRef turn, String expected) throws Exception {
        Map<String, Object> response = awaitTerminal(client, turn);
        assertThat(at(response, "turn", "progress", "termination", "reason")).isEqualTo("COMPLETED");
        assertThat(mapObject(at(response, "turn")).keySet())
            .containsExactlyInAnyOrder("turnRef", "submitCommandRef", "revision", "acceptedAt", "binding", "progress",
                    "outputs", "effects", "verification", "delivery");
        Map<String, Object> outputs =
                map(client.outputs(turn, (String) at(response, "turn", "outputs", "collectionRef")));
        List<?> items = (List<?>) outputs.get("items");
        String found = null;
        for (Object item : items) {
            Map<?, ?> output = (Map<?, ?>) item;
            if (!"MESSAGE".equals(output.get("kind"))) {
                continue;
            }
            String reference = (String) output.get("contentRef");
            byte[] bytes = client.material(turn.sessionRef().scope(), reference);
            assertThat(bytes.length).isEqualTo(Integer.parseInt((String) output.get("byteLength")));
            assertThat("sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))
                .isEqualTo(reference);
            Map<String, Object> material = JSON.readValue(bytes, Map.class);
            assertThat(material.get("schema")).isEqualTo("compileflow-agent.message-payload/v1");
            List<?> content = (List<?>) material.get("content");
            if (content.size() == 1 && expected.equals(((Map<?, ?>) content.get(0)).get("text"))) {
                found = reference;
            }
        }
        assertThat(found).as("actual final SQL result exposed by authorized public Message material").isNotNull();
        return found;
    }

    private static Map<String, Object> awaitTerminal(SessionClient client, TurnRef turn) throws Exception {
        long expires = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        do {
            Map<String, Object> response;
            try {
                response = map(client.turn(turn));
            } catch (SessionClientException failure) {
                String declaration =
                        failure
                    .errorDeclaration()
                    .map(value -> {
                        ErrorInfo error = value.error();
                        return ", code=" + safeCode(error.code()) + ", phase=" + error.phase() + ", admissionKnowledge="
                                + error.admissionKnowledge();
                    })
                    .orElse(", errorDeclaration=unavailable");
                throw new AssertionError("Actual Turn observation failed: reason=" + failure.reason() + ", status="
                        + failure.status() + declaration, failure);
            }
            if ("TERMINAL".equals(at(response, "turn", "progress", "state"))) {
                return response;
            }
            Thread.sleep(25);
        } while (System.nanoTime() < expires);
        throw new AssertionError("Actual service Turn did not become terminal within 30 seconds");
    }

    private static String safeCode(String code) {
        if (code.length() <= 96 && code.matches("[A-Z][A-Z0-9_]*")) {
            return code;
        }
        return "UNRECOGNIZED_CODE_REDACTED";
    }

    private static Map<String, Object> awaitApplied(SessionClient client, SessionRef session, String key,
            CommandReceipt original) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        do {
            Map<String, Object> observation = map(client.command(session, key));
            assertThat(lookup(observation)).isEqualTo(original);
            Object state = at(observation, "commandView", "control", "application", "state");
            if ("APPLIED".equals(state)) {
                return observation;
            }
            assertThat(state).isIn("PENDING", "UNKNOWN");
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Original control command did not acquire explicit APPLIED evidence within 30 seconds");
    }

    private static String awaitBound(SessionClient client, TurnRef turn) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        do {
            Map<String, Object> view = map(client.turn(turn));
            if ("BOUND".equals(at(view, "turn", "binding", "kind"))) {
                assertThat(at(view, "turn", "binding", "executionRef", "kind")).isEqualTo("CF_DURABLE");
                return (String) at(view, "turn", "binding", "executionRef", "runId");
            }
            assertThat(at(view, "turn", "progress", "state")).isEqualTo("QUEUED");
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Original Turn did not become BOUND before the cancellation test deadline");
    }

    private static void assertBoundCancellationEvidence(DataSource database, CommandReceipt cancellation, TurnRef target,
            String originalRun) throws Exception {
        try (var connection = database.getConnection();
                var query = connection.prepareStatement(
                        "SELECT c.delivery_seq,c.ack_basis,c.delivery_run_id,t.run_id,c.target_turn_id "
                        + "FROM cfa_durable_command c JOIN cfa_durable_submission t "
                        + "ON t.scope_id=c.scope_id AND t.session_id=c.owner_session_id AND t.turn_id=c.target_turn_id "
                        + "WHERE c.scope_ref=? AND c.command_id=?")) {
            query.setString(1, cancellation.commandRef().scope());
            query.setString(2, cancellation.commandRef().commandId());
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isGreaterThanOrEqualTo(1);
                assertThat(rows.getString(2)).isEqualTo("CANCEL_CALL_ACK");
                assertThat(rows.getString(3)).isEqualTo(originalRun);
                assertThat(rows.getString(4)).isEqualTo(originalRun);
                assertThat(rows.getString(5)).isEqualTo(target.turnId());
                assertThat(rows.next()).isFalse();
            }
        }
    }

    private static void assertQueuedCancellationEvidence(DataSource database, CommandReceipt cancellation,
            TurnRef target) throws Exception {
        try (var connection = database.getConnection();
                var query = connection.prepareStatement(
                        "SELECT c.delivery_seq,c.ack_basis,c.delivery_run_id,t.run_id FROM cfa_durable_command c "
                        + "JOIN cfa_durable_submission t ON t.scope_id=c.scope_id AND t.session_id=c.owner_session_id "
                        + "AND t.turn_id=c.target_turn_id WHERE c.scope_ref=? AND c.command_id=? AND t.turn_id=?")) {
            query.setString(1, cancellation.commandRef().scope());
            query.setString(2, cancellation.commandRef().commandId());
            query.setString(3, target.turnId());
            try (var rows = query.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getLong(1)).isZero();
                assertThat(rows.getString(2)).isEqualTo("SESSION_ATOMIC");
                assertThat(rows.getObject(3)).isNull();
                assertThat(rows.getObject(4)).isNull();
                assertThat(rows.next()).isFalse();
            }
        }
    }

    private static void assertRejectedWithoutReceipt(SessionClient client, SessionRef session, String key,
            Submit command, int status, String code) throws Exception {
        SessionClientException failure = assertThrows(SessionClientException.class, () -> client.command(key, command));
        assertThat(failure.status()).isEqualTo(status);
        assertThat(failure.errorDeclaration().orElseThrow().error().code()).isEqualTo(code);
        assertThat(failure.errorDeclaration().orElseThrow().error().phase()).isEqualTo(ErrorInfo.Phase.ADMIT);
        assertThat(failure.errorDeclaration().orElseThrow().error().admissionKnowledge())
            .isEqualTo(ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT);
        assertThat(at(map(client.command(session, key)), "status")).isEqualTo("ABSENT_AT_READ");
    }

    private static void assertUndisclosed(CheckedCall operation) {
        SessionClientException failure = assertThrows(SessionClientException.class, operation::call);
        assertThat(failure.status()).isIn(403, 404);
        assertThat(failure.errorDeclaration().orElseThrow().error().admissionKnowledge())
            .isEqualTo(ErrorInfo.AdmissionKnowledge.UNDISCLOSED);
    }

    @FunctionalInterface
    private interface CheckedCall {
        Object call() throws Exception;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapObject(Object value) {
        return (Map<String, Object>) value;
    }

    private static Map<String, Object> map(RawJsonDocument document) {
        return JSON.readValue(document.bytes(), Map.class);
    }

    private static Object at(Map<String, Object> map, String... path) {
        Object value = map;
        for (String name : path) {
            value = ((Map<?, ?>) value).get(name);
        }
        return value;
    }

    private static CommandReceipt lookup(RawJsonDocument document) {
        return lookup(map(document));
    }

    private static CommandReceipt lookup(Map<String, Object> document) {
        assertThat(document.get("status")).isEqualTo("FOUND");
        return CommandReceiptReader.read(JSON.writeValueAsBytes(at(document, "commandView", "receipt")));
    }

    static PGSimpleDataSource database(String environment) {
        String url = System.getenv(environment);
        if (url == null || url.isBlank()) {
            throw new IllegalStateException(environment + " must identify a dedicated test database");
        }
        PGSimpleDataSource source = new PGSimpleDataSource();
        source.setURL(url);
        source.setUser(System.getenv().getOrDefault("LONGO_PROTOCOL_TEST_USER", "postgres"));
        source.setPassword(System.getenv().getOrDefault("LONGO_PROTOCOL_TEST_PASSWORD", ""));
        source.setConnectTimeout(3);
        source.setSocketTimeout(10);
        return source;
    }

    private static void migrateSessions(DataSource database) {
        Flyway
            .configure()
            .dataSource(database)
            .table("cfa_session_schema_history")
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .locations("classpath:db/longo/session")
            .load()
            .migrate();
    }

    private static long calls(DataSource database) throws Exception {
        try (var connection = database.getConnection();
                var query = connection.createStatement();
                var rows = query.executeQuery("SELECT count(*) FROM managed_v1_test.calls")) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private static long calls(DataSource database, String kind) throws Exception {
        try (var connection = database.getConnection();
                var query = connection.prepareStatement("SELECT count(*) FROM managed_v1_test.calls WHERE kind=?")) {
            query.setString(1, kind);
            try (var rows = query.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        }
    }

    private static List<Long> admissionCounts(DataSource database) throws Exception {
        try (var connection = database.getConnection();
                var query = connection.createStatement();
                var rows = query.executeQuery(
                        "SELECT (SELECT count(*) FROM cfa_durable_session_head),"
                        + "(SELECT coalesce(sum(accepted_create_count),0) FROM cfa_durable_parent_scope),"
                        + "(SELECT count(*) FROM cfa_durable_command)")) {
            rows.next();
            return List.of(rows.getLong(1), rows.getLong(2), rows.getLong(3));
        }
    }

    private static List<Integer> userCounts(DataSource database, String text) throws Exception {
        try (var connection = database.getConnection();
                var query = connection.prepareStatement(
                        "SELECT user_count FROM managed_v1_test.calls WHERE kind='MODEL' AND input_bytes=? ORDER BY id")) {
            query.setBytes(1, text.getBytes(StandardCharsets.UTF_8));
            List<Integer> counts = new ArrayList<>();
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    counts.add(rows.getInt(1));
                }
            }
            return counts;
        }
    }

    private static void assertBusinessRows(DataSource database, String owner) throws Exception {
        try (var connection = database.getConnection();
                var query = connection.createStatement();
                var rows =
                query.executeQuery(
                        "SELECT order_id,owner_label,amount_minor FROM managed_v1_test.orders ORDER BY order_id")) {
            List<String> values = new ArrayList<>();
            while (rows.next()) {
                values.add(rows.getString(1) + ":" + rows.getString(2) + ":" + rows.getLong(3));
            }
            assertThat(values).containsExactly("first:" + owner + ":1200", "second:" + owner + ":3400");
        }
    }

    private Child launchNamedMain(Path directory, Path cleanup) throws Exception {
        Path credentials = directory.resolve("credentials.properties");
        writeCredentials(credentials, false);
        Path configuration = directory.resolve("launch.properties");
        Properties values = new Properties();
        values.setProperty("credentials", credentials.toString());
        values.setProperty("workers", "true");
        values.setProperty("deployments", "true");
        values.setProperty("ownerSeed", ownerSeed);
        values.setProperty("cleanup", cleanup.toString());
        try (var output = Files.newOutputStream(configuration)) {
            values.store(output, "Trusted named-main fixture launch");
        }
        Path log = directory.resolve("service.log");
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                ManagedServiceMain.class.getName(),
                ManagedV1ServiceProbe.class.getName(), configuration.toString())
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            do {
                if (Files.size(log) > 65_536) {
                    break;
                }
                for (String line : Files.readAllLines(log, StandardCharsets.UTF_8)) {
                    if (line.matches("READY http://127\\.0\\.0\\.1:[0-9]+")) {
                        return new Child(process, URI.create(line.substring("READY ".length())), credentials, log, actor);
                    }
                }
                if (!process.isAlive()) {
                    break;
                }
                Thread.sleep(25);
            } while (System.nanoTime() < deadline);
            throw new AssertionError("Named ManagedServiceMain did not start; bounded sanitized log: " + retainLog(log));
        } catch (Exception | Error failure) {
            try {
                forceStop(process, 10);
            } catch (Exception | Error cleanupFailure) {
                if (cleanupFailure != failure) failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private Child launch(boolean workers, boolean deployments) throws Exception {
        Path directory = Files.createDirectory(temporary.resolve(key()));
        Path credentials = directory.resolve("credentials.properties");
        writeCredentials(credentials, false);
        Path ready = directory.resolve("ready.properties");
        Path log = directory.resolve("service.log");
        Process process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                ManagedV1ServiceProbe.class.getName(), ready.toString(), credentials.toString(),
                Boolean.toString(workers), Boolean.toString(deployments), ownerSeed)
            .redirectErrorStream(true)
            .redirectOutput(log.toFile())
            .start();
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (!Files.exists(ready) && process.isAlive() && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            if (!Files.exists(ready)) {
                Path retained = retainLog(log);
                throw new AssertionError("Real service JVM did not become ready; bounded sanitized log: " + retained);
            }
            Properties properties = new Properties();
            try (var input = Files.newInputStream(ready)) {
                properties.load(input);
            }
            return new Child(process, URI.create(properties.getProperty("uri")), credentials, log, actor);
        } catch (Exception | Error failure) {
            try {
                forceStop(process, 10);
            } catch (Exception | Error cleanup) {
                if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private static void writeCredentials(Path path, boolean rotated) throws IOException {
        Properties properties = new Properties();
        properties.setProperty(rotated ? "token-a-rotated" : "token-a", "A");
        properties.setProperty("token-b", "B");
        Path replacement = path.resolveSibling("credentials-next.properties");
        try (var out = Files.newOutputStream(replacement)) {
            properties.store(out, "Independent rotating test credentials");
        }
        Files.move(replacement, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void forceStop(Process process, int seconds) throws InterruptedException {
        if (process.isAlive()) {
            process.destroyForcibly();
            assertThat(process.waitFor(seconds, TimeUnit.SECONDS))
                .as("owned child must exit within its cleanup budget").isTrue();
        }
    }

    private static final class Child implements AutoCloseable {
        final Process process;
        final URI uri;
        final Path credentials;
        final Path log;
        final IntentActor actor;

        Child(Process process, URI uri, Path credentials, Path log, IntentActor actor) {
            this.process = process;
            this.uri = uri;
            this.credentials = credentials;
            this.log = log;
            this.actor = actor;
        }

        SessionClient client(String token) {
            return new SessionClient(uri, () -> token, actor, Duration.ofSeconds(10));
        }

        void rotateA() throws IOException {
            writeCredentials(credentials, true);
        }

        void kill() throws Exception {
            process.destroyForcibly();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isNotZero();
        }

        @Override
        public void close() throws Exception {
            Throwable failure = null;
            try {
                if (process.isAlive()) {
                    process.destroy();
                    process.waitFor(10, TimeUnit.SECONDS);
                }
            } catch (Exception | Error primary) {
                failure = primary;
            }
            try {
                if (process.isAlive()) kill();
            } catch (Exception | Error cleanup) {
                if (failure == null) failure = cleanup;
                else if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            try {
                System.out.println("MANAGED_V1_SANITIZED_LOG " + retainLog(log));
            } catch (Exception | Error cleanup) {
                if (failure == null) failure = cleanup;
                else if (cleanup != failure) failure.addSuppressed(cleanup);
            }
            if (failure instanceof Exception exception) throw exception;
            if (failure instanceof Error error) throw error;
        }
    }

    private static Path retainLog(Path log) throws IOException {
        String configured = System.getenv("LONGO_MANAGED_TEST_EVIDENCE");
        Path directory = configured == null || configured.isBlank()
                ? Path.of(System.getProperty("java.io.tmpdir"), "longo-managed-v1-consumer-evidence")
                : Path.of(configured);
        Files.createDirectories(directory);
        byte[] bytes;
        try (var channel = FileChannel.open(log, StandardOpenOption.READ)) {
            int length = (int) Math.min(channel.size(), 65_536);
            channel.position(channel.size() - length);
            ByteBuffer buffer = ByteBuffer.allocate(length);
            while (buffer.hasRemaining() && channel.read(buffer) >= 0) {
            }
            bytes = buffer.array();
        }
        String text = new String(bytes, StandardCharsets.UTF_8)
            .replace("token-a-rotated", "[credential]")
            .replace("token-a", "[credential]")
            .replace("token-b", "[credential]")
            .replaceAll("Bearer [^\\s\\\"]+", "Bearer [credential]");
        String password = System.getenv("LONGO_PROTOCOL_TEST_PASSWORD");
        if (password != null && !password.isEmpty()) {
            text = text.replace(password, "[database-credential]");
        }
        Path destination = directory.resolve(log.getParent().getFileName() + ".log");
        byte[] sanitized = text.getBytes(StandardCharsets.UTF_8);
        Files.write(destination,
                sanitized.length <= 65_536
                ? sanitized
                : Arrays.copyOfRange(sanitized, sanitized.length - 65_536, sanitized.length));
        return destination.toAbsolutePath();
    }

    /**
     * Drops the actual accepted response only after the upstream authority committed it.
     */
    private static final class DropAcceptedResponse implements AutoCloseable {
        final HttpServer server;
        final CompletableFuture<CommandReceipt> upstream = new CompletableFuture<>();

        DropAcceptedResponse(URI destination) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 1);
            try {
                server.createContext("/", exchange -> {
                    try {
                        HttpRequest.Builder request =
                                HttpRequest
                            .newBuilder(destination.resolve(exchange.getRequestURI()))
                            .timeout(Duration.ofSeconds(10));
                        for (String header : List.of("Authorization", "CFA-Command-Scope", "Idempotency-Key", "Content-Type")) {
                            String value = exchange.getRequestHeaders().getFirst(header);
                            if (value != null) {
                                request.header(header, value);
                            }
                        }
                        request.method(exchange.getRequestMethod(),
                                HttpRequest.BodyPublishers.ofByteArray(exchange.getRequestBody().readAllBytes()));
                        HttpResponse<byte[]> response =
                                HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                        if (response.statusCode() != 202) {
                            throw new AssertionError("Proxy did not receive acceptance: " + response.statusCode());
                        }
                        upstream.complete(CommandReceiptReader.readAccepted(response.body()));
                    } catch (Throwable failure) {
                        upstream.completeExceptionally(failure);
                    } finally {
                        exchange.close();
                    }
                });
                server.start();
            } catch (RuntimeException | Error failure) {
                try {
                    server.stop(0);
                } catch (RuntimeException | Error cleanup) {
                    if (cleanup != failure) failure.addSuppressed(cleanup);
                }
                throw failure;
            }
        }

        URI uri() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
