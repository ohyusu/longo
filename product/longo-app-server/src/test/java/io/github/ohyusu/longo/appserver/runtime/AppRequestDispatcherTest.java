package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import io.github.ohyusu.longo.appserver.protocol.ProtocolTransport;
import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

/** Real dispatcher and sole Writer; the controlled authority performs no business operation. */
@Timeout(15)
class AppRequestDispatcherTest {
    // RPC ids are reserved across lanes until the Writer's atomic acceptance handoff.
    // The original Session authority owns business CommandKeys.
    // SessionRpcReuseTest proves that a delivered reply can be followed by a fresh same-id observation.
    // Product mutation identity is separately covered by RequestLedgerCapacityTest.

    @Test
    void inFlightRpcIdentityIsReservedAcrossOrdinaryAndControlLanes() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var entered = new CountDownLatch(1);
        var cancellations = new AtomicInteger();
        var failure = new AtomicReference<IOException>();
        var writer = new ProtocolTransport.Writer(OutputStream.nullOutputStream(), failure::set);
        var dispatcher = dispatcher(writer, failure, method -> {
            if (method.equals("content")) { entered.countDown(); return held; }
            cancellations.incrementAndGet();
            return CompletableFuture.failedFuture(new IllegalStateException("controlled cancel"));
        });
        try {
            dispatcher.submit(request("original-rpc", "session/content"));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            var rejected = assertThrows(ProtocolJson.ProtocolFailure.class,
                    () -> dispatcher.submit(request("original-rpc", "turn/cancel")));
            assertEquals(AppProtocol.AppErrorReason.REQUEST_ID_REUSED, rejected.reason());
            assertEquals(0, cancellations.get(), "Duplicate RPC id must not reach the other authority lane");
            assertFalse(held.isDone());
        } finally {
            dispatcher.close();
            writer.close();
        }
        assertNull(failure.get());
        assertFalse(held.isDone(), "Closing the transport must not cancel the original authority stage");
    }

    @Test
    void simultaneousLaneAdmissionsReserveOneRpcIdentity() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var calls = new AtomicInteger();
        var accepted = new AtomicInteger();
        var rejected = new AtomicInteger();
        var ready = new CountDownLatch(2);
        var start = new CountDownLatch(1);
        var problem = new AtomicReference<Throwable>();
        var failure = new AtomicReference<IOException>();
        var writer = new ProtocolTransport.Writer(OutputStream.nullOutputStream(), failure::set);
        var dispatcher = dispatcher(writer, failure, method -> { calls.incrementAndGet(); return held; });
        Thread[] senders = new Thread[2];
        try {
            for (int i = 0; i < senders.length; i++) {
                String method = i == 0 ? "session/content" : "turn/cancel";
                senders[i] = new Thread(() -> {
                    ready.countDown();
                    try {
                        assertTrue(start.await(2, TimeUnit.SECONDS));
                        dispatcher.submit(request("same-rpc", method));
                        accepted.incrementAndGet();
                    } catch (ProtocolJson.ProtocolFailure expected) {
                        if (expected.reason() == AppProtocol.AppErrorReason.REQUEST_ID_REUSED) rejected.incrementAndGet();
                        else problem.compareAndSet(null, expected);
                    } catch (Throwable unexpected) { problem.compareAndSet(null, unexpected); }
                }, "concurrent-rpc-admission");
                senders[i].start();
            }
            assertTrue(ready.await(2, TimeUnit.SECONDS));
            start.countDown();
            for (Thread sender : senders) sender.join(2_000);
            assertNull(problem.get());
            for (Thread sender : senders) assertFalse(sender.isAlive());
            assertEquals(1, accepted.get());
            assertEquals(1, rejected.get());
            held.complete(new AppSessionProtocol.SessionReadResult(Map.of("accepted", true)));
        } finally {
            start.countDown();
            dispatcher.close();
            writer.close();
        }
        assertTrue(calls.get() <= 1);
        assertNull(failure.get());
    }

    @Test
    void aPublishedResponseAllowsRpcIdReuseBeforePhysicalFlush() throws Exception {
        var sink = new HeldOutput();
        var calls = new AtomicInteger();
        var handoffObserved = new CountDownLatch(1);
        var cancellationEntered = new CountDownLatch(1);
        var failure = new AtomicReference<IOException>();
        var writer = new ProtocolTransport.Writer(sink, failure::set);
        var dispatcher = dispatcher(writer, failure, method -> {
            int call = calls.incrementAndGet();
            if (call == 2) {
                handoffObserved.countDown();
                return new CompletableFuture<AppSessionProtocol.SessionReadResult>();
            }
            if (method.equals("cancel")) {
                cancellationEntered.countDown();
                return CompletableFuture.failedFuture(new IllegalStateException("controlled cancel"));
            }
            return CompletableFuture.completedFuture(
                    new AppSessionProtocol.SessionReadResult(Map.of("value", "original")));
        });
        try {
            dispatcher.submit(request("same-rpc", "session/content"));
            assertTrue(sink.entered.await(2, TimeUnit.SECONDS));
            // This invocation follows the first publication on the same serial worker.
            dispatcher.submit(request("handoff-barrier", "session/content"));
            assertTrue(handoffObserved.await(2, TimeUnit.SECONDS));
            assertEquals(1L, sink.release.getCount(), "The physical output is still held by this fixture");
            assertFalse(dispatcher.hasPending("same-rpc"), "The Writer now owns the published response");
            assertDoesNotThrow(() -> dispatcher.submit(request("same-rpc", "turn/cancel")));
            assertTrue(cancellationEntered.await(2, TimeUnit.SECONDS));
            assertEquals(3, calls.get());
        } finally {
            sink.release.countDown();
            dispatcher.close();
            writer.close();
        }
        assertNull(failure.get());
    }

    @Test
    void acceptanceBookkeepingPrecedesOutputVisibilityAndPostWriteContinuation() throws Exception {
        var accepted = new AtomicBoolean();
        var flushed = new AtomicBoolean();
        var visible = new CompletableFuture<Boolean>();
        var continuedAfterFlush = new CompletableFuture<Boolean>();
        var failure = new AtomicReference<IOException>();
        var sink = new OutputStream() {
            @Override public void write(int value) { visible.complete(accepted.get()); }
            @Override public void flush() { flushed.set(true); }
        };
        try (var writer = new ProtocolTransport.Writer(sink, failure::set)) {
            writer.send(ProtocolJson.result("accepted", Map.of()),
                    () -> continuedAfterFlush.complete(flushed.get()), () -> accepted.set(true));
            assertTrue(visible.get(2, TimeUnit.SECONDS), "Acceptance must precede the first observable output byte");
            assertTrue(continuedAfterFlush.get(2, TimeUnit.SECONDS),
                    "Transport bookkeeping must preserve the original physical-flush continuation");
        }
        assertNull(failure.get());
    }

    @Test
    void authorityCompletionNeverWaitsForTransportCapacity() throws Exception {
        var sink = new HeldOutput();
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var entered = new CountDownLatch(1);
        var observerAttached = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var completionReturned = new CountDownLatch(1);
        var failure = new AtomicReference<IOException>();
        var writer = new ProtocolTransport.Writer(sink, failure::set);
        var dispatcher = dispatcher(writer, failure, method -> {
            if (calls.incrementAndGet() == 1) { entered.countDown(); return held; }
            observerAttached.countDown();
            return new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        });
        Thread completer = new Thread(() -> {
            held.complete(new AppSessionProtocol.SessionReadResult(Map.of("value", "complete")));
            completionReturned.countDown();
        }, "controlled-authority-completion");
        boolean returnedWhileOutputBlocked;
        try {
            byte[] frame = new byte[AppProtocolLimits.MAX_FRAME_BYTES];
            writer.send(frame);
            assertTrue(sink.entered.await(2, TimeUnit.SECONDS));
            writer.send(frame);
            writer.send(frame);
            writer.send(frame);
            dispatcher.submit(request("held", "session/content"));
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            // The second invocation is on the same serial worker, after the first observer is attached.
            dispatcher.submit(request("observer-barrier", "session/content"));
            assertTrue(observerAttached.await(2, TimeUnit.SECONDS));
            completer.start();
            returnedWhileOutputBlocked = completionReturned.await(500, TimeUnit.MILLISECONDS);
        } finally {
            sink.release.countDown();
            completer.join(2_000);
            dispatcher.close();
            writer.close();
        }
        assertTrue(returnedWhileOutputBlocked,
                "The authority's completing thread must not wait for the 5-second transport send deadline");
        assertFalse(completer.isAlive());
        assertNull(failure.get(), "The fixture releases output before its existing bounded send deadline");
    }

    @Test void pauseAndResumeStillEnterTheirReservedLaneWhenAllOrdinaryReadsArePending() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var controls = new CountDownLatch(2);
        var failure = new AtomicReference<IOException>();
        var writer = new ProtocolTransport.Writer(OutputStream.nullOutputStream(), failure::set);
        var dispatcher = dispatcher(writer, failure, method -> {
            if (method.equals("pause") || method.equals("resume")) controls.countDown();
            return held;
        });
        try {
            for (int i = 0; i < AppRequestDispatcher.MAX_PENDING_REQUESTS; i++)
                dispatcher.submit(request("ordinary-" + i, "session/content"));
            assertThrows(ProtocolJson.ProtocolFailure.class, () -> dispatcher.submit(request("overflow", "session/content")));
            for (String method : java.util.List.of("turn/pause", "turn/resume")) {
                var parameters = new java.util.LinkedHashMap<String,Object>();
                parameters.put("scope", "scope"); parameters.put("sessionId", "session"); parameters.put("turnId", "turn");
                parameters.put("commandKey", method.replace('/', '-')); parameters.put("intentVersion", "cfa.command-intent/1");
                parameters.put("retryOriginal", false); parameters.put("request", Map.of());
                dispatcher.submit(ProtocolJson.request(tools.jackson.databind.json.JsonMapper.builder().build()
                        .writeValueAsBytes(Map.of("jsonrpc", "2.0", "id", method, "method", method, "params", parameters))));
            }
            assertTrue(controls.await(2, TimeUnit.SECONDS));
        } finally {
            held.complete(new AppSessionProtocol.SessionReadResult(Map.of("observed", true)));
            dispatcher.close(); writer.close();
        }
        assertNull(failure.get());
    }

    private static AppRequestDispatcher dispatcher(ProtocolTransport.Writer writer,
            AtomicReference<IOException> failure, Function<String, Object> action) {
        CodeSessionAuthority authority = (CodeSessionAuthority) Proxy.newProxyInstance(
                CodeSessionAuthority.class.getClassLoader(), new Class<?>[]{CodeSessionAuthority.class},
                (proxy, method, arguments) -> action.apply(method.getName()));
        var protocol = new SessionAuthorityProtocol(Optional.of(authority));
        return new AppRequestDispatcher(request -> protocol.dispatch(request)
                .thenApply(response -> new AppServerRuntime.Dispatch(response, () -> {})), writer,
                (request, problem) -> ProtocolJson.error(request.id(), -32603,
                        AppProtocol.AppErrorReason.INTERNAL_ERROR, "Controlled authority failure"), failure::set);
    }

    private static ProtocolJson.Request request(String id, String method) {
        String params = method.equals("session/content")
                ? "{\"scope\":\"scope\",\"sessionId\":\"session\",\"kind\":\"MESSAGE\",\"contentRef\":\"sha256:"
                    + "a".repeat(64) + "\",\"byteLength\":\"1\",\"maxBytes\":1}"
                : "{\"scope\":\"scope\",\"sessionId\":\"session\",\"turnId\":\"turn\",\"commandKey\":\"original-key\","
                    + "\"intentVersion\":\"cfa.command-intent/1\",\"retryOriginal\":false}";
        return ProtocolJson.request(("{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"method\":\"" + method
                + "\",\"params\":" + params + "}").getBytes(StandardCharsets.UTF_8));
    }

    private static final class HeldOutput extends OutputStream {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        @Override public void write(byte[] value, int offset, int length) throws IOException {
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new IOException("Fixture did not release output");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
        }
        @Override public void write(int value) {}
    }
}
