package io.github.ohyusu.longo.acp;

import io.github.ohyusu.longo.api.error.ErrorInfo;
import java.util.ArrayList;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.session.*;
import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class AcpSessionBindingTest {
    @Test
    void commonSessionOwnsHistoryAndOrderedInputAndOutputIdentity() throws Exception {
        var model = new SessionFixture.ImmediateModel();
        try (var fixture = new SessionFixture(model)) {
            var created = fixture.create(); var releases = new AtomicInteger(); var binding = created.bind(SessionFixture.stopped(releases));
            var outputs = new ArrayList<String>();
            var first = SessionFixture.projectPrompt(binding, List.of(MessageContent.text("first "), MessageContent.text("part")), SessionFixture.BOUND,
                    (id, text) -> outputs.add(id));
            var second = SessionFixture.projectPrompt(binding, List.of(MessageContent.text("followup")), SessionFixture.BOUND, (id, text) -> outputs.add(id));
            assertEquals(2, model.requests.size());
            var firstInput = model.requests.get(0).messages().stream().filter(m -> m.role() == MessageRole.USER).findFirst().orElseThrow();
            assertEquals(List.of(MessageContent.text("first "), MessageContent.text("part")), firstInput.content());
            assertTrue(model.requests.get(1).messages().stream().anyMatch(m -> m.role() == MessageRole.ASSISTANT && m.requireTextOnly().equals("answer-1")));
            assertNotEquals(first.turn().turnRef(), second.turn().turnRef());
            assertEquals(2, outputs.size());
            assertFalse(outputs.contains(first.turn().binding().executionRef().orElseThrow().id()));
            binding.close(SessionFixture.BOUND);
            assertEquals(1, releases.get());
            binding.close(SessionFixture.BOUND);
            assertEquals(1, releases.get());
        }
    }

    @Test
    void acceptedButUnconfirmedReplyIsReadByOriginalKeyWithoutResubmission() throws Exception {
        var model = new SessionFixture.ImmediateModel();
        try (var fixture = new SessionFixture(model)) {
            var created = fixture.create(); var submits = new AtomicInteger(); var lookups = new AtomicInteger();
            var key = new AtomicReference<CommandKey>();
            SessionHandle proxy = SessionFixture.intercept(created.handle(), (name, args) -> {
                if (name.equals("submit")) {
                    submits.incrementAndGet(); key.set((CommandKey) args[1]);
                    return created.handle().submit((SubmitRequest) args[0], (CommandKey) args[1]).thenApply(reply ->
                            CommandReply.AcceptanceUnconfirmed.of(reply.lookupRef(), CommandReply.AcceptanceUnconfirmed.Reason.TRANSPORT, Optional.empty()));
                }
                if (name.equals("command")) { lookups.incrementAndGet(); assertEquals(key.get(), args[0]); }
                return null;
            });
            var binding = new AcpSessionBinding(created.receipt(), proxy, SessionFixture.stopped(new AtomicInteger()));
            var result = SessionFixture.projectPrompt(binding, List.of(MessageContent.text("original")), SessionFixture.BOUND, (id, text) -> { });
            assertEquals(TurnView.Termination.Reason.COMPLETED, result.turn().progress().termination().orElseThrow().reason());
            assertEquals(1, submits.get()); assertTrue(lookups.get() >= 1); assertEquals(1, model.requests.size());
        }
    }

    @Test
    void cancellationBeforeReceiptWaitsForActualOperationExitNotCancelledFuture() throws Exception {
        try (var model = new SessionFixture.HeldModel(); var fixture = new SessionFixture(model)) {
            var created = fixture.create();
            var receipt = new CompletableFuture<CommandReply<CommandReceipt.TurnAccepted>>();
            var original = new AtomicReference<CommandReply.Accepted<CommandReceipt.TurnAccepted>>();
            var cancelTarget = new AtomicReference<TurnRef>();
            SessionHandle proxy = SessionFixture.intercept(created.handle(), (name, args) -> {
                if (name.equals("submit")) {
                    created.handle().submit((SubmitRequest) args[0], (CommandKey) args[1]).thenAccept(r -> original.set((CommandReply.Accepted<CommandReceipt.TurnAccepted>) r));
                    return receipt;
                }
                if (name.equals("cancelTurn")) cancelTarget.set((TurnRef) args[0]);
                return null;
            });
            var binding = new AcpSessionBinding(created.receipt(), proxy, new AcpSessionBinding.Resources() {
                public boolean awaitStopped(TurnResponse terminal, Duration bound) throws Exception { return model.physicallyExited.await(bound.toNanos(), TimeUnit.NANOSECONDS); }
                public void release() { }
            });
            var prompt = CompletableFuture.supplyAsync(() -> SessionFixture.projectPrompt(binding, List.of(MessageContent.text("held")), SessionFixture.BOUND, (id, text) -> { }));
            assertTrue(model.entered.await(5, TimeUnit.SECONDS));
            binding.cancel();
            assertNull(cancelTarget.get());
            receipt.complete(original.get());
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            while (cancelTarget.get() == null && System.nanoTime() < end) Thread.sleep(5);
            assertEquals(original.get().result().turnRef(), cancelTarget.get());
            while (!model.response.isDone() && System.nanoTime() < end) Thread.sleep(5);
            assertTrue(model.response.isDone(), "runtime cancelled its exposed provider future");
            assertEquals(1, model.physicallyExited.getCount(), "physical operation still has not exited");
            assertFalse(prompt.isDone(), "wrapper future cancellation is not exit proof");
            model.release.countDown();
            var result = prompt.get(5, TimeUnit.SECONDS);
            assertEquals(TurnView.Termination.Reason.FAILED, result.turn().progress().termination().orElseThrow().reason());
            assertEquals("model.cancelled-outcome-unknown", result.turn().progress().termination().orElseThrow().code().orElseThrow());
            assertTrue(result.cancellationApplied());
            binding.close(SessionFixture.BOUND);
        }
    }

    @Test
    void failedDrainKeepsClosingBindingAndCannotCloseSharedAppOwner() throws Exception {
        var model = new SessionFixture.ImmediateModel();
        try (var fixture = new SessionFixture(model)) {
            var created = fixture.create(); var stopped = new AtomicBoolean(); var released = new AtomicInteger();
            var binding = created.bind(new AcpSessionBinding.Resources() {
                public boolean awaitStopped(TurnResponse terminal, Duration remaining) { return stopped.get(); }
                public void release() { released.incrementAndGet(); }
            });
            assertThrows(AcpSessionBinding.Failure.class, () -> SessionFixture.projectPrompt(binding, List.of(MessageContent.text("first")), SessionFixture.BOUND, (id, text) -> { }));
            assertThrows(AcpSessionBinding.Failure.class, () -> binding.close(SessionFixture.BOUND));
            assertEquals(0, released.get());
            assertThrows(AcpSessionBinding.Failure.class, () -> SessionFixture.projectPrompt(binding, List.of(MessageContent.text("must not dispatch")), SessionFixture.BOUND, (id, text) -> { }));
            stopped.set(true); binding.close(SessionFixture.BOUND);
            assertEquals(1, released.get());
            var another = fixture.create().bind(SessionFixture.stopped(new AtomicInteger()));
            assertEquals(TurnView.Termination.Reason.COMPLETED, SessionFixture.projectPrompt(another, List.of(MessageContent.text("other Session")), SessionFixture.BOUND, (id, text) -> { }).turn().progress().termination().orElseThrow().reason());
            another.close(SessionFixture.BOUND);
            assertEquals(2, model.requests.size());
        }
    }

    @Test
    void completionWinsLateCancellationAndTheNextPromptRemainsIndependent() throws Exception {
        var model = new SessionFixture.ImmediateModel();
        try (var fixture = new SessionFixture(model)) {
            var created = fixture.create(); var cancels = new AtomicInteger();
            SessionHandle proxy = SessionFixture.intercept(created.handle(), (name, args) -> { if (name.equals("cancelTurn")) cancels.incrementAndGet(); return null; });
            var binding = new AcpSessionBinding(created.receipt(), proxy, SessionFixture.stopped(new AtomicInteger()));
            var first = SessionFixture.projectPrompt(binding, List.of(MessageContent.text("done")), SessionFixture.BOUND, (id, text) -> { });
            binding.cancel(); binding.cancel();
            var second = SessionFixture.projectPrompt(binding, List.of(MessageContent.text("next")), SessionFixture.BOUND, (id, text) -> { });
            assertEquals(0, cancels.get()); assertNotEquals(first.turn().turnRef(), second.turn().turnRef());
            assertEquals(TurnView.Termination.Reason.COMPLETED, second.turn().progress().termination().orElseThrow().reason());
            binding.close(SessionFixture.BOUND);
        }
    }
    @Test
    void unresolvedSubmitRemainsFencedAndCloseResolvesOnlyTheOriginalKey() throws Exception {
        var model = new SessionFixture.ImmediateModel();
        try (var fixture = new SessionFixture(model)) {
            var created = fixture.create(); var submissions = new AtomicInteger(); var originalKey = new AtomicReference<CommandKey>();
            var originalLookups = new AtomicInteger(); var releases = new AtomicInteger();
            SessionHandle proxy = SessionFixture.intercept(created.handle(), (name, args) -> {
                if (name.equals("submit")) {
                    submissions.incrementAndGet(); originalKey.set((CommandKey) args[1]);
                    created.handle().submit((SubmitRequest) args[0], (CommandKey) args[1]);
                    return new CompletableFuture<CommandReply<CommandReceipt.TurnAccepted>>();
                }
                if (name.equals("command") && args[0].equals(originalKey.get())) originalLookups.incrementAndGet();
                return null;
            });
            var binding = new AcpSessionBinding(created.receipt(), proxy, SessionFixture.stopped(releases));
            assertThrows(AcpSessionBinding.Failure.class, () -> SessionFixture.projectPrompt(binding, List.of(MessageContent.text("unknown admission")), Duration.ofMillis(100), (id,text)->{}));
            var blocked = assertThrows(AcpSessionBinding.Failure.class, () -> SessionFixture.projectPrompt(binding, List.of(MessageContent.text("must stay fenced")), SessionFixture.BOUND, (id,text)->{}));
            assertEquals("CONCURRENT_PROMPT", blocked.code);
            binding.close(SessionFixture.BOUND);
            assertEquals(1, submissions.get()); assertTrue(originalLookups.get() >= 1); assertEquals(1, releases.get());
        }
    }

    @Test
    void rejectedOwnCancelCannotBorrowAnotherCommandsAppliedCancellation() throws Exception {
        try (var model = new SessionFixture.HeldModel(); var fixture = new SessionFixture(model)) {
            var created = fixture.create(); var rejectedKey = new AtomicReference<CommandKey>();
            var turn = new AtomicReference<TurnRef>(); var rejected = new CountDownLatch(1);
            SessionHandle proxy = SessionFixture.intercept(created.handle(), (name, args) -> {
                if (name.equals("submit")) return created.handle().submit((SubmitRequest) args[0], (CommandKey) args[1]).thenApply(reply -> {
                    turn.set(((CommandReply.Accepted<CommandReceipt.TurnAccepted>)reply).result().turnRef()); return reply;
                });
                if (name.equals("cancelTurn")) {
                    rejectedKey.set((CommandKey) args[1]); rejected.countDown();
                    var error = ErrorInfo.of("CANCEL_DENIED", ErrorInfo.Phase.ADMIT,
                            ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT, List.of(), Optional.empty(),Optional.empty(),Optional.empty());
                    return CompletableFuture.completedFuture(CommandReply.Rejected.of(CommandLookupRef.of(created.handle().ref().scope(), rejectedKey.get()),error));
                }
                return null;
            });
            var binding = new AcpSessionBinding(created.receipt(), proxy, new AcpSessionBinding.Resources() {
                public boolean awaitStopped(TurnResponse response, Duration remaining) throws Exception { return model.physicallyExited.await(remaining.toNanos(), TimeUnit.NANOSECONDS); }
                public void release() { }
            });
            var pending = CompletableFuture.supplyAsync(() -> SessionFixture.projectPrompt(binding, List.of(MessageContent.text("held")),SessionFixture.BOUND,(id,text)->{}));
            assertTrue(model.entered.await(5,TimeUnit.SECONDS)); binding.cancel(); assertTrue(rejected.await(5,TimeUnit.SECONDS));
            SessionFixture.await(created.handle().cancelTurn(turn.get(),CommandKey.of("independent-host-cancel")));
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(4);
            while(!model.response.isCancelled()&&System.nanoTime()<until)Thread.sleep(2);
            assertTrue(model.response.isCancelled());
            model.release.countDown();
            var result = pending.get(5,TimeUnit.SECONDS);
            assertEquals("model.cancelled-outcome-unknown",result.turn().progress().termination().orElseThrow().code().orElseThrow());
            assertFalse(result.cancellationApplied(), "another control cannot prove adoption of this ACP notification");
            binding.close(SessionFixture.BOUND);
        }
    }

    @Test
    void expiredReservationIsKnownNotStartedAndCloseDoesNotLookUpItsSubmitKey() throws Exception {
        var model = new SessionFixture.ImmediateModel();
        try (var fixture = new SessionFixture(model)) {
            var created = fixture.create();
            var submits = new AtomicInteger();
            var lookups = new AtomicInteger();
            var key = new AtomicReference<CommandKey>();
            var handle = SessionFixture.intercept(created.handle(), (name, args) -> {
                if (name.equals("submit")) submits.incrementAndGet();
                if (name.equals("command") && args[0].equals(key.get())) lookups.incrementAndGet();
                return null;
            });
            var binding = new AcpSessionBinding(created.receipt(), handle, SessionFixture.stopped(new AtomicInteger()));
            var operation = binding.reserve(List.of(MessageContent.text("queued")), Duration.ofNanos(1));
            key.set(operation.submitKey);
            while (System.nanoTime() < operation.end) Thread.onSpinWait();
            try {
                var failed = assertThrows(AcpSessionBinding.Failure.class,
                        () -> binding.prompt(operation, (id, text) -> fail("No admitted output")));
                assertEquals("EXECUTION_NOT_STARTED", failed.code);
            } finally {
                binding.projected(null);
            }
            binding.close(SessionFixture.BOUND);
            assertEquals(0, submits.get());
            assertEquals(0, lookups.get());
            assertEquals(0, model.requests.size());
        }
    }

    @Test
    void closeWaitsForTheOriginalOutputProjectionCallback() throws Exception {
        try (var fixture = new SessionFixture(new SessionFixture.ImmediateModel())) {
            var outputEntered = new CountDownLatch(1); var releaseOutput = new CountDownLatch(1); var closeEntered=new CountDownLatch(1); var released = new AtomicInteger();
            var created=fixture.create();
            var proxy=SessionFixture.intercept(created.handle(),(name,args)->{if(name.equals("closeNewWork"))closeEntered.countDown();return null;});
            var binding = new AcpSessionBinding(created.receipt(),proxy,SessionFixture.stopped(released));
            var pending = CompletableFuture.supplyAsync(() -> SessionFixture.projectPrompt(binding, List.of(MessageContent.text("answer")), SessionFixture.BOUND, (id,text) -> {
                outputEntered.countDown(); try { if (!releaseOutput.await(5,TimeUnit.SECONDS)) throw new IllegalStateException("OUTPUT_GATE"); }
                catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new IllegalStateException(interrupted);}
            }));
            assertTrue(outputEntered.await(5,TimeUnit.SECONDS));
            var closing = CompletableFuture.runAsync(() -> binding.close(SessionFixture.BOUND));
            assertTrue(closeEntered.await(5,TimeUnit.SECONDS)); assertFalse(closing.isDone()); assertEquals(0,released.get());
            releaseOutput.countDown(); pending.get(5,TimeUnit.SECONDS); closing.get(5,TimeUnit.SECONDS); assertEquals(1,released.get());
        }
    }

}
