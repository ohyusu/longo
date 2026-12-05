package example.local;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** One API-only scenario used unchanged by two independent Direct/HTTP JVMs. */
final class ContinuousObservationScenario {
    interface Oracle {
        void awaitHeld() throws Exception;
        void releaseHeld();
        int modelCalls();
        int toolCalls();
    }
    private record SavedSnapshot(SnapshotPageRef ref, byte[] bytes) {}
    private record FixedTurn(OutputCursor outputs, byte[] outputBytes, EffectCursor effects, byte[] effectBytes,
            EffectPage originalEffects) {}
    private ContinuousObservationScenario() {}

    static Map<String, Object> run(SessionAccess access, Oracle oracle) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180);
        ParentScopeRef parent = ParentScopeRef.of(await(access.creationScope()).scope());
        var createdA = accepted(await(access.createSession(parent, CreateSessionRequest.defaults(), CommandKey.of("held-session"))));
        var createdB = accepted(await(access.createSession(parent, CreateSessionRequest.defaults(), CommandKey.of("progress-session"))));
        SessionRef refA = createdA.result().sessionRef(), refB = createdB.result().sessionRef();
        require(!refA.equals(refB) && oracle.modelCalls() == 0 && oracle.toolCalls() == 0, "Two Session creation changed business execution");
        Set<Long> observerThreads = ConcurrentHashMap.newKeySet();
        List<Long> progressRevisions = new ArrayList<>();
        List<SavedSnapshot> snapshots = new ArrayList<>();
        Set<String> snapshotIds = new HashSet<>();
        ExecutorService observers = Executors.newFixedThreadPool(2);
        try (SessionHandle a = access.session(refA); SessionHandle b = access.session(refB)) {
            SubmitRequest heldInput = SubmitRequest.text("HELD");
            var held = accepted(await(a.submit(heldInput, CommandKey.of("held-work"))));
            TurnRef heldTurn = held.result().turnRef();
            oracle.awaitHeld();
            require(oracle.modelCalls() == 1 && oracle.toolCalls() == 1, "Held work did not enter exactly one real Tool");
            TurnResponse initial = await(a.turn(heldTurn));
            requireUnknown(initial);
            FixedTurn oldHeld = capture(a, initial);
            EffectObservation oldEffect = single(oldHeld.originalEffects());
            require(oldEffect.effectKind() == EffectObservation.EffectKind.READ
                    && oldEffect.effectKnowledge() == EffectObservation.EffectKnowledge.UNKNOWN
                    && oldEffect.dispatchKnowledge() == EffectObservation.DispatchKnowledge.MAY_HAVE_DISPATCHED,
                    "Held original effect was not an unconfirmed READ dispatch");
            saveSnapshot(a, snapshots, snapshotIds);
            FixedTurn firstProgress = null;
            for (int i = 1; i <= 40; i++) {
                require(System.nanoTime() < deadline, "Scenario exceeded original fixed-token lifetime budget");
                var next = accepted(await(b.submit(SubmitRequest.text("TURN_" + i), CommandKey.of("progress-" + i))));
                TurnRef turn = next.result().turnRef();
                observeTogether(access, refA, heldTurn, refB, turn, observers, observerThreads);
                TurnResponse completed = terminal(b, turn, deadline);
                requireApplied(completed);
                progressRevisions.add(completed.readCut().revision());
                require(oracle.modelCalls() == 1 + 2 * i && oracle.toolCalls() == 1 + i,
                        "Ordinary observers changed actual model/Tool calls at Turn " + i);
                if (i == 1) firstProgress = capture(b, completed);
                if (i <= 31) saveSnapshot(b, snapshots, snapshotIds);
                if (i == 32) capacityFailure(b);
                assertFixed(a, oldHeld);
                if (i >= 32) assertFixed(b, Objects.requireNonNull(firstProgress));
            }
            require(new HashSet<>(progressRevisions).size() == 40
                    && progressRevisions.get(39) - progressRevisions.get(0) >= 39,
                    "Progress did not contain 40 different actual Session revisions");
            require(observerThreads.size() == 2 && snapshots.size() == 32 && snapshotIds.size() == 32,
                    "Multiple observers or explicit owner-wide snapshot count missing");
            // A control update cannot rewrite its already returned output/effect prefix.
            accepted(await(a.closeNewWork(CommandKey.of("close-held"))));
            TurnResponse controlled = await(a.turn(heldTurn));
            requireUnknown(controlled);
            require(controlled.readCut().revision() > initial.readCut().revision(), "Real control did not advance the held Session");
            assertFixed(a, oldHeld);
            oracle.releaseHeld();
            TurnResponse completedHeld = terminal(a, heldTurn, deadline);
            requireApplied(completedHeld);
            var currentEffect = single(await(a.effects(EffectCursor.first(completedHeld), PageReadLimits.maximum())));
            require(currentEffect.operationRef().equals(oldEffect.operationRef())
                    && currentEffect.effectKnowledge() == EffectObservation.EffectKnowledge.APPLIED,
                    "UNKNOWN to APPLIED did not preserve original operation identity");
            assertFixed(a, oldHeld);
            assertFixed(b, Objects.requireNonNull(firstProgress));
            for (var snapshot : snapshots) {
                SessionHandle owner = snapshot.ref().sessionRef().equals(refA) ? a : b;
                require(Arrays.equals(snapshot.bytes(), SessionObservationCodec.encode(await(owner.snapshotPage(snapshot.ref()))).bytes()),
                        "An explicit original snapshot page changed after later revisions");
            }
            sameReceipt(held.receipt(), accepted(await(a.submit(heldInput, CommandKey.of("held-work")))).receipt());
            sameReceipt(held.receipt(), await(a.command(CommandKey.of("held-work"))).commandView().orElseThrow().receipt());
            sameReceipt(createdA.receipt(), accepted(await(access.createSession(parent, CreateSessionRequest.defaults(), CommandKey.of("held-session")))).receipt());
            require(oracle.modelCalls() == 82 && oracle.toolCalls() == 41, "Reading/replaying caused extra business execution");
            require(System.nanoTime() < deadline, "Original cursor was kept alive only by waiting for expiry");
            var afterOutputs = SessionObservationCodec.encode(await(a.outputs(oldHeld.outputs(), PageReadLimits.maximum()))).bytes();
            var afterEffects = SessionObservationCodec.encode(await(a.effects(oldHeld.effects(), PageReadLimits.maximum()))).bytes();
            var afterSnapshot = SessionObservationCodec.encode(await(a.snapshotPage(snapshots.get(0).ref()))).bytes();
            Map<String, Object> evidence = new TreeMap<>();
            evidence.put("schema", "cfa.continuous-observation-evidence/v1");
            evidence.put("progressRevisions", progressRevisions.stream().map(Object::toString).toList());
            evidence.put("observerThreadIds", observerThreads.stream().sorted().map(Object::toString).toList());
            evidence.put("explicitSnapshotRefs", snapshots.stream().map(s -> s.ref().snapshotRef()).toList());
            evidence.put("oldOutputs", pair(oldHeld.outputBytes(), afterOutputs));
            evidence.put("oldEffects", pair(oldHeld.effectBytes(), afterEffects));
            evidence.put("oldSnapshot", pair(snapshots.get(0).bytes(), afterSnapshot));
            evidence.put("newAppliedEffects", text(SessionObservationCodec.encode(await(a.effects(EffectCursor.first(completedHeld), PageReadLimits.maximum()))).bytes()));
            evidence.put("initialPending", Long.toString(initial.turn().effects().pending()));
            evidence.put("finalPending", Long.toString(completedHeld.turn().effects().pending()));
            evidence.put("modelCalls", Integer.toString(oracle.modelCalls()));
            evidence.put("toolCalls", Integer.toString(oracle.toolCalls()));
            Files.write(Path.of("continuous-evidence.json"), InternalMaterialCodec.encode(evidence, 1_048_576).bytes());
            return Map.ofEntries(Map.entry("schema", "cfa.continuous-observation-consumer/v1"), Map.entry("passed", true),
                    Map.entry("sessions", "2"), Map.entry("acceptedTurns", "41"), Map.entry("completedTurns", "41"),
                    Map.entry("progressRevisions", "40"), Map.entry("observers", "2"), Map.entry("concurrentOrdinaryReads", "160"),
                    Map.entry("explicitSnapshots", "32"), Map.entry("rejectedSnapshot", "33"),
                    Map.entry("capacityCode", "OBSERVATION_CAPACITY"), Map.entry("modelCalls", "82"), Map.entry("toolCalls", "41"),
                    Map.entry("fixedOutputsEffectsAndSnapshots", true), Map.entry("originalOperationUnknownToApplied", true),
                    Map.entry("ordinaryReadsAfterSnapshotCapacity", true), Map.entry("originalReceipts", true),
                    Map.entry("qualification", "BOUNDED_LOCAL_CONTINUOUS_OBSERVATION_ONLY"));
        } finally {
            oracle.releaseHeld();
            observers.shutdownNow();
            require(observers.awaitTermination(10, TimeUnit.SECONDS), "Observer executor did not terminate");
        }
    }
    private static void observeTogether(SessionAccess access, SessionRef a, TurnRef held, SessionRef b, TurnRef next,
            ExecutorService executor, Set<Long> threads) throws Exception {
        CountDownLatch ready = new CountDownLatch(2), go = new CountDownLatch(1);
        List<Future<?>> calls = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) calls.add(executor.submit(() -> {
                threads.add(Thread.currentThread().getId());
                try (SessionHandle observerA = access.session(a); SessionHandle observerB = access.session(b)) {
                    ready.countDown(); require(go.await(10, TimeUnit.SECONDS), "Concurrent observation start timed out");
                    requireUnknown(await(observerA.turn(held)));
                    require(await(observerB.turn(next)).turn().turnRef().equals(next), "Observer read another Turn");
                }
                return null;
            }));
            require(ready.await(10, TimeUnit.SECONDS), "Independent observers did not both arrive");
            go.countDown();
            for (var call : calls) call.get(20, TimeUnit.SECONDS);
        } finally { go.countDown(); }
    }
    private static FixedTurn capture(SessionHandle handle, TurnResponse response) throws Exception {
        OutputCursor outputs = OutputCursor.first(response); EffectCursor effects = EffectCursor.first(response);
        var outputPage = await(handle.outputs(outputs, PageReadLimits.maximum()));
        var effectPage = await(handle.effects(effects, PageReadLimits.maximum()));
        require(outputPage.nextPageRef().isEmpty() && effectPage.nextPageRef().isEmpty(), "One-call fixture unexpectedly requires extra pages");
        return new FixedTurn(outputs, SessionObservationCodec.encode(outputPage).bytes(), effects,
                SessionObservationCodec.encode(effectPage).bytes(), effectPage);
    }
    private static void assertFixed(SessionHandle handle, FixedTurn saved) throws Exception {
        require(Arrays.equals(saved.outputBytes(), SessionObservationCodec.encode(await(handle.outputs(saved.outputs(), PageReadLimits.maximum()))).bytes()),
                "Old output page bytes changed");
        require(Arrays.equals(saved.effectBytes(), SessionObservationCodec.encode(await(handle.effects(saved.effects(), PageReadLimits.maximum()))).bytes()),
                "Old effect page bytes changed");
    }
    private static void saveSnapshot(SessionHandle handle, List<SavedSnapshot> snapshots, Set<String> ids) throws Exception {
        var snapshot = await(handle.snapshot());
        require(ids.add(snapshot.snapshotRef()), "Explicit snapshots did not identify distinct revisions");
        var page = SnapshotPageRef.first(snapshot, SnapshotPageRef.Collection.TURNS);
        snapshots.add(new SavedSnapshot(page, SessionObservationCodec.encode(await(handle.snapshotPage(page))).bytes()));
    }
    private static void capacityFailure(SessionHandle handle) throws Exception {
        try { await(handle.snapshot()); throw new IllegalStateException("33rd explicit snapshot unexpectedly succeeded"); }
        catch (ReadFailure failure) { requireCapacity(failure); }
        catch (ExecutionException failure) {
            require(failure.getCause() instanceof ReadFailure, "Snapshot capacity was not a typed read failure");
            requireCapacity((ReadFailure) failure.getCause());
        }
    }
    private static void requireCapacity(ReadFailure failure) {
        require(failure.reason() == ReadFailure.Reason.AUTHORITY_ERROR
                && failure.errorDeclaration().orElseThrow().code().equals("OBSERVATION_CAPACITY"), "Wrong explicit snapshot refusal");
    }
    private static TurnResponse terminal(SessionHandle handle, TurnRef turn, long overallDeadline) throws Exception {
        long deadline = Math.min(overallDeadline, System.nanoTime() + TimeUnit.SECONDS.toNanos(15));
        while (true) {
            var response = await(handle.turn(turn));
            if (response.turn().progress().state() == TurnView.Progress.State.TERMINAL) return response;
            require(System.nanoTime() < deadline, "Real Turn did not settle in bounded consumer time");
            Thread.sleep(25);
        }
    }
    private static void requireUnknown(TurnResponse response) {
        require(response.turn().progress().state() != TurnView.Progress.State.TERMINAL
                && response.turn().effects().unknown() == 1 && response.turn().effects().knownApplied() == 0,
                "Held actual READ did not remain UNKNOWN");
    }
    private static void requireApplied(TurnResponse response) {
        require(response.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.COMPLETED
                && response.turn().effects().knownApplied() == 1 && response.turn().effects().unknown() == 0,
                "Completed READ was not adopted exactly once");
    }
    private static EffectObservation single(EffectPage page) { require(page.items().size() == 1, "Expected one original READ effect"); return page.items().get(0); }
    private static void sameReceipt(CommandReceipt a, CommandReceipt b) { require(Arrays.equals(CommandReceiptCodec.encode(a).bytes(), CommandReceiptCodec.encode(b).bytes()), "Original receipt bytes changed"); }
    private static Map<String, String> pair(byte[] before, byte[] after) { require(Arrays.equals(before, after), "Fixed evidence bytes changed"); return Map.of("before", text(before), "after", text(after)); }
    private static String text(byte[] bytes) { return new String(bytes, StandardCharsets.UTF_8); }
    private static <T> T await(CompletionStage<T> stage) throws Exception { return stage.toCompletableFuture().get(15, TimeUnit.SECONDS); }
    private static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(CommandReply<R> reply) {
        require(reply instanceof CommandReply.Accepted<?>, "Command was not accepted"); return (CommandReply.Accepted<R>) reply;
    }
    static void require(boolean value, String message) { if (!value) throw new IllegalStateException(message); }
}
