package io.github.ohyusu.longo.acp;

import com.agentclientprotocol.sdk.error.AcpCapabilityException;
import com.agentclientprotocol.sdk.json.TypeRef;
import com.agentclientprotocol.sdk.spec.AcpAgentTransport;
import io.github.ohyusu.longo.api.session.TurnResponse;
import io.github.ohyusu.longo.api.session.TurnView;
import java.util.Collections;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import io.github.ohyusu.longo.api.message.MessageRole;
import com.agentclientprotocol.sdk.client.AcpClient;
import com.agentclientprotocol.sdk.client.AcpSyncClient;
import com.agentclientprotocol.sdk.error.AcpErrorCodes;
import com.agentclientprotocol.sdk.spec.AcpError;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import com.agentclientprotocol.sdk.test.InMemoryTransportPair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import reactor.core.scheduler.Schedulers;
import static org.junit.jupiter.api.Assertions.*;

class LongoAcpAgentInteropTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    @TempDir Path workspace;

    @Test
    void officialClientProjectsOneCommonSessionHistoryAndIsolatesAnother() throws Exception {
        var model = new SessionFixture.ImmediateModel(); var releases = new AtomicInteger();
        var transports = InMemoryTransportPair.create();
        List<AcpSchema.SessionNotification> updates = new CopyOnWriteArrayList<>();
        try (var fixture = new SessionFixture(model);
                var server = new LongoAcpAgent(transports.agentTransport(), (request, key) -> {
                    assertEquals(workspace, request.workingDirectory());
                    try { return fixture.create(key).bind(SessionFixture.stopped(releases)); }
                    catch (Exception failed) { throw new IllegalStateException(failed); }
                }, 2, TIMEOUT)) {
            server.start();
            try (var client = AcpClient.sync(transports.clientTransport()).requestTimeout(TIMEOUT).sessionUpdateHandler(updates::add).build()) {
                var init = client.initialize();
                assertEquals(1, init.protocolVersion()); assertFalse(init.agentCapabilities().loadSession());
                assertNotNull(init.agentCapabilities().sessionCapabilities().close());
                assertNull(init.agentCapabilities().sessionCapabilities().additionalDirectories());
                assertFalse(init.agentCapabilities().promptCapabilities().image());
                var a = client.newSession(new AcpSchema.NewSessionRequest(workspace.toString(), List.of()));
                var b = client.newSession(new AcpSchema.NewSessionRequest(workspace.toString(), List.of()));
                assertNotEquals(a.sessionId(), b.sessionId());
                assertEquals(AcpSchema.StopReason.END_TURN, prompt(client, a.sessionId(), "first").stopReason());
                assertEquals(AcpSchema.StopReason.END_TURN, prompt(client, b.sessionId(), "independent").stopReason());
                assertEquals(AcpSchema.StopReason.END_TURN, prompt(client, a.sessionId(), "followup").stopReason());
                assertEquals(3, updates.size());
                assertFalse(model.requests.get(1).messages().stream().anyMatch(m -> m.role() == MessageRole.ASSISTANT));
                assertTrue(model.requests.get(2).messages().stream().anyMatch(m -> m.role() == MessageRole.ASSISTANT && m.requireTextOnly().equals("answer-1")));
                client.closeSession(new AcpSchema.CloseSessionRequest(a.sessionId()));
                assertEquals(1, releases.get());
                var error = assertThrows(AcpError.class, () -> prompt(client, a.sessionId(), "closed"));
                assertEquals(AcpErrorCodes.RESOURCE_NOT_FOUND, error.getCode());
                assertEquals(AcpSchema.StopReason.END_TURN, prompt(client, b.sessionId(), "still open").stopReason());
                client.closeSession(new AcpSchema.CloseSessionRequest(b.sessionId())); assertEquals(2, releases.get());
            }
        } finally { transports.closeGracefully().block(TIMEOUT); }
    }

    @Test
    void untrustedMcpAndAdditionalRootsAreRejectedBeforeFactoryAndDoNotConsumeCapacity() throws Exception {
        var transports = InMemoryTransportPair.create(); var opens = new AtomicInteger();
        try (var fixture = new SessionFixture(new SessionFixture.ImmediateModel());
                var server = new LongoAcpAgent(transports.agentTransport(), (request, key) -> {
                    opens.incrementAndGet();
                    try { return fixture.create(key).bind(SessionFixture.stopped(new AtomicInteger())); }
                    catch (Exception failed) { throw new IllegalStateException(failed); }
                }, 1, TIMEOUT)) {
            server.start();
            try (var client = AcpClient.sync(transports.clientTransport()).requestTimeout(TIMEOUT).build()) {
                client.initialize();
                var mcp = new AcpSchema.McpServerStdio("not-executed", "/bin/sh", List.of("-c", "exit 1"), List.of());
                assertEquals(AcpErrorCodes.INVALID_PARAMS, assertThrows(AcpError.class, () -> client.newSession(new AcpSchema.NewSessionRequest(workspace.toString(), List.of(mcp)))).getCode());
                assertThrows(AcpCapabilityException.class, () -> client.newSession(new AcpSchema.NewSessionRequest(workspace.toString(), List.of(), List.of(workspace.resolve("other").toString()))));
                assertEquals(0, opens.get());
                var a = client.newSession(new AcpSchema.NewSessionRequest(workspace.toString(), List.of()));
                assertEquals(1, opens.get()); client.closeSession(new AcpSchema.CloseSessionRequest(a.sessionId()));
            }
        } finally { transports.closeGracefully().block(TIMEOUT); }
    }

    @Test
    void invalidContentIsRejectedBeforeCommonSubmitAndProvider() throws Exception {
        var model = new SessionFixture.ImmediateModel(); var transports = InMemoryTransportPair.create();
        try (var fixture = new SessionFixture(model);
                var server = new LongoAcpAgent(transports.agentTransport(), (request, key) -> {
                    try { return fixture.create(key).bind(SessionFixture.stopped(new AtomicInteger())); }
                    catch (Exception failed) { throw new IllegalStateException(failed); }
                }, 1, TIMEOUT)) {
            server.start();
            try (var client = AcpClient.sync(transports.clientTransport()).requestTimeout(TIMEOUT).build()) {
                client.initialize(); var a = client.newSession(new AcpSchema.NewSessionRequest(workspace.toString(), List.of()));
                assertThrows(AcpError.class, () -> prompt(client, a.sessionId(), "  "));
                assertThrows(AcpError.class, () -> client.prompt(new AcpSchema.PromptRequest(a.sessionId(), Collections.nCopies(257, new AcpSchema.TextContent("x")))));
                assertEquals(0, model.requests.size());
                assertEquals(AcpSchema.StopReason.END_TURN, prompt(client, a.sessionId(), "valid").stopReason());
                client.closeSession(new AcpSchema.CloseSessionRequest(a.sessionId()));
            }
        } finally { transports.closeGracefully().block(TIMEOUT); }
    }

    @Test
    void cancellationBeforeSdkHandlerStartsDoesNotSubmitOrAffectTheNextPrompt() throws Exception {
        var model = new SessionFixture.ImmediateModel();
        var transports = InMemoryTransportPair.create();
        var submissions = new AtomicInteger();
        var handlerOrder = new AtomicInteger();
        var promptQueued = new CountDownLatch(1);
        var releasePrompt = new CountDownLatch(1);
        var cancellationHandled = new CountDownLatch(1);
        var caller = Executors.newSingleThreadExecutor();
        String hook = "acp-cancel-before-handler";
        try (var fixture = new SessionFixture(model);
                var server = new LongoAcpAgent(observeCancellation(transports.agentTransport(), cancellationHandled), (request, key) -> {
                    try {
                        var created = fixture.create(key);
                        var handle = SessionFixture.intercept(created.handle(), (name, args) -> {
                            if (name.equals("submit")) submissions.incrementAndGet();
                            return null;
                        });
                        return new AcpSessionBinding(created.receipt(), handle, SessionFixture.stopped(new AtomicInteger()));
                    } catch (Exception failed) { throw new IllegalStateException(failed); }
                }, 1, TIMEOUT)) {
            server.start();
            try (var client = AcpClient.sync(transports.clientTransport()).requestTimeout(TIMEOUT).build()) {
                client.initialize();
                String session = client.newSession(new AcpSchema.NewSessionRequest(workspace.toString(), List.of())).sessionId();
                // Gate the actual blocking callable, after initialization, before it can submit.
                // The same public scheduler hook covers the SDK handler and the edge-owned worker.
                Schedulers.onScheduleHook(hook, task -> () -> {
                    if (!task.getClass().getName().endsWith("CallableSubscribeOnSubscription")) {
                        task.run();
                        return;
                    }
                    int order = handlerOrder.incrementAndGet();
                    if (order == 1) {
                        promptQueued.countDown();
                        try {
                            if (!releasePrompt.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("Prompt gate timed out");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                    }
                    task.run();
                });
                var pending = caller.submit(() -> prompt(client, session, "cancel before submit"));
                assertTrue(promptQueued.await(5, TimeUnit.SECONDS));
                assertEquals(0, submissions.get());
                client.cancel(new AcpSchema.CancelNotification(session));
                assertTrue(cancellationHandled.await(5, TimeUnit.SECONDS),
                        "the original notification handler ran while the prompt handler was still gated");
                assertFalse(pending.isDone());
                assertEquals(0, submissions.get());
                releasePrompt.countDown();
                var cancelled = pending.get(5, TimeUnit.SECONDS);
                assertEquals(AcpSchema.StopReason.CANCELLED, cancelled.stopReason());
                assertEquals(0, submissions.get(), "a latched cancellation before admission must not dispatch SUBMIT");
                assertEquals(0, model.requests.size());
                assertTrue(cancelled.meta() == null || cancelled.meta().isEmpty());
                Schedulers.resetOnScheduleHook(hook);
                assertEquals(AcpSchema.StopReason.END_TURN, prompt(client, session, "independent next prompt").stopReason());
                assertEquals(1, submissions.get());
                assertEquals(1, model.requests.size());
                client.closeSession(new AcpSchema.CloseSessionRequest(session));
            }
        } finally {
            releasePrompt.countDown();
            Schedulers.resetOnScheduleHook(hook);
            caller.shutdownNow();
            assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS));
            transports.closeGracefully().block(TIMEOUT);
        }
    }

    @Test
    void cancelledPromptCannotConfirmStopWhileOwnedOperationStillRuns() throws Exception {
        var transports = InMemoryTransportPair.create();
        var stopObserved = new CountDownLatch(1);
        var allowCleanup = new AtomicBoolean();
        try (var model = new SessionFixture.HeldModel(); var fixture = new SessionFixture(model);
                var server = new LongoAcpAgent(transports.agentTransport(), (request, key) -> {
                    try {
                        return fixture.create(key).bind(new AcpSessionBinding.Resources() {
                            public boolean awaitStopped(TurnResponse terminal,
                                    Duration remaining) throws Exception {
                                stopObserved.countDown();
                                return allowCleanup.get()
                                        && model.physicallyExited.await(remaining.toNanos(), TimeUnit.NANOSECONDS);
                            }
                            public void release() { }
                        });
                    } catch (Exception failed) { throw new IllegalStateException(failed); }
                }, 1, TIMEOUT)) {
            server.start();
            try (var client = AcpClient.sync(transports.clientTransport()).requestTimeout(TIMEOUT).build()) {
                client.initialize();
                String session = client.newSession(new AcpSchema.NewSessionRequest(workspace.toString(), List.of())).sessionId();
                var pending = CompletableFuture.supplyAsync(() -> prompt(client, session, "still owned"));
                assertTrue(model.entered.await(5, TimeUnit.SECONDS));
                try {
                    client.cancel(new AcpSchema.CancelNotification(session));
                    assertTrue(stopObserved.await(5, TimeUnit.SECONDS));
                    assertEquals(1, model.physicallyExited.getCount(), "the original operation has not exited");
                    var failure = assertThrows(ExecutionException.class,
                            () -> pending.get(5, TimeUnit.SECONDS),
                            "unconfirmed physical stop must remain a protocol failure");
                    var protocolFailure = assertInstanceOf(AcpError.class, failure.getCause());
                    assertEquals(AcpErrorCodes.INTERNAL_ERROR, protocolFailure.getCode());
                } finally {
                    allowCleanup.set(true);
                    model.release.countDown();
                    assertTrue(model.physicallyExited.await(5, TimeUnit.SECONDS), "the test releases its actual owned operation");
                }
            }
        } finally { transports.closeGracefully().block(TIMEOUT); }
    }

    @Test
    void completionThatWinsCancellationKeepsItsOriginalWireOutcome() throws Exception {
        var model = new SessionFixture.ImmediateModel();
        var transports = InMemoryTransportPair.create();
        var completedObserved = new CountDownLatch(1);
        var releaseConfirmation = new CountDownLatch(1);
        var cancellationHandled = new CountDownLatch(1);
        var original = new AtomicReference<TurnResponse>();
        try (var fixture = new SessionFixture(model);
                var server = new LongoAcpAgent(observeCancellation(transports.agentTransport(), cancellationHandled), (request, key) -> {
                    try {
                        return fixture.create(key).bind(new AcpSessionBinding.Resources() {
                            public boolean awaitStopped(TurnResponse terminal,
                                    Duration remaining) throws Exception {
                                original.set(terminal);
                                completedObserved.countDown();
                                return releaseConfirmation.await(remaining.toNanos(), TimeUnit.NANOSECONDS);
                            }
                            public void release() { }
                        });
                    } catch (Exception failed) { throw new IllegalStateException(failed); }
                }, 1, TIMEOUT)) {
            server.start();
            try (var client = AcpClient.sync(transports.clientTransport()).requestTimeout(TIMEOUT).build()) {
                client.initialize();
                String session = client.newSession(new AcpSchema.NewSessionRequest(workspace.toString(), List.of())).sessionId();
                var pending = CompletableFuture.supplyAsync(() -> prompt(client, session, "already completed"));
                try {
                    assertTrue(completedObserved.await(5, TimeUnit.SECONDS));
                    assertEquals(TurnView.Termination.Reason.COMPLETED,
                            original.get().turn().progress().termination().orElseThrow().reason());
                    client.cancel(new AcpSchema.CancelNotification(session));
                    assertTrue(cancellationHandled.await(5, TimeUnit.SECONDS));
                    releaseConfirmation.countDown();
                    var response = pending.get(5, TimeUnit.SECONDS);
                    assertEquals(AcpSchema.StopReason.END_TURN, response.stopReason());
                    assertEquals("COMPLETED", response.meta().get("longo.termination"));
                    assertEquals(original.get().turn().binding().executionRef().orElseThrow().id(),
                            response.meta().get("longo.runId"));
                    client.closeSession(new AcpSchema.CloseSessionRequest(session));
                } finally { releaseConfirmation.countDown(); }
            }
        } finally {
            releaseConfirmation.countDown();
            transports.closeGracefully().block(TIMEOUT);
        }
    }

    private static AcpAgentTransport observeCancellation(
            AcpAgentTransport transport, CountDownLatch handled) {
        return new AcpAgentTransport() {
            public reactor.core.publisher.Mono<Void> start(Function<
                    reactor.core.publisher.Mono<AcpSchema.JSONRPCMessage>,
                    reactor.core.publisher.Mono<AcpSchema.JSONRPCMessage>> handler) {
                return transport.start(inbound -> inbound.flatMap(message -> {
                    var result = handler.apply(reactor.core.publisher.Mono.just(message));
                    return message instanceof AcpSchema.JSONRPCNotification notification
                            && notification.method().equals("session/cancel")
                            ? result.doOnSuccess(ignored -> handled.countDown()) : result;
                }));
            }
            public reactor.core.publisher.Mono<Void> sendMessage(AcpSchema.JSONRPCMessage message) { return transport.sendMessage(message); }
            public reactor.core.publisher.Mono<Void> closeGracefully() { return transport.closeGracefully(); }
            public reactor.core.publisher.Mono<Void> awaitTermination() { return transport.awaitTermination(); }
            public <T> T unmarshalFrom(Object value, TypeRef<T> type) { return transport.unmarshalFrom(value, type); }
            public void setExceptionHandler(Consumer<Throwable> handler) { transport.setExceptionHandler(handler); }
            public List<Integer> protocolVersions() { return transport.protocolVersions(); }
        };
    }

    private static AcpSchema.PromptResponse prompt(AcpSyncClient client, String session, String text) {
        return client.prompt(new AcpSchema.PromptRequest(session, List.of(new AcpSchema.TextContent(text))));
    }
}
