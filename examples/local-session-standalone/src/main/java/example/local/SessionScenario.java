package example.local;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.PublicContentCodec;
import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** Identical API-only consumer scenario for direct and HTTP access. No Harness/HTTP internals. */
final class SessionScenario {
    interface Oracle {
        void awaitHeld() throws Exception;
        void releaseHeld();
        int modelCalls();
        int toolCalls();
        List<List<MessageContent>> inputs(String marker);
    }
    private SessionScenario() {}
    static List<MessageContent> input(String marker) {
        return List.of(MessageContent.text(marker), MessageContent.text(""), MessageContent.resource(
                ResourceDescriptor.embedded("text/plain", ("original:" + marker).getBytes(StandardCharsets.UTF_8), Optional.of("input.txt"))));
    }
    static List<MessageContent> answer(String marker) {
        // Final answers are intentionally text-only; original resource inputs remain typed history.
        return List.of(MessageContent.text("answer:"), MessageContent.text(""), MessageContent.text(marker));
    }
    private static SubmitRequest request(String marker, Optional<SubmitRequest.History> history) {
        return SubmitRequest.of(input(marker), Optional.of(Map.of("request-tag", marker)), history,
                OptionalLong.of(0), Optional.of(Instant.now().plusSeconds(120).truncatedTo(ChronoUnit.MICROS)));
    }
    static Map<String,Object> run(SessionAccess access, Oracle oracle) throws Exception {
        ParentScopeRef parent = ParentScopeRef.of(await(access.creationScope()).scope());
        var creates = concurrent(() -> access.createSession(parent, CreateSessionRequest.defaults(), CommandKey.of("same-create")));
        var created = accepted(creates.get(0));
        for (var reply : creates) sameReceipt(created.receipt(), accepted(reply).receipt());
        SessionRef firstRef = created.result().sessionRef();
        var secondCreated = accepted(await(access.createSession(parent, CreateSessionRequest.defaults(), CommandKey.of("other-create"))));
        SessionRef secondRef = secondCreated.result().sessionRef();
        require(!firstRef.equals(secondRef), "Distinct create keys did not create two Sessions");
        require(oracle.modelCalls() == 0 && oracle.toolCalls() == 0, "Creation invoked business work");
        SessionHandle original = access.session(firstRef);
        try (SessionHandle second = access.session(secondRef)) {
            SubmitRequest firstInput = request("FIRST", Optional.empty());
            var submissions = concurrent(() -> original.submit(firstInput, CommandKey.of("same-submit")));
            var first = accepted(submissions.get(0));
            for (var reply : submissions) sameReceipt(first.receipt(), accepted(reply).receipt());
            oracle.awaitHeld();
            require(oracle.modelCalls() == 1 && oracle.toolCalls() == 0, "Same key invoked provider more than once");
            var beforeAdoption = await(original.turn(first.result().turnRef()));
            var emptyCursor = OutputCursor.first(beforeAdoption);
            var emptyPage = await(original.outputs(emptyCursor, PageReadLimits.maximum()));
            require(emptyPage.items().isEmpty(), "Provisional stream became an adopted output");
            require(await(original.effects(EffectCursor.first(beforeAdoption), PageReadLimits.maximum())).items().isEmpty(),
                    "Streamed Tool proposal acquired execution authority");
            reject(await(original.submit(SubmitRequest.text("different"), CommandKey.of("same-submit"))), "COMMAND_CONFLICT");
            original.close();
            try { await(original.snapshot()); throw new AssertionError("Detached handle still observes"); }
            catch (ReadFailure failure) {
                require(failure.reason() == ReadFailure.Reason.DETACHED, "Handle close did not preserve detach classification");
            } catch (ExecutionException failure) {
                require(failure.getCause() instanceof ReadFailure read && read.reason() == ReadFailure.Reason.DETACHED,
                        "Handle close did not preserve detach classification");
            }
            try (SessionHandle firstHandle = access.session(firstRef)) {
                sameReceipt(first.receipt(), await(firstHandle.command(CommandKey.of("same-submit"))).commandView().orElseThrow().receipt());
                var queued = accepted(await(firstHandle.submit(request("QUEUED", Optional.empty()), CommandKey.of("queued-submit"))));
                var cancel = accepted(await(firstHandle.cancelTurn(queued.result().turnRef(), CommandKey.of("queued-cancel"))));
                var cancelled = terminal(firstHandle, queued.result().turnRef());
                require(cancelled.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.CANCELLED,
                        "Queued cancellation did not settle CANCELLED");
                var applied = await(firstHandle.command(CommandKey.of("queued-cancel"))).commandView().orElseThrow().control().orElseThrow();
                require(applied.application().state() == ControlObservation.Application.State.APPLIED, "Queued cancellation lacks authoritative application");
                require(oracle.modelCalls() == 1 && oracle.toolCalls() == 0, "Queued cancellation dispatched work");
                var close = accepted(await(firstHandle.closeNewWork(CommandKey.of("close-first"))));
                reject(await(firstHandle.submit(SubmitRequest.text("closed"), CommandKey.of("closed-new"))), "SESSION_NEW_WORK_CLOSED");
                var seal = accepted(await(firstHandle.sealCommands(CommandKey.of("seal-first"))));
                reject(await(firstHandle.submit(SubmitRequest.text("sealed"), CommandKey.of("sealed-new"))), "SESSION_SEALED");
                sameReceipt(first.receipt(), accepted(await(firstHandle.submit(firstInput, CommandKey.of("same-submit")))).receipt());
                sameReceipt(cancel.receipt(), accepted(await(firstHandle.cancelTurn(queued.result().turnRef(), CommandKey.of("queued-cancel")))).receipt());
                sameReceipt(close.receipt(), accepted(await(firstHandle.closeNewWork(CommandKey.of("close-first")))).receipt());
                sameReceipt(seal.receipt(), accepted(await(firstHandle.sealCommands(CommandKey.of("seal-first")))).receipt());

                // A detached and sealed first Session does not close its borrowed provider or
                // cancel already-admitted work. A separate Session uses that same actual instance.
                var secondRun = accepted(await(second.submit(request("SECOND", Optional.empty()), CommandKey.of("second-work"))));
                var secondTerminal = terminal(second, secondRun.result().turnRef());
                require(oracle.modelCalls() == 3 && oracle.toolCalls() == 1, "Shared provider did not remain usable");
                List<Object> secondOutput = outputs(second, secondTerminal, "SECOND");
                var oldSnapshot = await(second.snapshot());
                var oldPage = SnapshotPageRef.first(oldSnapshot, SnapshotPageRef.Collection.TURNS);
                byte[] fixedBytes = SessionObservationCodec.encode(await(second.snapshotPage(oldPage))).bytes();

                oracle.releaseHeld();
                var firstTerminal = terminal(firstHandle, first.result().turnRef());
                List<Object> firstOutput = outputs(firstHandle, firstTerminal, "FIRST");
                require(await(firstHandle.outputs(emptyCursor, PageReadLimits.maximum())).equals(emptyPage),
                        "Adoption rewrote an earlier empty fixed page");
                require(oracle.modelCalls() == 4 && oracle.toolCalls() == 2, "Detach or internal settlement changed invocation counts");
                require(await(firstHandle.snapshot()).lifecycle() == SessionSnapshot.Lifecycle.SEALED, "Seal disappeared during internal settlement");
                sameReceipt(first.receipt(), await(firstHandle.command(CommandKey.of("same-submit"))).commandView().orElseThrow().receipt());

                SubmitRequest historyInput = request("HISTORY", Optional.of(SubmitRequest.History.exactCommittedHead(oldSnapshot.historyHead())));
                var history = accepted(await(second.submit(historyInput, CommandKey.of("history-work"))));
                var historyTerminal = terminal(second, history.result().turnRef());
                List<Object> historyOutput = outputs(second, historyTerminal, "HISTORY");
                require(oracle.inputs("FIRST").equals(List.of(input("FIRST")))
                        && oracle.inputs("SECOND").equals(List.of(input("SECOND")))
                        && oracle.inputs("HISTORY").equals(List.of(input("SECOND"), input("HISTORY"))),
                        "Original typed input/history crossed Session or changed content");
                require(oracle.inputs("QUEUED").isEmpty(), "Cancelled queued user entered history/provider");
                require(Arrays.equals(fixedBytes, SessionObservationCodec.encode(await(second.snapshotPage(oldPage))).bytes()), "Old fixed page drifted");
                require(outputs(second, secondTerminal, "SECOND").equals(secondOutput), "Original output cut drifted");
                sameReceipt(created.receipt(), accepted(await(access.createSession(parent, CreateSessionRequest.defaults(), CommandKey.of("same-create")))).receipt());
                sameReceipt(created.receipt(), await(access.creationCommand(CommandLookupRef.of(parent.value(), CommandKey.of("same-create")))).commandView().orElseThrow().receipt());
                require(oracle.modelCalls() == 6 && oracle.toolCalls() == 3, "Unexpected physical provider/tool invocation");
                SubmitRequest failureInput = request("FAILED_STREAM", Optional.empty());
                var failed = accepted(await(second.submit(failureInput, CommandKey.of("failed-stream"))));
                var failedTerminal = terminal(second, failed.result().turnRef());
                require(failedTerminal.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.FAILED,
                        "Provider failure was converted to completion");
                require(await(second.outputs(OutputCursor.first(failedTerminal), PageReadLimits.maximum())).items().isEmpty(),
                        "Failed stream retained an unadopted output");
                require(await(second.effects(EffectCursor.first(failedTerminal), PageReadLimits.maximum())).items().isEmpty(),
                        "Failed stream retained a proposed Tool effect");
                sameReceipt(failed.receipt(), accepted(await(second.submit(failureInput, CommandKey.of("failed-stream")))).receipt());
                require(oracle.modelCalls() == 7 && oracle.toolCalls() == 3, "Failed stream or replay dispatched extra work");
                return Map.ofEntries(Map.entry("schema", "cfa.local-session-consumer/v1"), Map.entry("passed", true),
                        Map.entry("sessions", "2"), Map.entry("acceptedTurns", "5"), Map.entry("completedTurns", "3"),
                        Map.entry("failedTurns", "1"), Map.entry("streamAdoptionBoundary", true),
                        Map.entry("cancelledBeforeDispatch", "1"), Map.entry("sameKeyCreateRequests", "8"),
                        Map.entry("sameKeySubmitRequests", "8"), Map.entry("modelCalls", "7"), Map.entry("toolCalls", "3"),
                        Map.entry("detachDoesNotCancel", true), Map.entry("closeSealOriginalReceipts", true),
                        Map.entry("fixedPages", true), Map.entry("typedInputAndHistory", true),
                        Map.entry("outputs", List.of(firstOutput, secondOutput, historyOutput)),
                        Map.entry("sessionResourceClose", "NOT_ASSERTED"), Map.entry("crossProcessRecovery", "UNSUPPORTED_LOCAL_OWNER"));
            }
        } finally { original.close(); }
    }
    private static List<Object> outputs(SessionHandle handle, TurnResponse terminal, String marker) throws Exception {
        require(terminal.turn().progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.COMPLETED, "Work did not complete");
        require(terminal.turn().effects().knownApplied() == 1 && terminal.turn().effects().unknown() == 0, "READ effect not observed exactly once");
        List<Object> normalized = new ArrayList<>();
        Optional<OutputCursor> cursor = Optional.of(OutputCursor.first(terminal));
        int pages = 0, toolResults = 0; boolean finalAnswer = false;
        while (cursor.isPresent()) {
            require(++pages <= 10, "Output page bound exceeded");
            var page = await(handle.outputs(cursor.orElseThrow(), PageReadLimits.maximum()));
            for (var output : page.items()) {
                var content = await(handle.content(PublicMaterialRef.from(output), ContentReadOptions.of(65_536)));
                if (content instanceof PublicContent.Message message) {
                    finalAnswer |= message.content().equals(answer(marker));
                    var bytes = PublicContentCodec.messagePayload(message.content());
                    require(bytes.digest().equals(output.contentRef()) && bytes.byteLength() == output.byteLength(), "Message payload identity changed");
                } else if (content instanceof PublicContent.ToolResult tool) {
                    toolResults++;
                    require(tool.payload().structuredJson().orElseThrow().equals("{\"marker\":\"" + marker + "\"}"), "Typed Tool result changed");
                } else throw new AssertionError("Unexpected output kind");
                normalized.add(Map.of("kind", output.kind().name(), "contentRef", output.contentRef(), "byteLength", Long.toString(output.byteLength())));
            }
            cursor = cursor.orElseThrow().next(page);
        }
        require(toolResults == 1 && finalAnswer, "Original Tool result/final answer missing");
        return List.copyOf(normalized);
    }
    private static TurnResponse terminal(SessionHandle handle, TurnRef turn) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (true) {
            var result = await(handle.turn(turn));
            if (result.turn().progress().state() == TurnView.Progress.State.TERMINAL) return result;
            require(System.nanoTime() < until, "Local work did not settle within consumer bound");
            Thread.sleep(500); // Bounded small scenario; never discard or refresh fixed-cut identity.
        }
    }
    private static <T> List<T> concurrent(Supplier<CompletionStage<T>> work) throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(8);
        CountDownLatch ready = new CountDownLatch(8), go = new CountDownLatch(1);
        try {
            List<Future<T>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) results.add(workers.submit(() -> { ready.countDown(); require(go.await(10, TimeUnit.SECONDS), "Concurrent release timed out"); return await(work.get()); }));
            require(ready.await(10, TimeUnit.SECONDS), "Concurrent callers did not arrive"); go.countDown();
            List<T> values = new ArrayList<>();
            for (var future : results) values.add(future.get(20, TimeUnit.SECONDS));
            return List.copyOf(values);
        } finally { go.countDown(); workers.shutdownNow(); require(workers.awaitTermination(10, TimeUnit.SECONDS), "Consumer threads remain alive"); }
    }
    static void sameReceipt(CommandReceipt first, CommandReceipt second) {
        require(Arrays.equals(CommandReceiptCodec.encode(first).bytes(), CommandReceiptCodec.encode(second).bytes()), "Original receipt bytes changed");
    }
    private static void reject(CommandReply<?> reply, String code) {
        require(reply instanceof CommandReply.Rejected<?> rejected && rejected.error().code().equals(code), "Expected exact command rejection " + code);
    }
    private static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(CommandReply<R> reply) {
        require(reply instanceof CommandReply.Accepted<?>, "Command was not accepted"); return (CommandReply.Accepted<R>) reply;
    }
    private static <T> T await(CompletionStage<T> stage) throws Exception { return stage.toCompletableFuture().get(15, TimeUnit.SECONDS); }
    static void require(boolean condition, String message) { if (!condition) throw new IllegalStateException(message); }
}
