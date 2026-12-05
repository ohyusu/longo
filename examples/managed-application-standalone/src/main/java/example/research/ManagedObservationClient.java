package example.research;

import java.util.LinkedHashMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import io.github.ohyusu.longo.protocol.decode.ObservationReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Public HTTP consumer for retained collection cursors. No host/runtime/database dependency or secret. */
public final class ManagedObservationClient {
    private ManagedObservationClient() { }
    private static final ArrayBlockingQueue<Map<String, ?>> TIMINGS = new ArrayBlockingQueue<>(16384);
    private static final AtomicLong TIMING_IDS = new AtomicLong();
    private static final AtomicLong TIMING_OVERHEAD = new AtomicLong();
    private static final AtomicInteger TIMING_DROPPED = new AtomicInteger();
    private static final AtomicInteger TIMING_WRITE_FAILURES = new AtomicInteger();
    private static volatile String measurementMode = "uninitialized";
    private static volatile int measurementRound = -1;
    private static Path timingFile;
    private record ApiTiming(long id, String api, long started, String mode, int round) { }
    private static void timing(Map<String, ?> value) {
        long start = System.nanoTime();
        if (!TIMINGS.offer(value)) TIMING_DROPPED.incrementAndGet();
        TIMING_OVERHEAD.addAndGet(System.nanoTime() - start);
    }
    private static ApiTiming beginApi(String api) {
        var value = new ApiTiming(TIMING_IDS.incrementAndGet(), api, System.nanoTime(), measurementMode, measurementRound);
        timing(Map.of("kind", "api", "edge", "start", "id", Long.toString(value.id()), "api", api,
                "mode", value.mode(), "round", Integer.toString(value.round()), "at", Instant.now().toString(), "nano", Long.toString(value.started())));
        return value;
    }
    private static final Set<String> API_NAMES = Set.of("creationScope", "createSession", "submit", "turn", "snapshot",
            "snapshotPage", "outputs", "effects", "closeNewWork", "command", "creationCommand");
    private static final Set<String> SAFE_AUTHORITY_CODES = Set.of("VIEW_CHANGED", "CURSOR_EXPIRED", "SNAPSHOT_EXPIRED",
            "NOT_FOUND", "INTEGRITY_FAILURE", "AUTHORIZATION_FAILED", "AUTHORIZATION_DENIED", "APPLICATION_UNAVAILABLE",
            "UNSUPPORTED_FEATURE", "INVALID_CURSOR", "INVALID_REQUEST", "OBSERVATION_CAPACITY", "CONFLICT",
            "DEPENDENCY_UNAVAILABLE", "INVALID_CONFIGURATION", "MATERIAL_UNAVAILABLE", "INVALID_PAGE",
            "INTERNAL_ERROR", "UNAUTHORIZED", "SCOPE_UNAVAILABLE", "RELEASE_UNAVAILABLE", "OBSERVATION_UNAVAILABLE",
            "REQUIRED_GUARANTEE_UNSUPPORTED", "CURSOR_GAP", "FORBIDDEN", "PRECONDITION_FAILED");
    private static <T> CompletionStage<T> timed(ApiTiming value, CompletionStage<T> stage) {
        return stage.whenComplete((result, failure) -> {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.putAll(Map.of("kind", "api", "edge", "end", "id", Long.toString(value.id()),
                    "api", API_NAMES.contains(value.api()) ? value.api() : "UNCLASSIFIED", "mode", value.mode(),
                    "round", Integer.toString(value.round()), "at", Instant.now().toString(),
                    "elapsedNanos", Long.toString(System.nanoTime() - value.started()), "failed", failure != null));
            if (failure != null) {
                fields.put("failureClass", failure.getClass().getName());
                Throwable current = failure;
                for (int count = 0; current != null && count < 6; count++, current = current.getCause()) {
                    if (current instanceof ReadFailure read) {
                        fields.put("readFailureClass", ReadFailure.class.getName());
                        fields.put("readFailureReason", read.reason().name());
                        fields.put("httpStatus", "NOT_EXPOSED_BY_PUBLIC_READ_FAILURE");
                        read.errorDeclaration().ifPresent(error -> {
                            fields.put("authorityPhase", error.phase().name());
                            fields.put("authorityAdmissionKnowledge", error.admissionKnowledge().name());
                            fields.put("authorityCode", SAFE_AUTHORITY_CODES.contains(error.code()) ? error.code() : "UNRECOGNIZED_CODE");
                        });
                        break;
                    }
                }
            }
            timing(fields);
        }); // Enqueue safe completion metadata before returning the original result/error to await.
    }
    private static long beginPhase(String kind, String name) {
        long start = System.nanoTime();
        timing(Map.of("kind", kind, "name", name, "edge", "start", "mode", measurementMode,
                "round", Integer.toString(measurementRound), "at", Instant.now().toString(), "nano", Long.toString(start)));
        return start;
    }
    private static void endPhase(String kind, String name, long start) {
        timing(Map.of("kind", kind, "name", name, "edge", "end", "mode", measurementMode,
                "round", Integer.toString(measurementRound), "at", Instant.now().toString(), "elapsedNanos", Long.toString(System.nanoTime() - start)));
    }
    private static void flushTimings(boolean terminal) {
        long start = System.nanoTime();
        try {
            try (var stream = Files.newOutputStream(timingFile, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                Map<String, ?> item;
                while ((item = TIMINGS.poll()) != null) {
                    stream.write(InternalMaterialCodec.encode(item, 4096).bytes()); stream.write('\n');
                }
                if (terminal) {
                    stream.write(InternalMaterialCodec.encode(Map.of("kind", "measurement-summary", "mode", measurementMode,
                            "apiStarts", Long.toString(TIMING_IDS.get()), "dropped", Integer.toString(TIMING_DROPPED.get()),
                            "writeFailures", Integer.toString(TIMING_WRITE_FAILURES.get()), "collectionAndWriteNanos",
                            Long.toString(TIMING_OVERHEAD.get() + System.nanoTime() - start)), 4096).bytes()); stream.write('\n');
                }
            }
        } catch (Exception unavailable) { TIMING_WRITE_FAILURES.incrementAndGet(); }
        TIMING_OVERHEAD.addAndGet(System.nanoTime() - start);
    }

    /** exercise|observe-only|recover endpoint token-env state-directory. */
    public static void main(String[] args) {
        try {
            require(args.length == 4 && args[2].matches("[A-Za-z_][A-Za-z0-9_]{0,127}"), "ARGUMENTS");
            require(System.getenv(args[2]) != null, "TOKEN_REQUIRED");
            var options = ClientOptions.of(URI.create(args[1]), () -> System.getenv(args[2]), "research-auth", "reader",
                    ClientOptions.ActorKind.HUMAN, Duration.ofSeconds(20), 4_194_304, 16_777_216);
            Path state = Path.of(args[3]);
            measurementMode = args[0]; timingFile = state.resolveSibling("client-" + measurementMode + "-timings.jsonl");
            long phaseStarted = beginPhase("phase", measurementMode);
            try (var client = AgentClient.open(options)) {
                switch (args[0]) {
                    case "exercise" -> exercise(client, state);
                    case "observe-only" -> observeOnly(client, state);
                    case "recover" -> recover(client, state);
                    default -> throw new IllegalStateException("UNKNOWN_MODE");
                }
            } finally { endPhase("phase", measurementMode, phaseStarted); flushTimings(true); }
            event(Map.of("passed", true, "mode", args[0], "originalTokens", true));
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            event(Map.of("passed", false, "failureType", failure.getClass().getSimpleName(),
                    "failureCode", failure instanceof IllegalStateException ? failure.getMessage() : "CLIENT_FAILURE"));
            System.exit(1);
        }
    }

    private static void exercise(AgentClient client, Path state) throws Exception {
        require(!Files.exists(state), "NEW_STATE_REQUIRED"); Files.createDirectory(state);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(240);
        ParentScopeRef parent = ParentScopeRef.of(await(timed(beginApi("creationScope"), client.creationScope())).scope());
        List<SessionRef> sessions = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            var receipt = accepted(await(timed(beginApi("createSession"), client.createSession(parent, CreateSessionRequest.defaults(), key("create-" + i)))));
            require(receipt.effectiveProfile().value().limits().observation().snapshotMaxAgeSeconds() == 300
                    && receipt.effectiveProfile().value().limits().observation().maxConcurrentSnapshotsPerOwner() == 32,
                    "ORIGINAL_OBSERVATION_LIMITS");
            saveReceipt(state, "create-" + i, receipt);
            sessions.add(((CommandReceipt.SessionCreated) receipt.result()).sessionRef());
        }
        var observers = Executors.newFixedThreadPool(2);
        Set<Long> observerThreads = ConcurrentHashMap.newKeySet();
        Set<String> snapshotRefs = new HashSet<>();
        List<List<Long>> revisions = List.of(new ArrayList<>(), new ArrayList<>());
        try (var a = client.session(sessions.get(0)); var b = client.session(sessions.get(1))) {
            List<SessionHandle> handles = List.of(a, b);
            for (int round = 0; round < 20; round++) {
                measurementRound = round; long roundStarted = beginPhase("round", "round");
                try {
                require(System.nanoTime() < deadline, "ORIGINAL_CURSOR_WINDOW_EXCEEDED");
                var pendingA = timed(beginApi("submit"), a.submit(SubmitRequest.text(prompt(round * 2)), key("submit-" + (round * 2))));
                var pendingB = timed(beginApi("submit"), b.submit(SubmitRequest.text(prompt(round * 2 + 1)), key("submit-" + (round * 2 + 1))));
                List<CommandReceipt> receipts = List.of(accepted(await(pendingA)), accepted(await(pendingB)));
                List<TurnRef> turns = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    saveReceipt(state, "submit-" + (round * 2 + i), receipts.get(i));
                    turns.add(((CommandReceipt.TurnAccepted) receipts.get(i).result()).turnRef());
                }
                observeTogether(client, turns, observers, observerThreads);
                List<TurnResponse> completed = terminalPair(handles, turns, deadline);
                observeTogether(client, turns, observers, observerThreads);
                for (int i = 0; i < 2; i++) {
                    var response = completed.get(i);
                    revisions.get(i).add(response.readCut().revision());
                    requireApplied(response);
                    if (round == 0) {
                        save(state, "original-turn-" + i, SessionObservationCodec.encode(response).bytes());
                        saveFixed(handles.get(i), response, state, i);
                    }
                    if (round < 16) {
                        var snapshot = await(timed(beginApi("snapshot"), handles.get(i).snapshot()));
                        require(snapshotRefs.add(snapshot.snapshotRef()), "DISTINCT_EXPLICIT_SNAPSHOT_REQUIRED");
                        int number = round * 2 + i;
                        save(state, "snapshot-" + number, SessionObservationCodec.encode(snapshot).bytes());
                        var page = await(timed(beginApi("snapshotPage"), handles.get(i).snapshotPage(SnapshotPageRef.first(snapshot, SnapshotPageRef.Collection.TURNS))));
                        require(page.nextPageRef().isEmpty(), "SNAPSHOT_PAGE_EXPECTED_COMPLETE");
                        save(state, "snapshot-page-" + number, SessionObservationCodec.encode(page).bytes());
                    }
                    if (round == 16) requireCapacity(handles.get(i));
                    assertFixed(handles.get(i), originalTurn(state, i), state, i);
                }
                } finally { endPhase("round", "round", roundStarted); flushTimings(false); }
            }
            measurementRound = -1;
            require(snapshotRefs.size() == 32 && observerThreads.size() == 2, "CAPACITY_OR_OBSERVERS_MISSING");
            for (var values : revisions) require(new HashSet<>(values).size() == 20, "REAL_DISTINCT_REVISIONS_REQUIRED");
            saveReceipt(state, "close", accepted(await(timed(beginApi("closeNewWork"), a.closeNewWork(key("close"))))));
            require(await(timed(beginApi("turn"), a.turn(originalTurn(state, 0).turn().turnRef()))).readCut().revision()
                    > originalTurn(state, 0).readCut().revision(), "CONTROL_REVISION_REQUIRED");
            for (int i = 0; i < 2; i++) assertFixed(handles.get(i), originalTurn(state, i), state, i);
            verifySnapshots(client, state);
            requireCapacity(b);
            require(System.nanoTime() < deadline, "ORIGINAL_CURSOR_WINDOW_EXCEEDED");
            writeResult(state, "exercise-result", Map.of("completedTurns", "40", "sessions", "2",
                    "explicitSnapshots", "32", "concurrentOrdinaryReads", "160", "capacityCode", "OBSERVATION_CAPACITY",
                    "revisions", revisions.stream().map(v -> v.stream().map(Object::toString).toList()).toList(),
                    "observerThreadIds", observerThreads.stream().sorted().map(Object::toString).toList(),
                    "originalTokensRefreshed", false, "controlPreservedOriginalPages", true));
        } finally {
            observers.shutdownNow(); require(observers.awaitTermination(10, TimeUnit.SECONDS), "OBSERVERS_NOT_SETTLED");
        }
    }

    private static void observeOnly(AgentClient client, Path state) throws Exception {
        for (int i = 0; i < 2; i++) try (var handle = client.session(originalTurn(state, i).turn().turnRef().sessionRef())) {
            for (int count = 0; count < 20; count++) requireApplied(await(timed(beginApi("turn"), handle.turn(originalTurn(state, i).turn().turnRef()))));
            assertFixed(handle, originalTurn(state, i), state, i);
        }
        verifySnapshots(client, state);
        writeResult(state, "observe-only-result", Map.of("ordinaryReads", "40", "originalPagesUnchanged", true));
    }

    private static void recover(AgentClient client, Path state) throws Exception {
        for (int i = 0; i < 2; i++) {
            var created = readReceipt(state, "create-" + i);
            var parent = ParentScopeRef.of(created.commandRef().scope());
            sameReceipt(state, "create-" + i, found(await(timed(beginApi("creationCommand"), client.creationCommand(client.creationLookup(parent, key("create-" + i)))))));
            var original = originalTurn(state, i);
            try (var handle = client.session(original.turn().turnRef().sessionRef())) {
                assertFixed(handle, original, state, i);
                for (int j = i; j < 40; j += 2) sameReceipt(state, "submit-" + j, found(await(timed(beginApi("command"), handle.command(key("submit-" + j))))));
                if (i == 0) sameReceipt(state, "close", found(await(timed(beginApi("command"), handle.command(key("close"))))));
                requireApplied(await(timed(beginApi("turn"), handle.turn(original.turn().turnRef()))));
            }
        }
        verifySnapshots(client, state);
        writeResult(state, "recovery-result", Map.of("originalReceipts", "43", "originalTurnCollections", "4",
                "originalSnapshotPages", "32", "originalTokensRefreshed", false, "originalPagesUnchanged", true));
    }

    private static void observeTogether(AgentClient client, List<TurnRef> turns, ExecutorService executor, Set<Long> threads) throws Exception {
        CountDownLatch ready = new CountDownLatch(2), go = new CountDownLatch(1);
        List<Future<?>> calls = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) calls.add(executor.submit(() -> {
                threads.add(Thread.currentThread().getId()); ready.countDown();
                require(go.await(10, TimeUnit.SECONDS), "OBSERVER_BARRIER");
                for (var turn : turns) try (var handle = client.session(turn.sessionRef())) {
                    require(await(timed(beginApi("turn"), handle.turn(turn))).turn().turnRef().equals(turn), "WRONG_OBSERVED_TURN");
                }
                return null;
            }));
            require(ready.await(10, TimeUnit.SECONDS), "OBSERVER_START"); go.countDown();
            for (var call : calls) call.get(30, TimeUnit.SECONDS);
        } finally { go.countDown(); }
    }

    private static List<TurnResponse> terminalPair(List<SessionHandle> handles, List<TurnRef> turns, long deadline) throws Exception {
        TurnResponse[] values = new TurnResponse[2];
        do {
            for (int i = 0; i < 2; i++) if (values[i] == null || values[i].turn().progress().state() != TurnView.Progress.State.TERMINAL)
                values[i] = await(timed(beginApi("turn"), handles.get(i).turn(turns.get(i))));
            if (values[0].turn().progress().state() == TurnView.Progress.State.TERMINAL
                    && values[1].turn().progress().state() == TurnView.Progress.State.TERMINAL) return List.of(values);
            require(System.nanoTime() < deadline, "TURNS_DID_NOT_SETTLE_IN_ORIGINAL_WINDOW"); Thread.sleep(50);
        } while (true);
    }

    private static void saveFixed(SessionHandle handle, TurnResponse response, Path state, int number) throws Exception {
        var outputs = await(timed(beginApi("outputs"), handle.outputs(OutputCursor.first(response), PageReadLimits.maximum())));
        var effects = await(timed(beginApi("effects"), handle.effects(EffectCursor.first(response), PageReadLimits.maximum())));
        require(outputs.nextPageRef().isEmpty() && effects.nextPageRef().isEmpty(), "FIXED_PAGE_EXPECTED_COMPLETE");
        require(outputs.items().size() == 5 && effects.items().size() == 2, "REAL_RESEARCH_COLLECTIONS_REQUIRED");
        save(state, "original-outputs-" + number, SessionObservationCodec.encode(outputs).bytes());
        save(state, "original-effects-" + number, SessionObservationCodec.encode(effects).bytes());
    }

    private static void assertFixed(SessionHandle handle, TurnResponse original, Path state, int number) throws Exception {
        require(Instant.now().isBefore(original.readCut().observedAt().plusSeconds(300)), "ORIGINAL_TOKEN_EXPIRED");
        same(state, "original-outputs-" + number, SessionObservationCodec.encode(await(timed(beginApi("outputs"), handle.outputs(OutputCursor.first(original), PageReadLimits.maximum())))).bytes());
        same(state, "original-effects-" + number, SessionObservationCodec.encode(await(timed(beginApi("effects"), handle.effects(EffectCursor.first(original), PageReadLimits.maximum())))).bytes());
    }

    private static void verifySnapshots(AgentClient client, Path state) throws Exception {
        long phaseStarted = beginPhase("subphase", "snapshot-pages-32");
        try {
        for (int i = 0; i < 32; i++) {
            var manifest = ObservationReader.snapshot(bytes(state, "snapshot-" + i));
            require(Instant.now().isBefore(manifest.expiresAt()), "ORIGINAL_SNAPSHOT_EXPIRED");
            try (var handle = client.session(manifest.sessionRef())) {
                same(state, "snapshot-page-" + i, SessionObservationCodec.encode(await(timed(beginApi("snapshotPage"), handle.snapshotPage(
                        SnapshotPageRef.first(manifest, SnapshotPageRef.Collection.TURNS))))).bytes());
            }
        }
        } finally { endPhase("subphase", "snapshot-pages-32", phaseStarted); flushTimings(false); }
    }

    private static void requireCapacity(SessionHandle handle) throws Exception {
        try { await(timed(beginApi("snapshot"), handle.snapshot())); throw new IllegalStateException("EXPLICIT_SNAPSHOT_33_ACCEPTED"); }
        catch (ExecutionException failure) {
            require(failure.getCause() instanceof ReadFailure, "UNTYPED_CAPACITY_FAILURE");
            var read = (ReadFailure) failure.getCause();
            require(read.reason() == ReadFailure.Reason.AUTHORITY_ERROR
                    && read.errorDeclaration().orElseThrow().code().equals("OBSERVATION_CAPACITY"), "WRONG_CAPACITY_FAILURE");
        }
    }

    private static void requireApplied(TurnResponse value) {
        require(value.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.COMPLETED
                && value.turn().effects().knownApplied() == 2 && value.turn().effects().unknown() == 0
                && value.turn().effects().pending() == 0, "REAL_RESEARCH_TURN_NOT_COMPLETED");
    }
    private static TurnResponse originalTurn(Path state, int number) throws Exception { return ObservationReader.turn(bytes(state, "original-turn-" + number)); }
    private static String prompt(int number) { return "Find the retention period and cite the published source. [observation:" + number + "]"; }
    private static CommandKey key(String name) { return CommandKey.of("research-observation-" + name); }
    private static CommandReceipt accepted(CommandReply<?> value) {
        require(value instanceof CommandReply.Accepted<?>, "ACCEPTANCE_NOT_CONFIRMED_KEEP_ORIGINAL_KEY");
        return ((CommandReply.Accepted<?>) value).receipt();
    }
    private static CommandReceipt found(CommandLookup value) {
        require(value.status() == CommandLookup.Status.FOUND, "ORIGINAL_COMMAND_NOT_FOUND"); return value.commandView().orElseThrow().receipt();
    }
    private static void saveReceipt(Path state, String name, CommandReceipt value) throws Exception { save(state, name + ".receipt", CommandReceiptCodec.encode(value).bytes()); }
    private static CommandReceipt readReceipt(Path state, String name) throws Exception { return CommandReceiptReader.read(bytes(state, name + ".receipt")); }
    private static void sameReceipt(Path state, String name, CommandReceipt value) throws Exception { same(state, name + ".receipt", CommandReceiptCodec.encode(value).bytes()); }
    private static byte[] bytes(Path state, String name) throws Exception {
        Path file = state.resolve(name + ".json"); require(Files.size(file) <= 4_194_304, "LOCAL_DOCUMENT_BOUND"); return Files.readAllBytes(file);
    }
    private static void save(Path state, String name, byte[] value) throws Exception { Files.write(state.resolve(name + ".json"), value, StandardOpenOption.CREATE_NEW); }
    private static void same(Path state, String name, byte[] value) throws Exception { require(Arrays.equals(bytes(state, name), value), "ORIGINAL_CANONICAL_BYTES_CHANGED"); }
    private static void writeResult(Path state, String name, Map<String, ?> value) throws Exception { save(state, name, InternalMaterialCodec.encode(value, 4_194_304).bytes()); }
    private static <T> T await(CompletionStage<T> value) throws Exception { return value.toCompletableFuture().get(25, TimeUnit.SECONDS); }
    private static void require(boolean value, String code) { if (!value) throw new IllegalStateException(code); }
    private static void event(Map<String, ?> value) { System.out.println(new String(InternalMaterialCodec.encode(value, 4_194_304).bytes(), StandardCharsets.UTF_8)); }
}
