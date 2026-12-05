package io.github.ohyusu.longo.acp;

import static org.junit.jupiter.api.Assertions.*;

import io.github.ohyusu.longo.api.session.TurnResponse;
import com.agentclientprotocol.sdk.client.AcpClient;
import com.agentclientprotocol.sdk.spec.AcpAgentTransport;
import com.agentclientprotocol.sdk.spec.AcpSchema;
import com.agentclientprotocol.sdk.test.InMemoryTransportPair;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class AcpCloseFailureTest {
    @Test
    void resourceErrorDoesNotAbandonOtherBindingsOrOwnedTransport() throws Exception {
        verifyClose(new AssertionError("owned release failed"), true);
    }

    @Test
    void repeatedDetachFailureCannotReplaceTheOriginalOrStopCleanup() throws Exception {
        verifyClose(new IllegalStateException("borrowed detach failed"), false);
    }

    private static void verifyClose(Throwable original, boolean failRelease) throws Exception {
        var pair = InMemoryTransportPair.create();
        AtomicBoolean failing = new AtomicBoolean(true);
        AtomicInteger attempts = new AtomicInteger(), released = new AtomicInteger(), transportCloses = new AtomicInteger();
        AcpAgentTransport delegate = pair.agentTransport();
        AcpAgentTransport observed = (AcpAgentTransport) Proxy.newProxyInstance(
                AcpAgentTransport.class.getClassLoader(), new Class<?>[] {AcpAgentTransport.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("closeGracefully")) {
                        return delegate.closeGracefully().doOnSuccess(ignored -> transportCloses.incrementAndGet());
                    }
                    try { return method.invoke(delegate, args); }
                    catch (InvocationTargetException failure) { throw failure.getCause(); }
                });
        try (var host = new SessionFixture(new SessionFixture.ImmediateModel())) {
            var edge = new LongoAcpAgent(observed, (request, key) -> {
                try {
                    var created = host.create(key);
                    AtomicBoolean resourceReleased = new AtomicBoolean();
                    var handle = SessionFixture.intercept(created.handle(), (name, args) -> {
                        if (!failRelease && name.equals("close")) {
                            attempts.incrementAndGet();
                            if (failing.get()) throw (RuntimeException) original;
                        }
                        return null;
                    });
                    return new AcpSessionBinding(created.receipt(), handle, new AcpSessionBinding.Resources() {
                        public boolean awaitStopped(TurnResponse terminal, Duration remaining) { return true; }
                        public void release() {
                            if (failRelease) {
                                attempts.incrementAndGet();
                                if (failing.get()) throw (Error) original;
                            }
                            if (resourceReleased.compareAndSet(false, true)) released.incrementAndGet();
                        }
                    });
                } catch (Exception failure) {
                    throw new IllegalStateException(failure);
                }
            }, 2, SessionFixture.BOUND);
            try {
                edge.start();
                try (var client = AcpClient.sync(pair.clientTransport()).requestTimeout(SessionFixture.BOUND).build()) {
                    client.initialize();
                    client.newSession(new AcpSchema.NewSessionRequest("/review-workspace"));
                    client.newSession(new AcpSchema.NewSessionRequest("/review-workspace"));

                    Throwable observedFailure = assertThrows(Throwable.class, edge::close);
                    assertSame(original, observedFailure, "cleanup must retain the original failure identity");
                    assertEquals(2, attempts.get(), "every independent owned binding must be attempted");
                    assertEquals(1, transportCloses.get(), "owned transport cleanup must still be attempted");
                    assertEquals(0, original.getSuppressed().length, "the same failure cannot suppress itself");

                    failing.set(false);
                    edge.close();
                    assertEquals(2, released.get(), "failed bindings retain their owners for explicit close retry");
                    assertEquals(1, transportCloses.get(), "a successful transport close is not repeated");
                    assertNotNull(host.create().handle().ref(), "the shared Host remains owned by its caller");
                    edge.close();
                    assertEquals(2, released.get());
                }
            } finally {
                failing.set(false);
                edge.close();
            }
        } finally {
            pair.closeGracefully().block(SessionFixture.BOUND);
        }
    }
}
