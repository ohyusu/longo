package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import io.github.ohyusu.longo.appserver.protocol.ProtocolTransport;
import io.github.ohyusu.longo.appserver.task.CodeSessionAuthority;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

/** A received Session reply permits a fresh authority observation with the same correlation id. */
@Timeout(15)
class SessionRpcReuseTest {
    @Test
    void deliveredReplyDoesNotWaitForAnUnrelatedAfterWriteCallbackBeforeRpcIdReuse() throws Exception {
        var priorCallback = new CountDownLatch(1);
        var releaseCallback = new CountDownLatch(1);
        var replyFlushed = new CountDownLatch(1);
        var flushes = new AtomicInteger();
        var calls = new AtomicInteger();
        var observedAgain = new CountDownLatch(1);
        var failure = new AtomicReference<IOException>();
        var sink = new OutputStream() {
            @Override public void write(int value) { }
            @Override public void flush() { if (flushes.incrementAndGet() == 2) replyFlushed.countDown(); }
        };
        var writer = new ProtocolTransport.Writer(sink, failure::set);
        CodeSessionAuthority authority = (CodeSessionAuthority) Proxy.newProxyInstance(
                CodeSessionAuthority.class.getClassLoader(), new Class<?>[]{CodeSessionAuthority.class},
                (proxy, method, arguments) -> {
                    int observation = calls.incrementAndGet();
                    if (observation == 2) observedAgain.countDown();
                    return CompletableFuture.completedFuture(
                            new AppSessionProtocol.SessionReadResult(Map.of("observation", observation)));
                });
        var protocol = new SessionAuthorityProtocol(Optional.of(authority));
        var dispatcher = new AppRequestDispatcher(request -> protocol.dispatch(request)
                .thenApply(bytes -> new AppServerRuntime.Dispatch(bytes, () -> {})), writer,
                (request, problem) -> ProtocolJson.error(request.id(), -32603,
                        AppProtocol.AppErrorReason.INTERNAL_ERROR, "Controlled authority failure"), failure::set);
        try {
            writer.send(ProtocolJson.result("earlier", Map.of()), () -> {
                priorCallback.countDown();
                try { assertTrue(releaseCallback.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new AssertionError(interrupted); }
            });
            assertTrue(priorCallback.await(2, TimeUnit.SECONDS));
            dispatcher.submit(request());
            assertTrue(replyFlushed.await(2, TimeUnit.SECONDS));
            assertEquals(1L, releaseCallback.getCount());
            assertDoesNotThrow(() -> dispatcher.submit(request()),
                    "After the reply is received, a fresh authority check cannot depend on unrelated after-write work");
            assertTrue(observedAgain.await(2, TimeUnit.SECONDS), "The fresh request must reach its original authority");
            assertEquals(2, calls.get());
        } finally {
            releaseCallback.countDown();
            dispatcher.close();
            writer.close();
        }
        assertNull(failure.get());
    }

    private static ProtocolJson.Request request() {
        return ProtocolJson.request(("{\"jsonrpc\":\"2.0\",\"id\":\"same-rpc\",\"method\":\"session/content\",\"params\":{"
                + "\"scope\":\"scope\",\"sessionId\":\"session\",\"kind\":\"MESSAGE\",\"contentRef\":\"sha256:"
                + "a".repeat(64) + "\",\"byteLength\":\"1\",\"maxBytes\":1}}").getBytes(StandardCharsets.UTF_8));
    }
}
