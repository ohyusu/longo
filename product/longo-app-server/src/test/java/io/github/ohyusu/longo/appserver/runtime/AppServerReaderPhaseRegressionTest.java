package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.LongoAppServer;
import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.CodeSessionAuthority;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public final class AppServerReaderPhaseRegressionTest {
    @Test
    void naturalFrameReturnAfterDisconnectWakeupCannotEnterAuthority() throws Exception {
        var cancel = new CompletableFuture<AppSessionProtocol.SessionCommandResult>();
        var cancelEntered = new CountDownLatch(1);
        var lineReady = new CountDownLatch(1);
        var fallbackRelease = new CountDownLatch(1);
        var interruptedRead = new CountDownLatch(1);
        var pauseNextLine = new java.util.concurrent.atomic.AtomicBoolean();
        var contentCalls = new AtomicInteger();
        var fixture = new Fixture((proxy, method, arguments) -> {
            if (method.getName().equals("cancel")) {
                cancelEntered.countDown();
                return cancel;
            }
            if (method.getName().equals("content")) {
                contentCalls.incrementAndGet();
                return CompletableFuture.completedFuture(new AppSessionProtocol.SessionReadResult(Map.of("wrong", true)));
            }
            throw new AssertionError(method.getName());
        }, input -> new java.io.FilterInputStream(input) {
            @Override public int read() throws java.io.IOException {
                int value = super.read();
                if (value == '\n' && pauseNextLine.compareAndSet(true, false)) {
                    lineReady.countDown();
                    try { assertTrue(fallbackRelease.await(5, TimeUnit.SECONDS)); }
                    catch (InterruptedException wakeup) { interruptedRead.countDown(); }
                    // Simulate a natural read completion winning after the wakeup.
                }
                return value;
            }
            @Override public int read(byte[] bytes, int offset, int length) throws java.io.IOException {
                if (length == 0) return 0;
                int value = read();
                if (value < 0) return -1;
                bytes[offset] = (byte) value;
                return 1;
            }
        });
        try {
            fixture.initialize();
            fixture.send("pending-cancel", "turn/cancel", cancelParams("pending-original", false));
            assertTrue(cancelEntered.await(3, TimeUnit.SECONDS));
            pauseNextLine.set(true);
            fixture.send("must-not-dispatch", "session/content", contentParams());
            assertTrue(lineReady.await(3, TimeUnit.SECONDS));
            fixture.output.failWrites = true;
            cancel.complete(unconfirmed("pending-original"));
            assertTrue(fixture.output.failedWrite.await(3, TimeUnit.SECONDS));
            assertTrue(interruptedRead.await(3, TimeUnit.SECONDS));
            fixture.reader.join(3000);
            assertFalse(fixture.reader.isAlive());
            fixture.assertOutcome();
            assertEquals(0, contentCalls.get());
            assertFalse(cancel.isCancelled());
        } finally {
            fallbackRelease.countDown();
            fixture.close();
        }
    }

    @Test
    void idleShutdownWakeupPreservesInterruptPresentBeforeReadPhase() throws Exception {
        var entered = new CountDownLatch(1);
        var fallbackRelease = new CountDownLatch(1);
        var sawInitialInterrupt = new java.util.concurrent.atomic.AtomicBoolean();
        var sawWakeup = new java.util.concurrent.atomic.AtomicBoolean();
        var preserved = new java.util.concurrent.atomic.AtomicBoolean();
        var failure = new AtomicReference<Throwable>();
        var input = new java.io.InputStream() {
            @Override public int read() {
                sawInitialInterrupt.set(Thread.currentThread().isInterrupted());
                Thread.interrupted(); // This controlled stream consumes the pre-existing interrupt.
                entered.countDown();
                try { assertTrue(fallbackRelease.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException wakeup) { sawWakeup.set(true); }
                return -1;
            }
        };
        var authority = (CodeSessionAuthority) Proxy.newProxyInstance(CodeSessionAuthority.class.getClassLoader(),
                new Class<?>[]{CodeSessionAuthority.class}, (proxy, method, arguments) -> {
                    throw new AssertionError("No authority is invoked before initialize");
                });
        var server = new LongoAppServer("interrupt-preservation", host(authority));
        Thread reader = new Thread(() -> {
            Thread.currentThread().interrupt();
            try { server.serve(input, new ByteArrayOutputStream()); }
            catch (Throwable problem) { failure.set(problem); }
            finally { preserved.set(Thread.currentThread().isInterrupted()); }
        }, "owned-preinterrupted-reader");
        reader.setDaemon(true);
        reader.start();
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertTrue(server.shutdownIfIdle());
            reader.join(3000);
            assertFalse(reader.isAlive());
            assertTrue(sawInitialInterrupt.get());
            assertTrue(sawWakeup.get());
            assertTrue(preserved.get(), "Transport close must not erase the pre-existing interrupt");
            if (failure.get() != null) assertInstanceOf(java.io.IOException.class, failure.get());
        } finally {
            fallbackRelease.countDown();
            reader.join(3000);
            assertFalse(reader.isAlive());
        }
    }


    @Test
    void writerFailureWakeupDoesNotInterruptEnteredAuthority() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        var fixture = new Fixture((proxy, method, arguments) -> {
            if (method.getName().equals("content")) {
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException stop) {
                    interrupted.set(true);
                    throw stop;
                }
                interrupted.set(Thread.currentThread().isInterrupted());
                return CompletableFuture.completedFuture(new AppSessionProtocol.SessionReadResult(Map.of("done", true)));
            }
            if (method.getName().equals("cancel"))
                return CompletableFuture.completedFuture(unconfirmed(
                        ((AppSessionProtocol.TurnCancelParams) arguments[0]).commandKey()));
            throw new AssertionError(method.getName());
        });
        try {
            fixture.initialize();
            fixture.send("entered-sync", "session/content", contentParams());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            fixture.output.failWrites = true;
            fixture.send("output-stop", "turn/cancel", cancelParams("output-stop-original", false));
            assertTrue(fixture.output.failedWrite.await(3, TimeUnit.SECONDS));
            release.countDown();
            fixture.reader.join(3000);
            assertFalse(fixture.reader.isAlive());
            assertFalse(interrupted.get(), "Reader wakeup must not interrupt an entered authority call");
            fixture.assertOutcome();
        } finally {
            release.countDown();
            fixture.close();
        }
    }

    @Test
    void independentInputFailureBeforeLocalCloseIsPreserved() throws Exception {
        var expected = new java.io.IOException("owned independent input failure");
        var failure = new AtomicReference<Throwable>();
        var closeCalled = new java.util.concurrent.atomic.AtomicBoolean();
        var input = new java.io.InputStream() {
            @Override public int read() throws java.io.IOException {
                assertFalse(closeCalled.get(), "Input failure must be injected before local close");
                throw expected;
            }
            @Override public void close() {
                closeCalled.set(true);
            }
        };
        var authority = (CodeSessionAuthority) Proxy.newProxyInstance(CodeSessionAuthority.class.getClassLoader(),
                new Class<?>[]{CodeSessionAuthority.class}, (proxy, method, arguments) -> {
                    throw new AssertionError("No authority is invoked before initialize");
                });
        var server = new LongoAppServer("independent-input-failure", host(authority));
        Thread reader = new Thread(() -> {
            try { server.serve(input, new ByteArrayOutputStream()); }
            catch (Throwable problem) { failure.set(problem); }
        }, "owned-independent-input-reader");
        reader.setDaemon(true);
        reader.start();
        try {
            reader.join(3000);
            assertFalse(reader.isAlive());
            assertFalse(closeCalled.get());
            assertSame(expected, failure.get(),
                    "The exact IOException before local close or wakeup must propagate");
        } finally {
            input.close();
            reader.join(3000);
            assertFalse(reader.isAlive());
        }
    }

    private static AppSessionProtocol.SessionCommandResult unconfirmed(String key) {
        return new AppSessionProtocol.SessionCommandResult(
                AppSessionProtocol.SessionCommandDisposition.ACCEPTANCE_UNCONFIRMED,
                "scope-probe", key, Map.of(), "TRANSPORT", "");
    }

    private static String contentParams() {
        return "{\"scope\":\"scope-probe\",\"sessionId\":\"session-probe\",\"kind\":\"MESSAGE\","
                + "\"contentRef\":\"sha256:" + "a".repeat(64) + "\",\"byteLength\":\"1\",\"maxBytes\":1}";
    }

    private static String cancelParams(String key, boolean retry) {
        return "{\"scope\":\"scope-probe\",\"sessionId\":\"session-probe\",\"turnId\":\"turn-probe\","
                + "\"commandKey\":\"" + key + "\",\"intentVersion\":\"cfa.command-intent/1\",\"retryOriginal\":" + retry + "}";
    }

    private static String frame(String id, String method, String params) {
        return "{\"jsonrpc\":\"2.0\",\"id\":\"" + id + "\",\"method\":\"" + method + "\",\"params\":" + params + "}\n";
    }

    private static final class Fixture implements AutoCloseable {
        final PipedOutputStream requests = new PipedOutputStream();
        final PipedInputStream source = new PipedInputStream(requests, 1_048_576);
        final RecordingOutput output = new RecordingOutput();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final LongoAppServer server;
        final Thread reader;

        Fixture(InvocationHandler handler) throws Exception {
            this(handler, java.util.function.Function.identity());
        }

        Fixture(InvocationHandler handler, java.util.function.Function<java.io.InputStream, java.io.InputStream> wrap) throws Exception {
            var protocolSource = wrap.apply(source);
            var authority = (CodeSessionAuthority) Proxy.newProxyInstance(
                    CodeSessionAuthority.class.getClassLoader(), new Class<?>[]{CodeSessionAuthority.class}, handler);
            var host = host(authority);
            server = new LongoAppServer("admission-test", host);
            reader = new Thread(() -> {
                try { server.serve(protocolSource, output); }
                catch (Throwable problem) { failure.set(problem); }
            }, "owned-session-admission-test-reader");
            reader.setDaemon(true);
            reader.start();
        }

        void initialize() throws Exception {
            send("init", "initialize", "{\"protocolVersion\":\"2\",\"clientVersion\":\"admission-test\",\"capabilities\":{"
                    + "\"assistantDeltas\":false,\"approvalRequests\":false,\"questionRequests\":false,"
                    + "\"artifactRanges\":false,\"workspaceDiffPages\":false}}");
            assertFalse(output.await("init", 1).contains("\"error\""));
        }

        void send(String id, String method, String params) throws Exception {
            requests.write(frame(id, method, params).getBytes(StandardCharsets.UTF_8));
            requests.flush();
        }

        @Override public void close() throws Exception {
            requests.close();
            reader.join(8000);
            source.close();
            assertFalse(reader.isAlive(), "Owned protocol reader did not stop");
            assertOutcome();
        }

        void assertOutcome() {
            if (failure.get() == null) return;
            assertTrue(output.failWrites, () -> "Unexpected protocol failure: " + failure.get());
            Throwable cause = failure.get();
            while (cause != null && cause != output.outputFailure) cause = cause.getCause();
            assertSame(output.outputFailure, cause, "Only the exact injected output failure may surface on disconnect");
        }
    }

    private static CodeProductHost host(CodeSessionAuthority authority) {
        return (CodeProductHost) Proxy.newProxyInstance(CodeProductHost.class.getClassLoader(),
                new Class<?>[]{CodeProductHost.class}, (proxy, method, arguments) -> {
                    if (method.getName().equals("sessionAuthority")) return Optional.of(authority);
                    if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method,
                            arguments == null ? new Object[0] : arguments);
                    throw new AssertionError("Unexpected host method: " + method.getName());
                });
    }

    private static final class RecordingOutput extends OutputStream {
        private final ByteArrayOutputStream partial = new ByteArrayOutputStream();
        private final List<String> lines = new ArrayList<>();
        private volatile boolean failWrites;
        private final CountDownLatch failedWrite = new CountDownLatch(1);
        private final java.io.IOException outputFailure = new java.io.IOException("Controlled output failure");

        @Override public synchronized void write(int value) throws java.io.IOException {
            if (failWrites) {
                failedWrite.countDown();
                throw outputFailure;
            }
            if (value == '\n') {
                lines.add(partial.toString(StandardCharsets.UTF_8));
                partial.reset();
                notifyAll();
            } else partial.write(value);
        }

        @Override public synchronized void write(byte[] bytes, int offset, int length) throws java.io.IOException {
            for (int i = offset; i < offset + length; i++) write(bytes[i]);
        }


        synchronized int lineCount() { return lines.size(); }

        synchronized boolean contains(String text) { return lines.stream().anyMatch(line -> line.contains(text)); }

        synchronized void awaitContains(String text) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!contains(text)) {
                long remaining = deadline - System.nanoTime();
                assertTrue(remaining > 0, "Output marker missing: " + text);
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
        }

        synchronized String await(String id, int count) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (true) {
                List<String> matches = lines.stream().filter(line -> line.contains("\"id\":\"" + id + "\"")).toList();
                if (matches.size() >= count) return matches.get(count - 1);
                long remaining = deadline - System.nanoTime();
                assertTrue(remaining > 0, "Response missing for " + id);
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
        }
    }
}
