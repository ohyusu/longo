package io.github.ohyusu.longo.acp;

import java.util.function.Consumer;
import java.util.function.Function;
import io.github.ohyusu.longo.api.session.CommandKey;
import io.github.ohyusu.longo.api.session.CommandLookup;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.ControlObservation;
import io.github.ohyusu.longo.api.session.SessionHandle;
import com.agentclientprotocol.sdk.client.AcpClient;
import com.agentclientprotocol.sdk.client.AcpSyncClient;
import com.agentclientprotocol.sdk.error.AcpErrorCodes;
import com.agentclientprotocol.sdk.json.TypeRef;
import com.agentclientprotocol.sdk.spec.AcpAgentTransport;
import com.agentclientprotocol.sdk.spec.AcpError;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import com.agentclientprotocol.sdk.test.InMemoryTransportPair;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;
import static org.junit.jupiter.api.Assertions.*;

class AcpProjectionAdmissionInteropTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    @TempDir Path workspace;

    @Test
    void visiblePromptReplyAllowsTheNextPromptBeforeWriterCompletionCallback() throws Exception {
        exercise(Scenario.NEXT_PROMPT);
    }

    @Test
    void closeWaitsForEarlierResponseScopeAfterTheNextPromptCompletes() throws Exception {
        exercise(Scenario.CLOSE_AFTER_SUCCESS);
    }

    @Test
    void failedEarlierResponseScopeCannotBecomeSuccessfulWireClose() throws Exception {
        exercise(Scenario.CLOSE_AFTER_FAILURE);
    }

    private void exercise(Scenario scenario) throws Exception {
        var model = new SessionFixture.ImmediateModel();
        var released = new AtomicInteger();
        var closeRequested = new CountDownLatch(1);
        var originalHandle = new AtomicReference<SessionHandle>();
        var originalCloseKey = new AtomicReference<CommandKey>();
        var caller = Executors.newSingleThreadExecutor();
        var transports = InMemoryTransportPair.create();
        var wire = new DelayedCompletionTransport(transports.agentTransport());
        try (var fixture = new SessionFixture(model);
                var server = new LongoAcpAgent(wire, (request, key) -> {
                    try {
                        var created = fixture.create(key);
                        originalHandle.set(created.handle());
                        var handle = SessionFixture.intercept(created.handle(), (method, args) -> {
                            if (method.equals("closeNewWork")) {
                                originalCloseKey.compareAndSet(null, (CommandKey) args[0]);
                                closeRequested.countDown();
                            }
                            return null;
                        });
                        return new AcpSessionBinding(created.receipt(), handle, SessionFixture.stopped(released));
                    } catch (Exception failed) {
                        throw new IllegalStateException(failed);
                    }
                }, 1, TIMEOUT)) {
            server.start();
            try (var client = AcpClient.sync(transports.clientTransport()).requestTimeout(TIMEOUT).build()) {
                try {
                    client.initialize();
                    String session = client.newSession(
                            new AcpSchema.NewSessionRequest(workspace.toString(), List.of())).sessionId();
                    var first = prompt(client, session, "first response");
                    assertEquals(AcpSchema.StopReason.END_TURN, first.stopReason());
                    assertFalse(wire.firstReplyCompletion.isDone(), "the real response is visible while its completion is withheld");

                    // The client waits only for its real first response, never an adapter-internal completion signal.
                    var second = assertDoesNotThrow(() -> prompt(client, session, "next response"),
                            "a completed native operation cannot remain an active admission merely because the writer callback is late");
                    assertEquals(AcpSchema.StopReason.END_TURN, second.stopReason());
                    assertEquals(2, model.requests.size());
                    assertNotNull(first.meta().get("longo.runId"));
                    assertNotEquals(first.meta().get("longo.runId"), second.meta().get("longo.runId"));
                    if (scenario == Scenario.NEXT_PROMPT) return;

                    var closing = caller.submit(() -> client.closeSession(new AcpSchema.CloseSessionRequest(session)));
                    assertTrue(closeRequested.await(5, TimeUnit.SECONDS));
                    assertCloseApplied(originalHandle.get(), originalCloseKey.get());
                    assertThrows(TimeoutException.class, () -> closing.get(250, TimeUnit.MILLISECONDS),
                            "wire close must still wait for the earlier response scope after another prompt has completed");
                    assertEquals(0, released.get());

                    if (scenario == Scenario.CLOSE_AFTER_SUCCESS) {
                        wire.firstReplyCompletion.complete(null);
                        assertNotNull(closing.get(5, TimeUnit.SECONDS));
                        assertEquals(1, released.get());
                    } else {
                        wire.firstReplyCompletion.completeExceptionally(
                                new IllegalStateException("controlled writer completion failure"));
                        var failure = assertThrows(ExecutionException.class, () -> closing.get(5, TimeUnit.SECONDS));
                        var protocol = assertInstanceOf(AcpError.class, failure.getCause());
                        assertEquals(AcpErrorCodes.INTERNAL_ERROR, protocol.getCode());
                        assertEquals(0, released.get(), "failed projection cannot authorize a successful wire close");
                    }
                } finally {
                    wire.firstReplyCompletion.complete(null);
                }
            }
        } finally {
            wire.firstReplyCompletion.complete(null);
            caller.shutdownNow();
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
            transports.closeGracefully().block(TIMEOUT);
        }
        assertEquals(1, released.get(), "direct disposal still releases owned resources after confirmed physical stop");
    }

    private static void assertCloseApplied(SessionHandle authority, CommandKey originalKey) throws Exception {
        assertNotNull(authority);
        assertNotNull(originalKey);
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (true) {
            long remaining = end - System.nanoTime();
            if (remaining <= 0) fail("The original close command did not become APPLIED");
            CommandLookup lookup = authority.command(originalKey).toCompletableFuture().get(remaining, TimeUnit.NANOSECONDS);
            if (lookup.status() == CommandLookup.Status.FOUND) {
                assertEquals(authority.ref().scope(), lookup.scope());
                var command = lookup.commandView().orElseThrow();
                assertEquals(CommandReceipt.Kind.CLOSE_NEW_WORK, command.receipt().kind());
                var application = command.control().orElseThrow().application();
                if (application.state() == ControlObservation.Application.State.APPLIED) return;
                assertNotEquals(ControlObservation.Application.State.NOT_APPLIED, application.state());
            }
            TimeUnit.NANOSECONDS.sleep(Math.min(TimeUnit.MILLISECONDS.toNanos(10), Math.max(0, end - System.nanoTime())));
        }
    }

    private static AcpSchema.PromptResponse prompt(AcpSyncClient client, String session, String text) {
        return client.prompt(new AcpSchema.PromptRequest(session, List.of(new AcpSchema.TextContent(text))));
    }

    private enum Scenario { NEXT_PROMPT, CLOSE_AFTER_SUCCESS, CLOSE_AFTER_FAILURE }

    /**
     * Sends through the real public transport first, then asynchronously withholds only its completion.
     * It neither occupies a handler worker nor delays the client's actual response.
     */
    private static final class DelayedCompletionTransport implements AcpAgentTransport {
        private final AcpAgentTransport delegate;
        private final AtomicReference<Object> firstPromptRequestId = new AtomicReference<>();
        private final CompletableFuture<Void> firstReplyCompletion = new CompletableFuture<>();

        private DelayedCompletionTransport(AcpAgentTransport delegate) { this.delegate = delegate; }

        public Mono<Void> start(Function<Mono<AcpSchema.JSONRPCMessage>,
                Mono<AcpSchema.JSONRPCMessage>> handler) {
            return delegate.start(incoming -> incoming.flatMap(message -> {
                if (message instanceof AcpSchema.JSONRPCRequest request && "session/prompt".equals(request.method())) {
                    firstPromptRequestId.compareAndSet(null, request.id());
                }
                return handler.apply(Mono.just(message));
            }));
        }

        public Mono<Void> sendMessage(AcpSchema.JSONRPCMessage message) {
            Mono<Void> actual = delegate.sendMessage(message);
            if (message instanceof AcpSchema.JSONRPCResponse response
                    && Objects.equals(response.id(), firstPromptRequestId.get())) {
                return actual.then(Mono.fromFuture(firstReplyCompletion, true));
            }
            return actual;
        }

        public Mono<Void> closeGracefully() { return delegate.closeGracefully(); }
        public Mono<Void> awaitTermination() { return delegate.awaitTermination(); }
        public <T> T unmarshalFrom(Object value, TypeRef<T> type) { return delegate.unmarshalFrom(value, type); }
        public void setExceptionHandler(Consumer<Throwable> handler) { delegate.setExceptionHandler(handler); }
        public List<Integer> protocolVersions() { return delegate.protocolVersions(); }
    }
}
