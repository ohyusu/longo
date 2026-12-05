package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.session.ChildDestination;
import io.github.ohyusu.longo.api.session.ChildSubmitRequest;
import io.github.ohyusu.longo.api.session.CommandKey;
import io.github.ohyusu.longo.api.session.CommandLookup;
import io.github.ohyusu.longo.api.session.CommandLookupRef;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.CommandReply;
import io.github.ohyusu.longo.api.session.CreateSessionRequest;
import io.github.ohyusu.longo.api.session.ParentScopeRef;
import io.github.ohyusu.longo.api.session.ParentScopeView;
import io.github.ohyusu.longo.api.session.SessionAccess;
import io.github.ohyusu.longo.api.session.SessionHandle;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.SubmitRequest;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class ChildSourceHandleOwnershipTest {
    private static final AtomicInteger IDS = new AtomicInteger();

    @Test
    void synchronousReadFailureClosesTheAcquiredSourceHandle() throws Exception {
        assertFailedRead(true, false, false);
    }

    @Test
    void synchronousReadFailureRemainsPrimaryWhenCloseAlsoFails() throws Exception {
        assertFailedRead(true, true, false);
    }

    @Test
    void asynchronousReadFailureRemainsPrimaryWhenCloseAlsoFails() throws Exception {
        assertFailedRead(false, true, false);
    }

    @Test
    void theSameReadAndCloseFailureDoesNotAttemptSelfSuppression() throws Exception {
        assertFailedRead(true, true, true);
    }

    @Test
    void successfulReadClosesOnlyItsBorrowedHandleAndRetainsTheOriginalWork() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.faults = new Faults(null, null, false);
            var observed = await(fixture.parentHandle.childWork(fixture.work));
            assertEquals(fixture.work, observed.workCommand());
            assertTrue(observed.delivery().isPresent());
            assertEquals(1, fixture.sourceReads.get());
            assertEquals(1, fixture.sourceCloses.get());
            assertNotNull(await(fixture.child.sessionAccess().creationScope()));
        }
    }

    @Test
    void closeFailureAfterSuccessfulReadIsStillReported() throws Exception {
        try (var fixture = new Fixture()) {
            var close = new IllegalStateException("close-canary");
            fixture.faults = new Faults(null, close, false);
            Throwable failure = failure(fixture.parentHandle.childWork(fixture.work));
            assertSame(close, failure);
            assertEquals(1, fixture.sourceReads.get());
            assertEquals(1, fixture.sourceCloses.get());
        }
    }

    private static void assertFailedRead(boolean synchronous, boolean closeFails, boolean sameFailure) throws Exception {
        try (var fixture = new Fixture()) {
            var read = new IllegalStateException("read-canary");
            var close = closeFails ? (sameFailure ? read : new IllegalStateException("close-canary")) : null;
            fixture.faults = new Faults(read, close, synchronous);
            Throwable failure = failure(fixture.parentHandle.childWork(fixture.work));
            assertAll(
                    () -> assertSame(read, failure),
                    () -> assertEquals(1, fixture.sourceReads.get()),
                    () -> assertEquals(1, fixture.sourceCloses.get()),
                    () -> assertArrayEquals(close == null || sameFailure ? new Throwable[0] : new Throwable[]{close},
                            read.getSuppressed()));
        }
    }

    private record Faults(RuntimeException read, RuntimeException close, boolean synchronous) {}

    private static final class Fixture implements AutoCloseable {
        final AtomicInteger sourceReads = new AtomicInteger();
        final AtomicInteger sourceCloses = new AtomicInteger();
        final ConcurrentLinkedQueue<SessionHandle> borrowedDelegates = new ConcurrentLinkedQueue<>();
        final CountDownLatch parentStarted = new CountDownLatch(1);
        final CompletableFuture<ModelResponse> parentResponse = new CompletableFuture<>();
        volatile Faults faults;
        HarnessAgent child;
        HarnessAgent parent;
        SessionHandle parentHandle;
        CommandRef work;

        Fixture() throws Exception {
            try {
                child = HarnessAgent.builder(Agent.builder().id("ownership-child").instructions("child")
                        .model(model(() -> CompletableFuture.completedFuture(answer()))).build(), AgentHarness.builder().build())
                .maxSessionUpdates(1)
                .maxSessionPauseCauses(1)
                .build();
                SessionAccess real = child.sessionAccess();
                SessionAccess source = new SessionAccess() {
                    @Override public CompletionStage<ParentScopeView> creationScope() { return real.creationScope(); }
                    @Override public CompletionStage<CommandReply<CommandReceipt.SessionCreated>>
                            createSession(ParentScopeRef scope, CreateSessionRequest request, CommandKey key) {
                        return real.createSession(scope, request, key);
                    }
                    @Override public CompletionStage<CommandLookup> creationCommand(CommandLookupRef lookup) {
                        return real.creationCommand(lookup);
                    }
                    @Override public SessionHandle session(SessionRef ref) {
                        SessionHandle delegate = real.session(ref);
                        Faults selected = faults;
                        if (selected == null) return delegate;
                        borrowedDelegates.add(delegate);
                        return (SessionHandle) Proxy.newProxyInstance(SessionHandle.class.getClassLoader(),
                                new Class<?>[]{SessionHandle.class}, (proxy, method, arguments) -> {
                            if (method.getName().equals("turn")) {
                                sourceReads.incrementAndGet();
                                if (selected.read() != null) {
                                    if (selected.synchronous()) throw selected.read();
                                    return CompletableFuture.failedFuture(selected.read());
                                }
                            }
                            if (method.getName().equals("close")) {
                                sourceCloses.incrementAndGet();
                                delegate.close();
                                if (selected.close() != null) throw selected.close();
                                return null;
                            }
                            try { return method.invoke(delegate, arguments); }
                            catch (InvocationTargetException failure) { throw failure.getCause(); }
                        });
                    }
                };
                var target = ChildSessionTarget.of("child", source,
                        ParentScopeRef.of(await(source.creationScope()).scope()),
                        CreateSessionRequest.defaults(), RunLimits.defaults());
                parent = HarnessAgent.builder(Agent.builder().id("ownership-parent").instructions("parent")
                        .model(model(() -> { parentStarted.countDown(); return parentResponse; })).build(), AgentHarness.builder().build())
                .maxSessionUpdates(1)
                .maxSessionPauseCauses(1)
                .children(new ChildSessionOptions(List.of(target), 2, 4))
                .build();
                SessionAccess access = parent.sessionAccess();
                var creation = accepted(await(access.createSession(
                        ParentScopeRef.of(await(access.creationScope()).scope()),
                        CreateSessionRequest.defaults(), CommandKey.of("parent-create"))));
                SessionRef parentRef = ((CommandReceipt.SessionCreated)
                        creation.result()).sessionRef();
                parentHandle = access.session(parentRef);
                var submitted = accepted(await(parentHandle.submit(SubmitRequest.text("parent work"),
                        CommandKey.of("parent-submit"))));
                TurnRef turn = ((CommandReceipt.TurnAccepted)
                        submitted.result()).turnRef();
                assertTrue(parentStarted.await(5, TimeUnit.SECONDS));
                work = accepted(await(parentHandle.submitChild(turn,
                        new ChildSubmitRequest(new ChildDestination.NewSession(target.ref()), SubmitRequest.text("child work")),
                        CommandKey.of("child-submit")))).commandRef();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (await(parentHandle.childWork(work)).delivery().isEmpty()) {
                    if (System.nanoTime() >= deadline) fail("Original child delivery did not settle");
                    Thread.sleep(2);
                }
            } catch (Exception | Error failure) {
                try { close(); }
                catch (Throwable cleanup) { if (cleanup != failure) failure.addSuppressed(cleanup); }
                throw failure;
            }
        }

        @Override public void close() {
            faults = null;
            borrowedDelegates.forEach(SessionHandle::close);
            parentResponse.complete(answer());
            try { if (parentHandle != null) parentHandle.close(); }
            finally {
                try { if (parent != null) parent.close(); }
                finally { if (child != null) child.close(); }
            }
        }
    }

    private static AgentModel model(Supplier<CompletionStage<ModelResponse>> response) {
        return new AgentModel() {
            @Override public String id() { return "ownership-model"; }
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> events) {
                return response.get();
            }
        };
    }

    private static ModelResponse answer() {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of("ownership-message-" + IDS.incrementAndGet()),
                "done", List.of()));
    }

    private static CommandReceipt accepted(CommandReply<?> reply) {
        assertInstanceOf(CommandReply.Accepted.class, reply);
        return ((CommandReply.Accepted<?>) reply).receipt();
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static Throwable failure(CompletionStage<?> stage) {
        var thrown = assertThrows(ExecutionException.class, () -> await(stage));
        Throwable result = thrown.getCause();
        while (result instanceof CompletionException && result.getCause() != null) result = result.getCause();
        return result;
    }
}
