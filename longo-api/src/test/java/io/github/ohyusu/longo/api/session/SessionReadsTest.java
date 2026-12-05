package io.github.ohyusu.longo.api.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.content.MessageContent;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(10)
class SessionReadsTest {
    private static final Instant AT = Instant.parse("2026-11-18T00:00:00Z");
    private static final SessionRef SESSION = SessionRef.of("scope", "session");
    private static final TurnRef TURN = TurnRef.of(SESSION, "turn");
    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private static final String DIGEST = "sha256:" + "a".repeat(64);

    @Test
    void returnsOriginalTerminalFactsWithoutPromotingFailedVerificationOrUnknownEffects() throws Exception {
        var response = response(TURN, terminal(), 0, TurnView.Verification.failed(DIGEST, AT));
        var handle = handle((method, args) -> CompletableFuture.completedFuture(response));
        assertThat(SessionReads.awaitTerminal(handle, TURN, TIMEOUT)).isSameAs(response);
        assertThat(response.turn().verification().state()).isEqualTo(TurnView.Verification.State.FAILED);
        assertThat(response.turn().effects().unknown()).isEqualTo(1);
        assertThat(response.turn().publication()).isEmpty();
    }

    @Test
    void pollsOriginalTurnUntilTerminalWithoutReadingModelProgress() throws Exception {
        var terminal = response(TURN, terminal(), 0, TurnView.Verification.pending());
        AtomicInteger reads = new AtomicInteger();
        var handle = handle((method, args) -> {
            assertThat(method).isEqualTo("turn");
            assertThat(args[0]).isEqualTo(TURN);
            return CompletableFuture.completedFuture(reads.incrementAndGet() == 1
                    ? response(TURN, TurnView.Progress.queued(), 0, TurnView.Verification.pending()) : terminal);
        });
        assertThat(SessionReads.awaitTerminal(handle, TURN, TIMEOUT)).isSameAs(terminal);
        assertThat(reads).hasValue(2);
    }

    @Test
    void timeoutNeverCompletesCancelsOrReplacesTheOriginalRead() {
        var pending = new CompletableFuture<TurnResponse>();
        AtomicInteger reads = new AtomicInteger();
        var handle = handle((method, args) -> {
            assertThat(method).isEqualTo("turn");
            reads.incrementAndGet();
            return pending;
        });
        assertThatThrownBy(() -> SessionReads.awaitTerminal(handle, TURN, Duration.ofMillis(20)))
                .isInstanceOf(TimeoutException.class);
        assertThat(reads).hasValue(1);
        assertThat(pending).isNotDone();
        assertThat(pending.complete(response(TURN, terminal(), 0, TurnView.Verification.notRequested()))).isTrue();
    }

    @Test
    void interruptionDetachesOnlyTheCallerAndLeavesOriginalStageUsable() throws Exception {
        var pending = new CompletableFuture<TurnResponse>();
        var entered = new CountDownLatch(1);
        var failure = new AtomicReference<Throwable>();
        var handle = handle((method, args) -> {
            assertThat(method).isEqualTo("turn");
            entered.countDown();
            return pending;
        });
        Thread caller = new Thread(() -> {
            try {
                SessionReads.awaitTerminal(handle, TURN, TIMEOUT);
            } catch (Throwable problem) {
                failure.set(problem);
            }
        });
        caller.start();
        try {
            assertThat(entered.await(1, TimeUnit.SECONDS)).isTrue();
            caller.interrupt();
            caller.join(2000);
            assertThat(caller.isAlive()).isFalse();
            assertThat(failure.get()).isInstanceOf(InterruptedException.class);
            assertThat(pending).isNotDone();
        } finally {
            caller.interrupt();
            pending.complete(response(TURN, terminal(), 0, TurnView.Verification.notRequested()));
            caller.join(2000);
        }
    }

    @Test
    void aMethodReturningAfterTheCumulativeDeadlineDoesNotBecomeSuccessful() {
        var handle = handle((method, args) -> {
            Thread.sleep(40);
            return CompletableFuture.completedFuture(response(TURN, terminal(), 0, TurnView.Verification.notRequested()));
        });
        assertThatThrownBy(() -> SessionReads.awaitTerminal(handle, TURN, Duration.ofMillis(20)))
                .isInstanceOf(TimeoutException.class);
    }

    @Test
    void failedReadIsPropagatedWithoutAutomaticRetry() {
        var cause = new IllegalStateException("authority unavailable");
        AtomicInteger reads = new AtomicInteger();
        var handle = handle((method, args) -> {
            reads.incrementAndGet();
            return CompletableFuture.failedFuture(cause);
        });
        assertThatThrownBy(() -> SessionReads.awaitTerminal(handle, TURN, TIMEOUT))
                .isInstanceOf(ExecutionException.class).hasCause(cause);
        assertThat(reads).hasValue(1);
    }

    @Test
    void refusesForeignSessionBeforeAnyReadAndForeignTurnBeforeReturning() {
        var handle = handle((method, args) -> {
            throw new AssertionError("Unexpected authority read");
        });
        assertThatThrownBy(() -> SessionReads.awaitTerminal(handle,
                TurnRef.of(SessionRef.of("other-scope", "session"), "turn"), TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class);
        var foreign = response(TurnRef.of(SESSION, "other-turn"), terminal(), 0, TurnView.Verification.notRequested());
        assertThatThrownBy(() -> SessionReads.awaitTerminal(
                handle((method, args) -> CompletableFuture.completedFuture(foreign)), TURN, TIMEOUT))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void readsEveryMessagePartAtTheOriginalCutAndRetainsOriginalOutputIdentities() throws Exception {
        var observed = response(TURN, terminal(), 3, TurnView.Verification.notRequested());
        var first = output("first", 20);
        var second = output("second", 30);
        var tool = OutputRef.of("tool", OutputRef.Kind.TOOL_RESULT, DIGEST, 999, "application/json");
        var pages = List.of(page(observed, List.of(tool, first), "next"), page(observed, List.of(second), null));
        AtomicInteger index = new AtomicInteger();
        List<PublicMaterialRef> materialReads = new ArrayList<>();
        var handle = handle((method, args) -> {
            if (method.equals("outputs")) {
                var cursor = (OutputCursor) args[0];
                assertThat(cursor.turnRef()).isEqualTo(TURN);
                assertThat(cursor.readCut()).isSameAs(observed.readCut());
                return CompletableFuture.completedFuture(pages.get(index.getAndIncrement()));
            }
            assertThat(method).isEqualTo("content");
            var ref = (PublicMaterialRef) args[0];
            materialReads.add(ref);
            assertThat(((ContentReadOptions) args[1]).maxBytes()).isEqualTo((int) ref.expectedByteLength().orElseThrow());
            return CompletableFuture.completedFuture(PublicContent.Message.of(ref,
                    List.of(MessageContent.text("one"), MessageContent.text("two"))));
        });
        var result = SessionReads.messages(handle, observed, TIMEOUT);
        assertThat(result).hasSize(2);
        assertThat(result.get(0).output()).isSameAs(first);
        assertThat(result.get(1).output()).isSameAs(second);
        assertThat(result.get(0).message().content()).containsExactly(MessageContent.text("one"), MessageContent.text("two"));
        assertThat(materialReads).hasSize(2);
        assertThatThrownBy(() -> result.clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void rejectsForeignPageCutBeforeReadingAnyMaterial() {
        var observed = response(TURN, terminal(), 1, TurnView.Verification.notRequested());
        var wrongCut = ReadCut.of("scope", 8, "view", AT);
        var wrong = OutputPage.of("outputs", wrongCut, List.of(output("one", 10)), Optional.empty());
        assertThatThrownBy(() -> SessionReads.messages(pagesOnly(wrong), observed, TIMEOUT))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsDuplicateIdsAcrossPagesBeforeReadingMaterial() {
        var observed = response(TURN, terminal(), 2, TurnView.Verification.notRequested());
        var repeated = output("one", 10);
        assertThatThrownBy(() -> SessionReads.messages(
                pagesOnly(page(observed, List.of(repeated), "next"), page(observed, List.of(repeated), null)),
                observed, TIMEOUT)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsMissingAndExcessOutputsRelativeToTheOriginalCut() {
        var observed = response(TURN, terminal(), 1, TurnView.Verification.notRequested());
        assertThatThrownBy(() -> SessionReads.messages(pagesOnly(page(observed, List.of(), null)), observed, TIMEOUT))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> SessionReads.messages(
                pagesOnly(page(observed, List.of(output("one", 10), output("two", 10)), null)), observed, TIMEOUT))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void rejectsCursorCyclesAndBoundsEmptyContinuationPages() {
        var observed = response(TURN, terminal(), 0, TurnView.Verification.notRequested());
        assertThatThrownBy(() -> SessionReads.messages(
                pagesOnly(page(observed, List.of(), "outputs")), observed, TIMEOUT))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> SessionReads.messages(
                pagesOnly(page(observed, List.of(), "next"), page(observed, List.of(), "third")),
                observed, TIMEOUT, new SessionReads.MessageReadLimits(2, 1, 100)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aggregateMaterialBudgetFailsBeforeAnyContentRead() {
        var observed = response(TURN, terminal(), 2, TurnView.Verification.notRequested());
        assertThatThrownBy(() -> SessionReads.messages(
                pagesOnly(page(observed, List.of(output("one", 60), output("two", 60)), null)),
                observed, TIMEOUT, new SessionReads.MessageReadLimits(1, 2, 100)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void outputBudgetRejectsBeforePagingAndPerMaterialCeilingRejectsBeforeDisclosure() {
        var observed = response(TURN, terminal(), 2, TurnView.Verification.notRequested());
        assertThatThrownBy(() -> SessionReads.messages(
                handle((method, args) -> { throw new AssertionError("Unexpected read"); }),
                observed, TIMEOUT, new SessionReads.MessageReadLimits(1, 1, 100)))
                .isInstanceOf(IllegalArgumentException.class);
        var one = response(TURN, terminal(), 1, TurnView.Verification.notRequested());
        assertThatThrownBy(() -> SessionReads.messages(pagesOnly(page(one,
                List.of(output("large", 16_777_217)), null)), one, TIMEOUT,
                new SessionReads.MessageReadLimits(1, 1, Long.MAX_VALUE)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refusesSubstitutedContentAndDoesNotTreatMissingOutputAsACompletionClaim() throws Exception {
        var observed = response(TURN, terminal(), 1, TurnView.Verification.notRequested());
        var handle = handle((method, args) -> CompletableFuture.completedFuture(method.equals("outputs")
                ? page(observed, List.of(output("one", 10)), null)
                : PublicContent.Message.of(PublicMaterialRef.of("sha256:" + "b".repeat(64),
                        PublicMaterialRef.Kind.MESSAGE, 10), List.of())));
        assertThatThrownBy(() -> SessionReads.messages(handle, observed, TIMEOUT))
                .isInstanceOf(IllegalStateException.class);
        var empty = response(TURN, TurnView.Progress.queued(), 0, TurnView.Verification.pending());
        assertThat(SessionReads.messages(pagesOnly(page(empty, List.of(), null)), empty, TIMEOUT)).isEmpty();
        assertThat(empty.turn().progress().state()).isEqualTo(TurnView.Progress.State.QUEUED);
    }

    @Test
    void materialReadTimeoutLeavesTheOriginalStageAndHandleUntouched() {
        var observed = response(TURN, terminal(), 1, TurnView.Verification.notRequested());
        var pending = new CompletableFuture<PublicContent>();
        var handle = handle((method, args) -> method.equals("outputs")
                ? CompletableFuture.completedFuture(page(observed, List.of(output("one", 10)), null)) : pending);
        assertThatThrownBy(() -> SessionReads.messages(handle, observed, Duration.ofMillis(20)))
                .isInstanceOf(TimeoutException.class);
        assertThat(pending).isNotDone();
    }

    private static SessionHandle pagesOnly(OutputPage... pages) {
        AtomicInteger page = new AtomicInteger();
        return handle((method, args) -> {
            assertThat(method).isEqualTo("outputs");
            return CompletableFuture.completedFuture(pages[page.getAndIncrement()]);
        });
    }

    private static SessionHandle handle(Read read) {
        return (SessionHandle) Proxy.newProxyInstance(SessionHandle.class.getClassLoader(),
                new Class<?>[]{SessionHandle.class}, (proxy, method, args) -> {
                    if (method.getName().equals("ref")) return SESSION;
                    if (!List.of("turn", "outputs", "content").contains(method.getName())) {
                        throw new AssertionError("Helper attempted non-read operation: " + method.getName());
                    }
                    return read.call(method.getName(), args);
                });
    }

    @FunctionalInterface
    private interface Read {
        Object call(String method, Object[] args) throws Exception;
    }

    private static TurnView.Progress terminal() {
        return TurnView.Progress.terminal(TurnView.Termination.of(
                TurnView.Termination.Reason.COMPLETED, AT, Optional.empty(), Optional.empty()));
    }

    private static TurnResponse response(TurnRef turn, TurnView.Progress progress, long count,
            TurnView.Verification verification) {
        var binding = progress.state() == TurnView.Progress.State.QUEUED ? TurnView.Binding.unbound()
                : TurnView.Binding.bound(AT, 1, TurnView.ExecutionRef.local("execution"));
        return TurnResponse.of(ReadCut.of("scope", 7, "view", AT), TurnView.of(turn,
                CommandRef.of("scope", "submit"), 7, AT, binding, progress,
                TurnView.OutputCollection.of(count, "outputs"),
                TurnView.EffectCollection.of(TurnView.EffectCollection.Coverage.PARTIAL, 0, 0, 1, 0, "effects"),
                verification, TurnView.Delivery.notRequested()));
    }

    private static OutputRef output(String id, long bytes) {
        return OutputRef.of(id, OutputRef.Kind.MESSAGE, DIGEST, bytes, "application/json");
    }

    private static OutputPage page(TurnResponse observation, List<OutputRef> outputs, String next) {
        return OutputPage.of("outputs", observation.readCut(), outputs, Optional.ofNullable(next));
    }
}
