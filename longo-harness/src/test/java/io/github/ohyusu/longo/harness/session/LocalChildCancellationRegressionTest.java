package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import java.util.stream.Collectors;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises cancellation through original Session authorities without completing child work first. */
class LocalChildCancellationRegressionTest {
    private static final AtomicInteger MESSAGES = new AtomicInteger();

    @Test
    void parentCancellationReachesAllRunningChildrenWhileTheirObservationsAreBlocked() throws Exception {
        try (var fixture = new Fixture(4, true, false)) {
            TurnRef parent = fixture.start();
            List<CommandReceipt> work = new ArrayList<>();
            for (int i = 0; i < 4; i++) work.add(fixture.admit(parent, "work-" + i));
            assertTrue(fixture.observationEntered.await(5, TimeUnit.SECONDS),
                    "All four original child observations must occupy the adapter before cancellation");

            fixture.parent.cancel(parent.turnId(), "cancel-parent");

            assertTrue(fixture.cancelEntered.await(5, TimeUnit.SECONDS),
                    "Child cancellation must be delivered before blocked observations are released");
            assertEquals(4, fixture.cancelCalls.get());
            assertEquals(fixture.submittedTurns, fixture.cancelledTurns);
            assertEquals(work.stream()
                    .map(value -> "child-cancel-" + value.commandRef().commandId())
                    .collect(Collectors.toSet()), fixture.cancelKeys);
            assertEquals(4, fixture.creates.get());
            assertEquals(4, fixture.submits.get());
            for (var item : work) {
                var view = fixture.parent.childWork.observe(item.commandRef());
                assertEquals(ChildSettlementRequest.Disposition.NOT_ADOPTED,
                        view.settlement().orElseThrow().disposition());
                assertTrue(view.adoption().isEmpty());
            }
            assertNotNull(await(fixture.child.sessionAccess().creationScope()));
        }
    }

    @Test
    void lateOriginalSubmitAcknowledgementTriggersTheOriginalChildCancellation() throws Exception {
        try (var fixture = new Fixture(1, false, true)) {
            TurnRef parent = fixture.start();
            var work = fixture.admit(parent, "work");
            var originalSubmission = await(fixture.originalSubmitReply);
            assertTrue(fixture.parent.childWork.observe(work.commandRef()).submission().isEmpty());

            // Occupy the three remaining bridge slots. Releasing exactly one worker makes
            // the original implementation process cancelParent's queued task before marker.
            CountDownLatch blockersEntered = new CountDownLatch(3);
            fixture.runtime.execute(() -> {
                blockersEntered.countDown();
                gate(fixture.releaseOneBridge);
                return null;
            });
            for (int i = 0; i < 2; i++) fixture.runtime.execute(() -> {
                blockersEntered.countDown();
                gate(fixture.releaseOtherBridges);
                return null;
            });
            assertTrue(blockersEntered.await(5, TimeUnit.SECONDS));

            fixture.parent.cancel(parent.turnId(), "cancel-parent");
            CompletableFuture<Void> marker = fixture.runtime.execute(() -> null);
            fixture.releaseOneBridge.countDown();
            await(marker);
            assertEquals(0, fixture.cancelCalls.get(),
                    "No original child Turn receipt has yet been disclosed to the adapter");

            fixture.delayedSubmitReply.complete(originalSubmission);

            assertTrue(fixture.cancelEntered.await(5, TimeUnit.SECONDS),
                    "The late original SUBMIT receipt must wake the already requested cancellation");
            assertEquals(1, fixture.cancelCalls.get());
            assertEquals(Set.of("child-cancel-" + work.commandRef().commandId()), fixture.cancelKeys);
            assertEquals(fixture.submittedTurns, fixture.cancelledTurns);
            assertEquals(1, fixture.creates.get());
            assertEquals(1, fixture.submits.get());
            var view = fixture.parent.childWork.observe(work.commandRef());
            assertEquals(((CommandReply.Accepted<?>) originalSubmission).receipt(),
                    view.submission().orElseThrow());
            assertEquals(ChildSettlementRequest.Disposition.NOT_ADOPTED,
                    view.settlement().orElseThrow().disposition());
            assertTrue(view.adoption().isEmpty());
            assertNotNull(await(fixture.child.sessionAccess().creationScope()));
        }
    }

    @Test
    void originalSubmitAcknowledgementAfterBusinessDeadlineStillDispatchesCancellation() throws Exception {
        var clock = new MutableClock(Instant.now().truncatedTo(ChronoUnit.MICROS).plusNanos(123));
        try (var fixture = new Fixture(1, false, true, false, false, clock)) {
            TurnRef parent = fixture.start();
            var work = fixture.admit(parent, "work");
            var originalSubmission = await(fixture.originalSubmitReply);
            assertTrue(fixture.delayedSubmitReply.observerAttached.await(5, TimeUnit.SECONDS));
            Instant businessDeadline = fixture.parent.childWork.observe(work.commandRef()).deadline();

            var occupied = new CountDownLatch(2);
            for (int i = 0; i < 2; i++) fixture.runtime.executeControl(() -> {
                occupied.countDown();
                gate(fixture.releaseControlWorkers);
                return CompletableFuture.completedFuture(null);
            }, Duration.ofSeconds(30));
            assertTrue(occupied.await(5, TimeUnit.SECONDS));
            fixture.parent.cancel(parent.turnId(), "cancel-parent");

            synchronized (fixture.parent.lock) {
                clock.set(businessDeadline.plusSeconds(1));
                // Pin receipt retention to this completing thread. The awakened bridge
                // cannot win the claim and postpone control scheduling past the sentinel.
                fixture.delayedSubmitReply.complete(originalSubmission);
            }
            CompletableFuture<Void> sentinel = fixture.runtime.executeControl(
                    () -> CompletableFuture.completedFuture(null), Duration.ofMillis(1));
            var expiry = assertThrows(ExecutionException.class, () -> await(sentinel));
            assertEquals("CHILD_CONTROL_DEADLINE_EXCEEDED",
                    ((SessionCommandRejectedException) expiry.getCause()).code());
            // The runtime has one deadline executor. An earlier 1 ms cancellation
            // timer must have run before this later sentinel; no sleep or scheduler race.
            fixture.releaseControlWorkers.countDown();

            assertTrue(fixture.cancelEntered.await(5, TimeUnit.SECONDS),
                    "A late original receipt still needs cleanup control after the business deadline");
            assertEquals(1, fixture.cancelCalls.get());
            assertEquals(Set.of("child-cancel-" + work.commandRef().commandId()), fixture.cancelKeys);
            assertEquals(Set.of(businessDeadline), fixture.submittedDeadlines);
            assertEquals(1, fixture.creates.get());
            assertEquals(1, fixture.submits.get());
            var view = fixture.parent.childWork.observe(work.commandRef());
            assertEquals(businessDeadline, view.deadline());
            assertEquals(((CommandReply.Accepted<?>) originalSubmission).receipt(),
                    view.submission().orElseThrow());
            assertEquals(ChildSettlementRequest.Disposition.NOT_ADOPTED,
                    view.settlement().orElseThrow().disposition());
            assertTrue(view.adoption().isEmpty());
            assertFalse(fixture.hasEvent("child.cancel-deadline-exceeded"));
        }
    }

    @Test
    void unfinishedControlStagesKeepTheirAllowanceAndQuotaRejectionIsObserved() throws Exception {
        try (var fixture = new Fixture(1, true, false)) {
            TurnRef parent = fixture.start();
            var work = fixture.admit(parent, "work");
            assertTrue(fixture.observationEntered.await(5, TimeUnit.SECONDS));
            var entered = new CountDownLatch(ChildSessionRuntime.CONTROL_CAPACITY);
            List<CompletableFuture<Void>> originalStages = new ArrayList<>();
            List<CompletableFuture<Void>> observations = new ArrayList<>();
            for (int i = 0; i < ChildSessionRuntime.CONTROL_CAPACITY; i++) {
                var original = new CompletableFuture<Void>();
                originalStages.add(original);
                observations.add(fixture.runtime.executeControl(() -> {
                    entered.countDown();
                    return original;
                }, Duration.ofSeconds(30)));
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS),
                    "Asynchronous operations must release workers while retaining their allowance");
            for (var observation : observations) observation.cancel(false);
            assertTrue(originalStages.stream().noneMatch(CompletableFuture::isCancelled));

            fixture.parent.cancel(parent.turnId(), "cancel-parent");

            assertEquals(Optional.of("CHILD_CONTROL_CAPACITY"),
                    fixture.parent.childWork.observe(work.commandRef()).failureCode());
            assertEquals(0, fixture.cancelCalls.get());
            assertTrue(fixture.hasEvent("child.cancel-control-capacity"));
            originalStages.forEach(original -> original.complete(null));
        }
    }

    @Test
    void lostCancellationAcknowledgementQueriesTheOriginalKeyAndRetainsTheHandleUntilLookupEnds() throws Exception {
        try (var fixture = new Fixture(1, true, false, true, false)) {
            TurnRef parent = fixture.start();
            var work = fixture.admit(parent, "work");
            assertTrue(fixture.observationEntered.await(5, TimeUnit.SECONDS));

            fixture.parent.cancel(parent.turnId(), "cancel-parent");
            CommandLookup original = await(fixture.originalCancelLookup);
            var command = original.commandView().orElseThrow();
            String expectedKey = "child-cancel-" + work.commandRef().commandId();
            assertEquals(Set.of(expectedKey), fixture.cancelLookupKeys);
            assertEquals(0, fixture.cancelHandleCloses.get(),
                    "The borrowed cancellation handle must remain attached through its original lookup");
            assertEquals(Optional.of("CHILD_CANCEL_ADMISSION_UNCONFIRMED"),
                    fixture.parent.childWork.observe(work.commandRef()).failureCode());

            fixture.delayedCancelLookup.complete(original);

            assertTrue(fixture.cancelHandleDetached.await(5, TimeUnit.SECONDS));
            assertEquals(1, fixture.cancelHandleCloses.get());
            assertTrue(fixture.hasEvent("child.cancel-accepted"));
            assertTrue(fixture.hasEvent("child.cancel-observed-"
                    + command.control().orElseThrow().application().state().name().toLowerCase(Locale.ROOT)));
            assertEquals(1, fixture.cancelCalls.get());
            assertEquals(1, fixture.creates.get());
            assertEquals(1, fixture.submits.get());
            assertEquals(Set.of(expectedKey), fixture.cancelKeys);
            assertNotNull(await(fixture.child.sessionAccess().creationScope()));
        }
    }

    @Test
    void ownerCloseDetachesControlObservationButRetainsALateOriginalAcknowledgement() throws Exception {
        try (var fixture = new Fixture(1, true, false, false, true)) {
            TurnRef parent = fixture.start();
            var work = fixture.admit(parent, "work");
            assertTrue(fixture.observationEntered.await(5, TimeUnit.SECONDS));
            fixture.parent.cancel(parent.turnId(), "cancel-parent");
            var original = await(fixture.originalCancelReply);

            fixture.runtime.close();

            assertFalse(fixture.delayedCancelReply.isCancelled());
            assertTrue(fixture.cancelHandleDetached.await(5, TimeUnit.SECONDS));
            assertNotNull(await(fixture.child.sessionAccess().creationScope()));
            assertFalse(fixture.hasEvent("child.cancel-accepted"));

            fixture.delayedCancelReply.complete(original);

            assertTrue(fixture.hasEvent("child.cancel-accepted"));
            assertEquals(1, fixture.cancelCalls.get());
            assertTrue(fixture.cancelLookupKeys.isEmpty(),
                    "Late facts may refine history after close without starting another authority read");
            var view = fixture.parent.childWork.observe(work.commandRef());
            assertTrue(view.adoption().isEmpty());
            assertEquals(ChildSettlementRequest.Disposition.NOT_ADOPTED,
                    view.settlement().orElseThrow().disposition());
        }
    }

    @Test
    void blockedBorrowedDetachDoesNotDelayAnotherControlDeadline() throws Exception {
        try (var fixture = new Fixture(1, true, false, false, true)) {
            fixture.blockCancelHandleClose.set(true);
            TurnRef parent = fixture.start();
            fixture.admit(parent, "work");
            assertTrue(fixture.observationEntered.await(5, TimeUnit.SECONDS));
            fixture.parent.cancel(parent.turnId(), "cancel-parent");
            await(fixture.originalCancelReply);

            try {
                // The original cancellation observation expires after its own 10 second
                // budget. The legal borrowed close waits only for a local resource.
                assertTrue(fixture.cancelHandleCloseEntered.await(15, TimeUnit.SECONDS));
                var original = new CompletableFuture<Void>();
                var later = fixture.runtime.executeControl(() -> original, Duration.ofMillis(1));
                var expiry = assertThrows(ExecutionException.class,
                        () -> later.get(1, TimeUnit.SECONDS),
                        "One borrowed detach must not occupy the shared deadline executor");
                assertEquals("CHILD_CONTROL_DEADLINE_EXCEEDED",
                        ((SessionCommandRejectedException) expiry.getCause()).code());
                assertFalse(original.isCancelled());
                assertFalse(fixture.delayedCancelReply.isCancelled());
            } finally {
                fixture.releaseCancelHandleClose.countDown();
            }
        }
    }

    @Test
    void blockedBorrowedDetachDoesNotTrapCloseBeforeItsExitBudget() throws Exception {
        try (var fixture = new Fixture(1, true, false, false, true)) {
            fixture.blockCancelHandleClose.set(true);
            TurnRef parent = fixture.start();
            fixture.admit(parent, "work");
            assertTrue(fixture.observationEntered.await(5, TimeUnit.SECONDS));
            fixture.parent.cancel(parent.turnId(), "cancel-parent");
            await(fixture.originalCancelReply);

            var closed = new CompletableFuture<Void>();
            var closingThread = new Thread(() -> {
                try {
                    fixture.runtime.close();
                    closed.complete(null);
                } catch (Throwable failure) {
                    closed.completeExceptionally(failure);
                }
            }, "child-close-regression");
            closingThread.setDaemon(true);
            closingThread.start();
            try {
                assertTrue(fixture.cancelHandleCloseEntered.await(5, TimeUnit.SECONDS));
                var failure = assertThrows(ExecutionException.class,
                        () -> closed.get(7, TimeUnit.SECONDS),
                        "Owner close must report unconfirmed local cleanup within its exit budget");
                assertInstanceOf(IllegalStateException.class, failure.getCause());
                assertFalse(fixture.delayedCancelReply.isCancelled());
                assertEquals(1, fixture.cancelCalls.get());
                assertNotNull(await(fixture.child.sessionAccess().creationScope()));
            } finally {
                fixture.releaseCancelHandleClose.countDown();
                closingThread.join(TimeUnit.SECONDS.toMillis(8));
            }
        }
    }

    @Test
    void completedControlsKeepTheirAllowanceUntilCompletionCallbacksExit() throws Exception {
        try (var fixture = new Fixture(1, false, false)) {
            var entered = new CountDownLatch(ChildSessionRuntime.CONTROL_CAPACITY);
            var release = new CountDownLatch(1);
            List<CompletableFuture<Void>> originals = new ArrayList<>();
            for (int i = 0; i < ChildSessionRuntime.CONTROL_CAPACITY; i++) {
                var original = new CompletableFuture<Void>();
                originals.add(original);
                fixture.runtime.executeControl(() -> original, Duration.ofSeconds(30),
                        (value, failure) -> {
                            entered.countDown();
                            gateLocalDetach(release);
                        });
            }
            var completingThread = new Thread(
                    () -> originals.forEach(original -> original.complete(null)), "child-completion-regression");
            completingThread.setDaemon(true);
            completingThread.start();
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTrue(originals.stream().allMatch(CompletableFuture::isDone));
                var excess = fixture.runtime.executeControl(
                        () -> CompletableFuture.completedFuture(null), Duration.ofSeconds(30));
                var rejection = assertThrows(ExecutionException.class, () -> await(excess));
                assertEquals("CHILD_CONTROL_CAPACITY",
                        ((SessionCommandRejectedException) rejection.getCause()).code());
            } finally {
                release.countDown();
                completingThread.join(TimeUnit.SECONDS.toMillis(8));
            }
        }
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(8, TimeUnit.SECONDS);
    }

    private static void gate(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) throw new AssertionError("Unreleased test barrier");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CompletionException(interrupted);
        }
    }

    private static void gateLocalDetach(CountDownLatch latch) {
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try {
            while (true) {
                try {
                    if (!latch.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS))
                        throw new AssertionError("Unreleased local detach barrier");
                    return;
                } catch (InterruptedException pending) {
                    // A Host may finish a local resource detach despite an interrupt.
                    // The fixture still has a finite guard and is always released in finally.
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private static ModelResponse answer() {
        return ModelResponse.completed(AgentMessage.assistant(
                MessageId.of("cancel-regression-" + MESSAGES.incrementAndGet()), "done", List.of()));
    }

    private static AgentModel model(
            BiFunction<ModelRequest, ModelCallContext, CompletionStage<ModelResponse>> response) {
        return new AgentModel() {
            @Override public String id() { return "child-cancel-regression"; }
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            @Override public CompletionStage<ModelResponse> generate(
                    ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> events) {
                return response.apply(request, context);
            }
        };
    }

    private static final class ObservedFuture<T> extends CompletableFuture<T> {
        final CountDownLatch observerAttached = new CountDownLatch(1);
        @Override public CompletableFuture<T> whenComplete(BiConsumer<? super T, ? super Throwable> action) {
            var result = super.whenComplete(action);
            observerAttached.countDown();
            return result;
        }
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;
        private final ZoneId zone;
        MutableClock(Instant initial) { this(new AtomicReference<>(initial), ZoneOffset.UTC); }
        private MutableClock(AtomicReference<Instant> now, ZoneId zone) { this.now=now;this.zone=zone; }
        void set(Instant value) { now.set(value); }
        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId value) { return new MutableClock(now, value); }
        @Override public Instant instant() { return now.get(); }
    }

    private static final class Fixture implements AutoCloseable {
        final Clock parentClock;
        final Set<Instant> submittedDeadlines = ConcurrentHashMap.newKeySet();
        final CountDownLatch releaseControlWorkers = new CountDownLatch(1);
        final AtomicInteger creates = new AtomicInteger();
        final AtomicInteger submits = new AtomicInteger();
        final AtomicInteger cancelCalls = new AtomicInteger();
        final AtomicInteger cancelHandleCloses = new AtomicInteger();
        final AtomicBoolean blockCancelHandleClose = new AtomicBoolean();
        final CountDownLatch cancelHandleCloseEntered = new CountDownLatch(1);
        final CountDownLatch releaseCancelHandleClose = new CountDownLatch(1);
        final CountDownLatch cancelHandleDetached = new CountDownLatch(1);
        final Set<String> cancelLookupKeys = ConcurrentHashMap.newKeySet();
        final CompletableFuture<CommandLookup> originalCancelLookup = new CompletableFuture<>();
        final CompletableFuture<CommandLookup> delayedCancelLookup = new CompletableFuture<>();
        final CompletableFuture<CommandReply<CommandReceipt.TurnTargeted>>
                originalCancelReply = new CompletableFuture<>();
        final CompletableFuture<CommandReply<CommandReceipt.TurnTargeted>>
                delayedCancelReply = new CompletableFuture<>();
        final Set<TurnRef> submittedTurns = ConcurrentHashMap.newKeySet();
        final Set<TurnRef> cancelledTurns = ConcurrentHashMap.newKeySet();
        final Set<String> cancelKeys = ConcurrentHashMap.newKeySet();
        final Set<SessionRef> observingSessions = ConcurrentHashMap.newKeySet();
        final Queue<CompletableFuture<ModelResponse>> childResponses = new ConcurrentLinkedQueue<>();
        final CompletableFuture<ModelResponse> parentResponse = new CompletableFuture<>();
        final CountDownLatch parentEntered = new CountDownLatch(1);
        final CountDownLatch observationEntered;
        final CountDownLatch cancelEntered;
        final CountDownLatch releaseObservations = new CountDownLatch(1);
        final CountDownLatch releaseOneBridge = new CountDownLatch(1);
        final CountDownLatch releaseOtherBridges = new CountDownLatch(1);
        final CompletableFuture<CommandReply<CommandReceipt.TurnAccepted>>
                originalSubmitReply = new CompletableFuture<>();
        final ObservedFuture<CommandReply<CommandReceipt.TurnAccepted>>
                delayedSubmitReply = new ObservedFuture<>();
        final HarnessAgent child;
        final ChildSessionTarget target;
        final ChildSessionRuntime runtime;
        final AgentSession parent;

        Fixture(int children, boolean blockObservations, boolean delaySubmitAck) throws Exception {
            this(children, blockObservations, delaySubmitAck, false, false);
        }

        Fixture(int children, boolean blockObservations, boolean delaySubmitAck,
                boolean failCancelAck, boolean holdCancelAck) throws Exception {
            this(children, blockObservations, delaySubmitAck, failCancelAck, holdCancelAck, Clock.systemUTC());
        }

        Fixture(int children, boolean blockObservations, boolean delaySubmitAck,
                boolean failCancelAck, boolean holdCancelAck, Clock parentClock) throws Exception {
            this.parentClock = parentClock;
            observationEntered = new CountDownLatch(children);
            cancelEntered = new CountDownLatch(children);
            child = HarnessAgent.builder(Agent.builder().id("child-cancel-target").instructions("child")
                    .model(model((request, context) -> {
                        var response = new CompletableFuture<ModelResponse>();
                        childResponses.add(response);
                        return response;
                    })).build(), AgentHarness.builder().build())
                .maxSessionUpdates(8)
                .maxSessionPauseCauses(8)
                .build();
            SessionAccess real = child.sessionAccess();
            SessionAccess intercepted = new SessionAccess() {
                @Override public CompletionStage<ParentScopeView> creationScope() { return real.creationScope(); }
                @Override public CompletionStage<CommandReply<CommandReceipt.SessionCreated>>
                        createSession(ParentScopeRef scope, CreateSessionRequest request, CommandKey key) {
                    creates.incrementAndGet();
                    return real.createSession(scope, request, key);
                }
                @Override public CompletionStage<CommandLookup> creationCommand(CommandLookupRef lookup) {
                    return real.creationCommand(lookup);
                }
                @Override public SessionHandle session(SessionRef reference) {
                    SessionHandle handle = real.session(reference);
                    AtomicBoolean cancellationHandle = new AtomicBoolean();
                    return (SessionHandle) Proxy.newProxyInstance(SessionHandle.class.getClassLoader(),
                            new Class<?>[]{SessionHandle.class}, (proxy, method, arguments) -> {
                                if (method.getName().equals("turn") && blockObservations) {
                                    if (observingSessions.add(reference)) observationEntered.countDown();
                                    gate(releaseObservations);
                                }
                                if (method.getName().equals("cancelTurn")) {
                                    cancellationHandle.set(true);
                                    cancelledTurns.add((TurnRef) arguments[0]);
                                    cancelKeys.add(((CommandKey) arguments[1]).value());
                                    cancelCalls.incrementAndGet();
                                    cancelEntered.countDown();
                                }
                                if (method.getName().equals("close") && cancellationHandle.get()
                                        && blockCancelHandleClose.get()) {
                                    cancelHandleCloseEntered.countDown();
                                    gateLocalDetach(releaseCancelHandleClose);
                                }
                                Object result;
                                try {
                                    result = method.invoke(handle, arguments);
                                } catch (InvocationTargetException failure) {
                                    throw failure.getCause();
                                }
                                if (method.getName().equals("close") && cancellationHandle.compareAndSet(true, false)) {
                                    cancelHandleCloses.incrementAndGet();
                                    cancelHandleDetached.countDown();
                                }
                                if (method.getName().equals("cancelTurn")) {
                                    @SuppressWarnings("unchecked")
                                    var cancellation = (CompletionStage<CommandReply<CommandReceipt.TurnTargeted>>) result;
                                    cancellation.whenComplete((reply, failure) -> {
                                        if (failure != null) originalCancelReply.completeExceptionally(failure);
                                        else originalCancelReply.complete(reply);
                                    });
                                    if (holdCancelAck) return delayedCancelReply;
                                    if (failCancelAck) return cancellation.thenCompose(ignored ->
                                            CompletableFuture.failedFuture(new IllegalStateException("Cancellation ACK lost")));
                                }
                                if (method.getName().equals("command")
                                        && ((CommandKey) arguments[0]).value().startsWith("child-cancel-")) {
                                    cancelLookupKeys.add(((CommandKey) arguments[0]).value());
                                    @SuppressWarnings("unchecked")
                                    var lookup = (CompletionStage<CommandLookup>) result;
                                    lookup.whenComplete((value, failure) -> {
                                        if (failure != null) originalCancelLookup.completeExceptionally(failure);
                                        else originalCancelLookup.complete(value);
                                    });
                                    if (failCancelAck) return delayedCancelLookup;
                                }
                                if (method.getName().equals("submit")) {
                                    submits.incrementAndGet();
                                    ((SubmitRequest) arguments[0]).deadline().ifPresent(submittedDeadlines::add);
                                    @SuppressWarnings("unchecked")
                                    var submission = (CompletionStage<CommandReply<CommandReceipt.TurnAccepted>>) result;
                                    submission.whenComplete((reply, failure) -> {
                                        if (failure != null) {
                                            originalSubmitReply.completeExceptionally(failure);
                                        } else {
                                            if (reply instanceof CommandReply.Accepted<?> accepted) {
                                                submittedTurns.add(((CommandReceipt.TurnAccepted)
                                                        accepted.receipt().result()).turnRef());
                                            }
                                            originalSubmitReply.complete(reply);
                                        }
                                    });
                                    if (delaySubmitAck) return delayedSubmitReply;
                                }
                                return result;
                            });
                }
            };
            target = ChildSessionTarget.of("other", intercepted,
                    ParentScopeRef.of(await(intercepted.creationScope()).scope()),
                    CreateSessionRequest.defaults(), RunLimits.defaults());
            runtime = new ChildSessionRuntime(new ChildSessionOptions(List.of(target), 4, 8));
            parent = new AgentSession(Agent.builder().id("child-cancel-parent").instructions("parent")
                    .model(model((request, context) -> {
                        parentEntered.countDown();
                        return parentResponse;
                    })).build(), AgentHarness.builder().build(),
                    AgentRunnerOptions.builder().clock(parentClock).build(), 8);
            parent.bindPublic("cancel-incarnation", "cancel-parent-assembly", parent.actor,
                    LocalProfiles.create("cancel-incarnation", 8, 8, 262144, 2, 2, 4, 8));
            parent.childWork = new LocalChildWork(parent, runtime);
        }

        TurnRef start() throws Exception {
            SubmitRequest request = SubmitRequest.of(List.of(MessageContent.text("work")),
                    Optional.empty(), Optional.empty(), OptionalLong.empty(), Optional.of(parentClock.instant().plusSeconds(60).truncatedTo(ChronoUnit.MICROS)));
            var receipt = parent.submit(request, "parent", parent.actor, () -> {}, () -> {});
            assertTrue(parentEntered.await(5, TimeUnit.SECONDS));
            return ((CommandReceipt.TurnAccepted) receipt.result()).turnRef();
        }

        CommandReceipt admit(TurnRef turn, String key) {
            return parent.childWork.submit(turn, new ChildSubmitRequest(
                    new ChildDestination.NewSession(target.ref()), SubmitRequest.text("child goal")),
                    key, parent.actor, () -> {});
        }

        boolean hasEvent(String type) {
            synchronized (parent.lock) { return parent.events.stream().anyMatch(event -> event.type().equals(type)); }
        }

        @Override public void close() {
            releaseCancelHandleClose.countDown();
            releaseControlWorkers.countDown();
            releaseObservations.countDown();
            releaseOneBridge.countDown();
            releaseOtherBridges.countDown();
            if (originalSubmitReply.isDone() && !originalSubmitReply.isCompletedExceptionally())
                delayedSubmitReply.complete(originalSubmitReply.join());
            if (originalCancelReply.isDone() && !originalCancelReply.isCompletedExceptionally())
                delayedCancelReply.complete(originalCancelReply.join());
            if (originalCancelLookup.isDone() && !originalCancelLookup.isCompletedExceptionally())
                delayedCancelLookup.complete(originalCancelLookup.join());
            parentResponse.complete(answer());
            childResponses.forEach(response -> response.complete(answer()));
            try {
                parent.close();
            } finally {
                try { runtime.close(); } finally { child.close(); }
            }
        }
    }
}
