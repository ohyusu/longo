package example.research;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/** Independent HTTP consumer. Only public API/Protocol/Client JARs, their declared dependencies and the JDK are required.
 * State files retain authenticated original canonical receipts; later JVMs reconstruct their exact identities.
 * No service configuration, Release bundle, database access or model credentials belong in this process. */
public final class ManagedPauseClient {
    private static final String CREATE = "research-pause-create", SUBMIT = "research-pause-submit";
    private static final String PAUSE_A = "research-pause-a", PAUSE_B = "research-pause-b";
    private static final String RELEASE_A = "research-release-a", RELEASE_B = "research-release-b";
    private static final String REASON_A = "Review the original result", REASON_B = "Second independent review";
    private static final String PROMPT = "Find the retention period and cite the published source.";
    private ManagedPauseClient() { }

    /** mode endpoint token-env state-directory; the credential itself never appears in arguments. */
    public static void main(String[] args) {
        try {
            require(args.length == 4 && args[2].matches("[A-Za-z_][A-Za-z0-9_]{0,127}"), "ARGUMENTS");
            require(System.getenv(args[2]) != null, "TOKEN_REQUIRED");
            Path state = Path.of(args[3]);
            var options = ClientOptions.of(URI.create(args[1]), () -> System.getenv(args[2]), "research-auth", "reader",
                    ClientOptions.ActorKind.HUMAN, Duration.ofSeconds(20), 4_194_304, 16_777_216);
            try (var client = AgentClient.open(options)) {
                if (args[0].equals("init")) {
                    require(!Files.exists(state), "NEW_STATE_REQUIRED");
                    Files.createDirectory(state);
                    var parent = ParentScopeRef.of(await(client.creationScope()).scope());
                    save(state, "create", accepted(await(client.createSession(parent, CreateSessionRequest.defaults(), key(CREATE)))));
                    SessionRef session = ((CommandReceipt.SessionCreated) read(state, "create").result()).sessionRef();
                    try (var handle = client.session(session)) {
                        save(state, "submit", accepted(await(handle.submit(SubmitRequest.text(PROMPT), key(SUBMIT)))));
                    }
                    require(read(state, "create").effectiveProfile().value().limits().session().maxSessionPauseCauses() == 2,
                            "ORIGINAL_PROFILE_THREE_REQUIRED");
                } else {
                    CommandReceipt create = read(state, "create"), submit = read(state, "submit");
                    var session = ((CommandReceipt.SessionCreated) create.result()).sessionRef();
                    var turn = ((CommandReceipt.TurnAccepted) submit.result()).turnRef();
                    require(turn.sessionRef().equals(session), "ORIGINAL_TARGET_MISMATCH");
                    var parent = ParentScopeRef.of(create.commandRef().scope());
                    original(state, "create", found(await(client.creationCommand(client.creationLookup(parent, key(CREATE))))));
                    try (var handle = client.session(session)) {
                        original(state, "submit", found(await(handle.command(key(SUBMIT)))));
                        switch (args[0]) {
                            case "review-baseline", "review-blocked", "review-restored", "review-failed" -> review(handle, turn, state, args[0]);
                            case "pause" -> pause(handle, turn, state);
                            case "await-paused" -> snapshot(state, "paused-before-restart", until(handle, turn,
                                    v -> v.gate() == TurnPauseResponse.Gate.PAUSED && causes(v, state, 2)));
                            case "revoked" -> {
                                recoverCauses(handle, turn, state, "paused-withdrawn-grant");
                                var denied = await(handle.resumeTurn(turn, new ResumeTurnRequest(cause(state, "pause-a")), key(RELEASE_A)));
                                require(denied instanceof CommandReply.AcceptanceUnconfirmed<?> unconfirmed
                                        && unconfirmed.errorDeclaration().orElseThrow().code().equals("FORBIDDEN"), "CURRENT_RESUME_GRANT_REQUIRED");
                                snapshot(state, "paused-after-denial", until(handle, turn,
                                        v -> v.gate() == TurnPauseResponse.Gate.PAUSED && causes(v, state, 2)));
                            }
                            case "release-one" -> {
                                recoverCauses(handle, turn, state, "paused-restored-grant");
                                save(state, "release-a", accepted(await(handle.resumeTurn(turn,
                                        new ResumeTurnRequest(cause(state, "pause-a")), key(RELEASE_A)))));
                                original(state, "release-a", accepted(await(handle.resumeTurn(turn,
                                        new ResumeTurnRequest(cause(state, "pause-a")), key(RELEASE_A)))));
                                snapshot(state, "paused-one-cause", until(handle, turn,
                                        v -> v.gate() == TurnPauseResponse.Gate.PAUSED && causes(v, state, 1)));
                            }
                            case "finish" -> {
                                original(state, "release-a", found(await(handle.command(key(RELEASE_A)))));
                                save(state, "release-b", accepted(await(handle.resumeTurn(turn,
                                        new ResumeTurnRequest(cause(state, "pause-b")), key(RELEASE_B)))));
                                original(state, "release-b", accepted(await(handle.resumeTurn(turn,
                                        new ResumeTurnRequest(cause(state, "pause-b")), key(RELEASE_B)))));
                                finish(handle, turn, state);
                            }
                            default -> throw new IllegalStateException("UNKNOWN_MODE");
                        }
                    }
                }
            }
            event(Map.of("passed", true, "mode", args[0], "originalIdentities", true));
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            event(Map.of("passed", false, "failureType", failure.getClass().getSimpleName(),
                    "failureCode", failure instanceof IllegalStateException ? failure.getMessage() : "CLIENT_FAILURE"));
            // Source locations only: exception messages and request data can contain credentials.
            for (var frame : Arrays.stream(failure.getStackTrace()).limit(12).toList()) {
                System.err.println("CLIENT_FAILURE_AT " + frame);
            }
            System.exit(1);
        }
    }

    private static void review(SessionHandle handle, TurnRef turn, Path state, String mode) throws Exception {
        if (mode.equals("review-baseline")) {
            var value = await(handle.turn(turn));
            require(value.turn().progress().state() == TurnView.Progress.State.RUNNING, "ORIGINAL_HELD_RUN_REQUIRED");
            saveBytes(state, "review-original-turn", SessionObservationCodec.encode(value).bytes());
            retainReviewSnapshot(handle, state, "review-before");
            return;
        }
        TurnResponse value = reviewUntil(handle, turn, mode.equals("review-failed")
                ? TurnView.Progress.State.TERMINAL : TurnView.Progress.State.BLOCKED);
        var original = io.github.ohyusu.longo.protocol.decode.ObservationReader.turn(readBytes(state, "review-original-turn"));
        require(value.turn().binding().equals(original.turn().binding()), "ORIGINAL_EXECUTION_BINDING_CHANGED");
        verifyReviewSnapshot(handle, state, "review-before");
        if (mode.equals("review-blocked")) retainReviewSnapshot(handle, state, "review-blocked");
        else verifyReviewSnapshot(handle, state, "review-blocked");
        if (mode.equals("review-failed")) {
            require(value.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.FAILED,
                    "OPERATOR_FAILURE_MUST_NOT_CLAIM_SUCCESS_OR_NON_EXECUTION");
            reviewEvents(handle, turn, state, "review-blocked", mode);
        } else {
            require(value.turn().progress().reasonCode().orElseThrow().equals("EFFECT_REVIEW_REQUIRED"), "EXACT_REVIEW_REASON_REQUIRED");
            reviewEvents(handle, turn, state, "review-before", mode);
            long lastRevision = value.turn().revision();
            for (int i = 0; i < 8; i++) {
                var again = await(handle.turn(turn));
                require(again.turn().progress().state() == TurnView.Progress.State.BLOCKED
                        && again.turn().progress().reasonCode().orElseThrow().equals("EFFECT_REVIEW_REQUIRED")
                        && again.turn().revision() >= lastRevision && again.turn().binding().equals(original.turn().binding()),
                        "POLL_CHANGED_ORIGINAL_REVIEW");
                lastRevision = again.turn().revision();
                saveBytes(state, mode + "-poll-" + i, SessionObservationCodec.encode(again).bytes());
            }
        }
        saveBytes(state, mode, SessionObservationCodec.encode(value).bytes());
    }

    private static TurnResponse reviewUntil(SessionHandle handle, TurnRef turn, TurnView.Progress.State expected) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        do {
            var value = await(handle.turn(turn));
            if (value.turn().progress().state() == expected) return value;
            require(System.nanoTime() < deadline, "REVIEW_PROGRESS_NOT_OBSERVED");
            Thread.sleep(50);
        } while (true);
    }

    private static void retainReviewSnapshot(SessionHandle handle, Path state, String name) throws Exception {
        var snapshot = await(handle.snapshot());
        saveBytes(state, name + "-snapshot", SessionObservationCodec.encode(snapshot).bytes());
        saveBytes(state, name + "-page", SessionObservationCodec.encode(await(handle.snapshotPage(
                SnapshotPageRef.first(snapshot, SnapshotPageRef.Collection.TURNS)))).bytes());
    }

    private static void verifyReviewSnapshot(SessionHandle handle, Path state, String name) throws Exception {
        var snapshot = io.github.ohyusu.longo.protocol.decode.ObservationReader.snapshot(readBytes(state, name + "-snapshot"));
        var page = await(handle.snapshotPage(SnapshotPageRef.first(snapshot, SnapshotPageRef.Collection.TURNS)));
        require(Arrays.equals(readBytes(state, name + "-page"), SessionObservationCodec.encode(page).bytes()), "ORIGINAL_REVIEW_PAGE_CHANGED");
    }

    private static void reviewEvents(SessionHandle handle, TurnRef turn, Path state, String name, String phase) throws Exception {
        var snapshot = io.github.ohyusu.longo.protocol.decode.ObservationReader.snapshot(readBytes(state, name + "-snapshot"));
        EventCursor cursor = EventCursor.after(snapshot);
        long covered = snapshot.readCut().revision();
        for (int count = 0; count < 32; count++) {
            var page = await(handle.events(cursor, PageReadLimits.maximum()));
            saveBytes(state, phase + "-events-" + count, SessionObservationCodec.encode(page).bytes());
            for (var event : page.events()) {
                // This exact PostgreSQL authority uses its revision as event sequence. The verifier
                // separately matches native-review/terminal source facts; a view cut is not a fact position.
                require(event.sequence() == ++covered && event.revision() == covered, "REVIEW_EVENT_PREFIX_GAP");
                if (event.kind() == SessionEvent.Kind.TURN_OBSERVED)
                    require(event.subject().turnRef().orElseThrow().equals(turn), "ORIGINAL_TURN_EVENT_REQUIRED");
            }
            require(page.throughSequence() == covered, "REVIEW_COVERAGE_CHANGED");
            if (page.events().isEmpty()) {
                require(page.nextCursor().equals(cursor.token()), "EMPTY_REVIEW_TAIL_MOVED");
                saveBytes(state, phase + "-events-summary", InternalMaterialCodec.encode(Map.of(
                        "pages", Integer.toString(count + 1), "originalTailCursor", snapshot.tailCursor(),
                        "nextCursor", page.nextCursor(), "throughSequence", Long.toString(covered)), 16_777_216).bytes());
                return;
            }
            cursor = cursor.next(page);
        }
        throw new IllegalStateException("REVIEW_EVENT_BOUND_EXCEEDED");
    }

    private static byte[] readBytes(Path state, String name) throws Exception { return Files.readAllBytes(state.resolve(name + ".json")); }
    private static void saveBytes(Path state, String name, byte[] bytes) throws Exception {
        Files.write(state.resolve(name + ".json"), bytes, StandardOpenOption.CREATE_NEW);
    }

    private static void pause(SessionHandle handle, TurnRef turn, Path state) throws Exception {
        var pool = Executors.newFixedThreadPool(8);
        try {
            var start = new CyclicBarrier(8);
            List<Future<CommandReceipt>> replies = new ArrayList<>();
            for (int i = 0; i < 8; i++) replies.add(pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return accepted(await(handle.pauseTurn(turn, new PauseTurnRequest(REASON_A), key(PAUSE_A))));
            }));
            save(state, "pause-a", replies.get(0).get(30, TimeUnit.SECONDS));
            for (var reply : replies) original(state, "pause-a", reply.get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
            require(pool.awaitTermination(10, TimeUnit.SECONDS), "CLIENT_POOL_NOT_SETTLED");
        }
        save(state, "pause-b", accepted(await(handle.pauseTurn(turn, new PauseTurnRequest(REASON_B), key(PAUSE_B)))));
        snapshot(state, "both-causes-adopted", until(handle, turn, v -> causes(v, state, 2)));
    }

    private static void recoverCauses(SessionHandle handle, TurnRef turn, Path state, String label) throws Exception {
        original(state, "pause-a", found(await(handle.command(key(PAUSE_A)))));
        original(state, "pause-b", found(await(handle.command(key(PAUSE_B)))));
        snapshot(state, label, until(handle, turn, v -> v.gate() == TurnPauseResponse.Gate.PAUSED && causes(v, state, 2)));
    }

    private static boolean causes(TurnPauseResponse value, Path state, int count) {
        try {
            Set<PauseCauseRef> expected = count == 2 ? Set.of(cause(state, "pause-a"), cause(state, "pause-b"))
                    : Set.of(cause(state, "pause-b"));
            return !value.systemBlocked() && value.source().kind() == TurnPauseResponse.Source.Kind.CF_RUN
                    && new HashSet<>(value.activeCauses()).equals(expected);
        } catch (Exception failure) { throw new IllegalStateException("ORIGINAL_CAUSES_UNREADABLE", failure); }
    }

    private static void finish(SessionHandle handle, TurnRef turn, Path state) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        TurnResponse response;
        do {
            response = await(handle.turn(turn));
            if (response.turn().progress().state() == TurnView.Progress.State.TERMINAL) break;
            require(System.nanoTime() < until, "TURN_NOT_TERMINAL");
            Thread.sleep(250);
        } while (true);
        var view = response.turn();
        require(view.progress().termination().orElseThrow().reason().name().equals("COMPLETED"), "TURN_NOT_COMPLETED");
        require(view.effects().knownApplied() == 2 && view.effects().unknown() == 0 && view.effects().pending() == 0,
                "ORIGINAL_TWO_TOOL_RESULTS_REQUIRED");
        Files.write(state.resolve("terminal-turn.json"), SessionObservationCodec.encode(response).bytes(), StandardOpenOption.CREATE_NEW);
        Optional<OutputCursor> cursor = Optional.of(OutputCursor.first(response));
        List<String> tools = new ArrayList<>(), messages = new ArrayList<>();
        int pages = 0;
        while (cursor.isPresent()) {
            require(++pages <= 16, "OUTPUT_PAGE_BOUND");
            var current = cursor.orElseThrow();
            var page = await(handle.outputs(current, PageReadLimits.maximum()));
            for (var output : page.items()) {
                var content = await(handle.content(PublicMaterialRef.from(output), ContentReadOptions.of(16_777_216)));
                if (content instanceof PublicContent.ToolResult tool) tools.add(tool.payload().structuredJson().orElseThrow());
                if (content instanceof PublicContent.Message message) for (var part : message.content())
                    if (part instanceof MessageContent.Text text) messages.add(text.value());
            }
            cursor = current.next(page);
        }
        require(tools.size() == 2 && messages.contains("The retention period is 30 days. [policy](https://example.org/policy)"),
                "ORIGINAL_BUSINESS_RESULT_REQUIRED");
        Files.write(state.resolve("business-result.json"), InternalMaterialCodec.encode(
                Map.of("toolResults", tools, "messages", messages), 16_777_216).bytes(), StandardOpenOption.CREATE_NEW);
        snapshot(state, "terminal-pause", until(handle, turn, v -> v.gate() == TurnPauseResponse.Gate.TERMINAL));
    }

    private static void snapshot(Path state, String label, TurnPauseResponse value) throws Exception {
        Files.write(state.resolve(label + ".json"), SessionObservationCodec.encode(value).bytes(), StandardOpenOption.CREATE_NEW);
    }
    private static PauseCauseRef cause(Path state, String name) throws Exception {
        return ((CommandReceipt.PauseCauseTargeted) read(state, name).result()).causeRef();
    }
    private static CommandReceipt read(Path state, String name) throws Exception {
        var file = state.resolve(name + ".receipt.json");
        require(Files.size(file) <= CommandReceiptCodec.MAX_BYTES, "RECEIPT_BOUND");
        return CommandReceiptReader.read(Files.readAllBytes(file));
    }
    private static void save(Path state, String name, CommandReceipt value) throws Exception {
        Files.write(state.resolve(name + ".receipt.json"), CommandReceiptCodec.encode(value).bytes(), StandardOpenOption.CREATE_NEW);
    }
    private static void original(Path state, String name, CommandReceipt value) throws Exception {
        require(Arrays.equals(Files.readAllBytes(state.resolve(name + ".receipt.json")), CommandReceiptCodec.encode(value).bytes()),
                "ORIGINAL_RECEIPT_CHANGED");
    }
    private static CommandReceipt found(CommandLookup value) {
        require(value.status() == CommandLookup.Status.FOUND, "ORIGINAL_COMMAND_NOT_FOUND");
        return value.commandView().orElseThrow().receipt();
    }
    private static CommandReceipt accepted(CommandReply<?> value) {
        require(value instanceof CommandReply.Accepted<?>, "ACCEPTANCE_NOT_CONFIRMED_KEEP_ORIGINAL_KEY");
        return ((CommandReply.Accepted<?>) value).receipt();
    }
    private static TurnPauseResponse until(SessionHandle handle, TurnRef turn, Predicate<TurnPauseResponse> condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        do {
            var value = await(handle.pauseState(turn));
            if (condition.test(value)) return value;
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        throw new IllegalStateException("ORIGINAL_PAUSE_SOURCE_NOT_SETTLED");
    }
    private static CommandKey key(String value) { return CommandKey.of(value); }
    private static <T> T await(CompletionStage<T> stage) throws Exception { return stage.toCompletableFuture().get(25, TimeUnit.SECONDS); }
    private static void require(boolean value, String code) { if (!value) throw new IllegalStateException(code); }
    private static void event(Map<String, ?> value) {
        System.out.println(new String(InternalMaterialCodec.encode(value, 16_777_216).bytes(), StandardCharsets.UTF_8));
    }
}
