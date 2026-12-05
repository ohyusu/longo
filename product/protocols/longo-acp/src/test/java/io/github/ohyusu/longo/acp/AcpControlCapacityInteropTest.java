package io.github.ohyusu.longo.acp;

import io.github.ohyusu.longo.api.session.TurnView;
import java.util.function.Consumer;
import java.util.function.Function;
import io.github.ohyusu.longo.api.session.TurnResponse;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;
import static org.junit.jupiter.api.Assertions.*;

class AcpControlCapacityInteropTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    @TempDir Path workspace;

    @Test
    void occupiedCloseRejectsBeforeFencingAnotherSessionAndDoesNotBlockCancellation() throws Exception {
        var firstModel = new SessionFixture.HeldModel();
        var secondModel = new SessionFixture.HeldModel();
        var firstStopped = new CountDownLatch(1);
        var secondStopped = new CountDownLatch(1);
        var firstTerminal = new AtomicReference<TurnResponse>();
        var secondTerminal = new AtomicReference<TurnResponse>();
        var firstReleased = new AtomicInteger();
        var secondReleased = new AtomicInteger();
        var opens = new AtomicInteger();
        var callers = Executors.newFixedThreadPool(3);
        var transports = InMemoryTransportPair.create();
        var wire = new ObservedTransport(transports.agentTransport());
        try (firstModel; secondModel;
                var firstFixture = new SessionFixture(firstModel);
                var secondFixture = new SessionFixture(secondModel);
                var server = new LongoAcpAgent(wire, (request, key) -> {
                    try {
                        if (opens.getAndIncrement() == 0) {
                            return firstFixture.create(key).bind(
                                    resources(firstModel, firstStopped, firstTerminal, firstReleased));
                        }
                        return secondFixture.create(key).bind(
                                resources(secondModel, secondStopped, secondTerminal, secondReleased));
                    } catch (Exception failed) {
                        throw new IllegalStateException(failed);
                    }
                }, 2, TIMEOUT)) {
            try {
                server.start();
                try (var client = AcpClient.sync(transports.clientTransport()).requestTimeout(TIMEOUT).build()) {
                    try {
                        client.initialize();
                        String firstSession = client.newSession(
                                new AcpSchema.NewSessionRequest(workspace.toString(), List.of())).sessionId();
                        String secondSession = client.newSession(
                                new AcpSchema.NewSessionRequest(workspace.toString(), List.of())).sessionId();
                        wire.secondSession.set(secondSession);
                        assertEquals(2, opens.get());

                        var firstPrompt = callers.submit(() -> prompt(client, firstSession, "first owned operation"));
                        assertTrue(firstModel.entered.await(5, TimeUnit.SECONDS));
                        var firstClose = callers.submit(
                                () -> client.closeSession(new AcpSchema.CloseSessionRequest(firstSession)));
                        assertTrue(firstStopped.await(5, TimeUnit.SECONDS),
                                "the first close has cancelled its original turn and is waiting for physical exit");
                        assertNotEquals(TurnView.Termination.Reason.COMPLETED,
                                firstTerminal.get().turn().progress().termination().orElseThrow().reason());
                        assertEquals(1, firstModel.physicallyExited.getCount());
                        assertFalse(firstClose.isDone());

                        var capacity = assertThrows(AcpError.class,
                                () -> client.closeSession(new AcpSchema.CloseSessionRequest(secondSession)));
                        assertEquals(AcpErrorCodes.INTERNAL_ERROR, capacity.getCode());
                        Object rejectedId = wire.capacityRequestId.get();
                        assertNotNull(rejectedId);
                        var replies = wire.responses.stream().filter(reply -> Objects.equals(reply.id(), rejectedId)).toList();
                        assertEquals(1, replies.size(), "the rejected original JSON-RPC request has exactly one response");
                        assertNull(replies.get(0).result());
                        assertEquals(AcpErrorCodes.INTERNAL_ERROR, replies.get(0).error().code());
                        assertEquals("CONTROL_CAPACITY", replies.get(0).error().message());

                        var secondPrompt = callers.submit(() -> prompt(client, secondSession, "still admissible"));
                        assertTrue(secondModel.entered.await(5, TimeUnit.SECONDS),
                                "capacity rejection must happen before fencing this Session");
                        client.cancel(new AcpSchema.CancelNotification(secondSession));
                        assertTrue(secondStopped.await(5, TimeUnit.SECONDS),
                                "cancellation reaches the original turn while another close owns the control permit");
                        assertNotEquals(TurnView.Termination.Reason.COMPLETED,
                                secondTerminal.get().turn().progress().termination().orElseThrow().reason());
                        assertEquals(1, secondModel.physicallyExited.getCount());
                        assertFalse(secondPrompt.isDone(), "a terminal wrapper cannot confirm physical stop");
                        assertFalse(firstClose.isDone(), "the other original operation remains owned");
                        assertEquals(0, firstReleased.get());
                        assertEquals(0, secondReleased.get());

                        secondModel.release.countDown();
                        assertEquals(AcpSchema.StopReason.CANCELLED, secondPrompt.get(5, TimeUnit.SECONDS).stopReason());
                        firstModel.release.countDown();
                        assertEquals(AcpSchema.StopReason.CANCELLED, firstPrompt.get(5, TimeUnit.SECONDS).stopReason());
                        assertNotNull(firstClose.get(5, TimeUnit.SECONDS));
                        assertEquals(1, firstReleased.get());

                        assertNotNull(client.closeSession(new AcpSchema.CloseSessionRequest(secondSession)));
                        assertEquals(1, secondReleased.get(), "a later legitimate close uses the released control permit");
                    } finally {
                        firstModel.release.countDown();
                        secondModel.release.countDown();
                    }
                }
            } finally {
                firstModel.release.countDown();
                secondModel.release.countDown();
            }
        } finally {
            firstModel.release.countDown();
            secondModel.release.countDown();
            callers.shutdownNow();
            assertTrue(callers.awaitTermination(5, TimeUnit.SECONDS));
            transports.closeGracefully().block(TIMEOUT);
        }
    }

    private static AcpSessionBinding.Resources resources(SessionFixture.HeldModel model, CountDownLatch stopped,
            AtomicReference<TurnResponse> terminal, AtomicInteger released) {
        return new AcpSessionBinding.Resources() {
            public boolean awaitStopped(TurnResponse original, Duration remaining) throws Exception {
                terminal.compareAndSet(null, original);
                stopped.countDown();
                return model.physicallyExited.await(remaining.toNanos(), TimeUnit.NANOSECONDS);
            }
            public void release() { released.incrementAndGet(); }
        };
    }

    private static AcpSchema.PromptResponse prompt(AcpSyncClient client, String session, String text) {
        return client.prompt(new AcpSchema.PromptRequest(session, List.of(new AcpSchema.TextContent(text))));
    }

    /** Observes the official transport; it does not route, synthesize or delay any protocol message. */
    private static final class ObservedTransport implements AcpAgentTransport {
        private final AcpAgentTransport delegate;
        private final AtomicReference<String> secondSession = new AtomicReference<>();
        private final AtomicReference<Object> capacityRequestId = new AtomicReference<>();
        private final List<AcpSchema.JSONRPCResponse> responses = new CopyOnWriteArrayList<>();

        private ObservedTransport(AcpAgentTransport delegate) { this.delegate = delegate; }

        public Mono<Void> start(Function<Mono<AcpSchema.JSONRPCMessage>,
                Mono<AcpSchema.JSONRPCMessage>> handler) {
            return delegate.start(incoming -> incoming.flatMap(message -> {
                if (message instanceof AcpSchema.JSONRPCRequest request && "session/close".equals(request.method())) {
                    var close = delegate.unmarshalParams(request.params(), new TypeRef<AcpSchema.CloseSessionRequest>() { });
                    if (Objects.equals(secondSession.get(), close.sessionId())) capacityRequestId.compareAndSet(null, request.id());
                }
                return handler.apply(Mono.just(message));
            }));
        }

        public Mono<Void> sendMessage(AcpSchema.JSONRPCMessage message) {
            if (message instanceof AcpSchema.JSONRPCResponse response) responses.add(response);
            return delegate.sendMessage(message);
        }

        public Mono<Void> closeGracefully() { return delegate.closeGracefully(); }
        public Mono<Void> awaitTermination() { return delegate.awaitTermination(); }
        public <T> T unmarshalFrom(Object value, TypeRef<T> type) { return delegate.unmarshalFrom(value, type); }
        public void setExceptionHandler(Consumer<Throwable> handler) { delegate.setExceptionHandler(handler); }
        public List<Integer> protocolVersions() { return delegate.protocolVersions(); }
    }
}
