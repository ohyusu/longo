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

public final class SessionTransportPublicPipeCrossTest {
    @Test
    void pendingContentDoesNotPreventOriginalCancelOnTheSameConnection() throws Exception {
        var heldRead = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var readEntered = new CountDownLatch(1);
        var cancelEntered = new CountDownLatch(1);
        var cancelCalls = new AtomicInteger();
        var fixture = new Fixture((proxy, method, arguments) -> {
            if (method.getName().equals("content")) {
                readEntered.countDown();
                return heldRead;
            }
            if (method.getName().equals("cancel")) {
                var params = (AppSessionProtocol.TurnCancelParams) arguments[0];
                assertEquals("cancel-original", params.commandKey());
                assertFalse(params.retryOriginal());
                cancelCalls.incrementAndGet();
                cancelEntered.countDown();
                return CompletableFuture.completedFuture(unconfirmed(params.commandKey()));
            }
            throw new AssertionError("Unexpected authority method: " + method.getName());
        });
        try {
            fixture.initialize();
            fixture.send("slow", "session/content", contentParams());
            assertTrue(readEntered.await(3, TimeUnit.SECONDS));
            fixture.send("cancel", "turn/cancel", cancelParams("cancel-original", false));
            boolean beforeRelease = cancelEntered.await(500, TimeUnit.MILLISECONDS);
            int queuedBytes = fixture.source.available();
            System.out.println("ADMISSION_ORACLE beforeReadRelease=" + beforeRelease
                    + " queuedBytes=" + queuedBytes + " cancelCalls=" + cancelCalls.get()
                    + " readOutstanding=" + !heldRead.isDone());
            assertTrue(beforeRelease, "Original cancel must reach authority while content remains pending; queuedBytes=" + queuedBytes);
            assertFalse(heldRead.isDone());
            assertEquals(1, cancelCalls.get());
            assertTrue(fixture.output.await("cancel", 1).contains("\"commandKey\":\"cancel-original\""));
        } finally {
            heldRead.completeExceptionally(new IllegalStateException("test cleanup"));
            fixture.close();
        }
    }


    @Test
    void synchronousAuthorityReadDoesNotConsumeControlInvocationWorker() throws Exception {
        var releaseRead = new CountDownLatch(1);
        var readEntered = new CountDownLatch(1);
        var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        var responseCalls = new AtomicInteger();
        var fixture = new Fixture((proxy, method, arguments) -> {
            if (method.getName().equals("content")) {
                readEntered.countDown();
                try { assertTrue(releaseRead.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException stop) { interrupted.set(true); throw stop; }
                return CompletableFuture.completedFuture(new AppSessionProtocol.SessionReadResult(Map.of("read", true)));
            }
            if (method.getName().equals("respond")) {
                var params = (AppSessionProtocol.InteractionRespondParams) arguments[0];
                assertEquals("respond-original", params.commandKey());
                assertTrue(params.retryOriginal());
                assertEquals(Map.of("expectedRevision", "1", "decision",
                        Map.of("kind", "REJECT", "reasonCode", "test.rejected")), params.request());
                responseCalls.incrementAndGet();
                return CompletableFuture.completedFuture(unconfirmed(params.commandKey()));
            }
            throw new AssertionError(method.getName());
        });
        try {
            fixture.initialize();
            fixture.send("slow-sync", "session/content", contentParams());
            assertTrue(readEntered.await(3, TimeUnit.SECONDS));
            fixture.send("respond", "interaction/respond", "{\"scope\":\"scope-probe\",\"sessionId\":\"session-probe\","
                    + "\"turnId\":\"turn-probe\",\"interactionId\":\"interaction-probe\",\"commandKey\":\"respond-original\","
                    + "\"intentVersion\":\"cfa.command-intent/1\",\"retryOriginal\":true,\"request\":{"
                    + "\"expectedRevision\":\"1\",\"decision\":{\"kind\":\"REJECT\",\"reasonCode\":\"test.rejected\"}}}");
            assertTrue(fixture.output.await("respond", 1).contains("\"commandKey\":\"respond-original\""));
            assertEquals(1, responseCalls.get());
            assertEquals(1, releaseRead.getCount(), "Control completed before synchronous read was released");
            assertFalse(fixture.server.shutdownIfIdle(), "An outstanding transport request is not idle");
        } finally {
            releaseRead.countDown();
            fixture.close();
        }
        assertFalse(interrupted.get());
    }

    @Test
    void eofRetiresTransportWithoutCancellingAuthorityOrPublishingLateResult() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var entered = new CountDownLatch(1);
        var fixture = new Fixture((proxy, method, arguments) -> {
            assertEquals("content", method.getName());
            entered.countDown();
            return held;
        });
        try (fixture) {
            fixture.initialize();
            fixture.send("late", "session/content", contentParams());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            fixture.close();
            int before = fixture.output.lineCount();
            assertFalse(held.isDone());
            assertTrue(held.complete(new AppSessionProtocol.SessionReadResult(Map.of("late", true))));
            assertEquals(before, fixture.output.lineCount());
            assertFalse(fixture.output.contains("\"id\":\"late\""));
        }
    }

    @Test
    void initializationAndShutdownFenceLaterCallsWithoutInterruptingStartedAuthority() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var interrupted = new java.util.concurrent.atomic.AtomicBoolean();
        var fixture = new Fixture((proxy, method, arguments) -> {
            assertEquals("content", method.getName());
            calls.incrementAndGet();
            entered.countDown();
            try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
            catch (InterruptedException stop) { interrupted.set(true); throw stop; }
            return CompletableFuture.completedFuture(new AppSessionProtocol.SessionReadResult(Map.of("done", true)));
        });
        try {
            fixture.send("before-init", "session/content", contentParams());
            assertTrue(fixture.output.await("before-init", 1).contains("\"reasonCode\":\"protocol.not-initialized\""));
            assertEquals(0, calls.get());
            fixture.initialize();
            fixture.send("started", "session/content", contentParams());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            fixture.send("shutdown", "runtime/shutdown", "{}");
            assertTrue(fixture.output.await("shutdown", 1).contains("\"accepted\":true"));
            int enteredAtAcknowledgement = calls.get();
            // This new frame is sent only after the public shutdown acknowledgement.
            // No assumption is made about a second pre-shutdown invocation being queued.
            try {
                fixture.send("after-shutdown-ack", "session/content", contentParams());
            } catch (java.io.IOException connectionAlreadyClosed) {
                // A closed input is also a valid rejection of this later frame.
            }
            release.countDown();
            fixture.close();
            assertEquals(enteredAtAcknowledgement, calls.get(),
                    "A frame first sent after shutdown acknowledgement must not enter authority");
            assertFalse(interrupted.get());
        } finally {
            release.countDown();
            fixture.close();
        }
    }

    @Test
    void publicEntryPointKeepsCancelLiveAcrossRealChildProcessPipes() throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var child = new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, SessionTransportPublicPipeCrossTest.class.getName(), "--pipe-child")
                .directory(java.nio.file.Path.of(System.getProperty("user.dir")).toFile()).start();
        var output = new RecordingOutput();
        var errors = new RecordingOutput();
        PipeDrain stdout = drain(child.getInputStream(), output);
        PipeDrain stderr = drain(child.getErrorStream(), errors);
        try {
            var requests = child.getOutputStream();
            requests.write(frame("init", "initialize", "{\"protocolVersion\":\"2\",\"clientVersion\":\"pipe-test\",\"capabilities\":{"
                    + "\"assistantDeltas\":false,\"approvalRequests\":false,\"questionRequests\":false,"
                    + "\"artifactRanges\":false,\"workspaceDiffPages\":false}}").getBytes(StandardCharsets.UTF_8));
            requests.flush();
            assertFalse(output.await("init", 1).contains("\"error\""));
            requests.write(frame("never-completes", "session/content", contentParams()).getBytes(StandardCharsets.UTF_8));
            requests.flush();
            errors.awaitContains("CONTENT_ENTERED");
            requests.write(frame("pipe-cancel", "turn/cancel", cancelParams("pipe-original", false)).getBytes(StandardCharsets.UTF_8));
            requests.flush();
            assertTrue(output.await("pipe-cancel", 1).contains("\"commandKey\":\"pipe-original\""));
            assertFalse(output.contains("\"id\":\"never-completes\""));
            requests.close();
            assertTrue(child.waitFor(8, TimeUnit.SECONDS), "Child must finish after the bounded EOF drain without cancelling authority");
            assertEquals(0, child.exitValue());
            stdout.joinAndAssert(1000);
            stderr.joinAndAssert(1000);
            assertTrue(errors.contains("CHILD_DONE authorityCancelled=false"));
            assertFalse(output.contains("\"id\":\"never-completes\""));
            System.out.println("PIPE_ORACLE cancelBeforeReadRelease=true childExit=0 authorityCancelled=false");
        } finally {
            child.getOutputStream().close();
            if (child.isAlive()) {
                child.destroy();
                if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly();
                assertTrue(child.waitFor(3, TimeUnit.SECONDS));
            }
            stdout.joinAndAssert(1000);
            stderr.joinAndAssert(1000);
        }
    }

    /** Controlled transport-only child. It creates no model, database or business side effect. */
    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 1 || !(arguments[0].equals("--pipe-child") || arguments[0].equals("--half-close-child")))
            throw new IllegalArgumentException("child mode");
        boolean halfClose = arguments[0].equals("--half-close-child");
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var authority = (CodeSessionAuthority) Proxy.newProxyInstance(CodeSessionAuthority.class.getClassLoader(),
                new Class<?>[]{CodeSessionAuthority.class}, (proxy, method, values) -> {
                    if (method.getName().equals("content")) {
                        System.err.println("CONTENT_ENTERED");
                        return held;
                    }
                    if (method.getName().equals("cancel")) {
                        var original = (AppSessionProtocol.TurnCancelParams) values[0];
                        if (halfClose) {
                            var result = new CompletableFuture<AppSessionProtocol.SessionCommandResult>();
                            Thread completion = new Thread(() -> {
                                try {
                                    Thread.sleep(1_000);
                                    result.complete(unconfirmed(original.commandKey()));
                                } catch (InterruptedException interrupted) {
                                    result.completeExceptionally(interrupted);
                                    Thread.currentThread().interrupt();
                                }
                            }, "owned-finite-batch-authority");
                            completion.setDaemon(true);
                            completion.start();
                            return result;
                        }
                        return CompletableFuture.completedFuture(unconfirmed(original.commandKey()));
                    }
                    throw new AssertionError(method.getName());
                });
        new LongoAppServer("pipe-child", host(authority)).serve(System.in, System.out);
        if (held.isCancelled()) throw new AssertionError("Transport cancelled the authority stage");
        held.completeExceptionally(new IllegalStateException("late child result"));
        System.err.println("CHILD_DONE authorityCancelled=false");
    }

    private static PipeDrain drain(java.io.InputStream input, RecordingOutput output) {
        PipeDrain drain = new PipeDrain(input, output);
        drain.start();
        return drain;
    }

    private static final class PipeDrain extends Thread {
        private final java.io.InputStream input;
        private final RecordingOutput output;
        private final AtomicReference<Throwable> failure = new AtomicReference<>();

        PipeDrain(java.io.InputStream input, RecordingOutput output) {
            super("owned-session-pipe-drain");
            this.input = input;
            this.output = output;
            setDaemon(true);
        }

        @Override public void run() {
            try { input.transferTo(output); }
            catch (Throwable problem) { failure.set(problem); }
        }

        void joinAndAssert(long millis) throws InterruptedException {
            join(millis);
            assertFalse(isAlive(), "Owned child stream drain did not stop");
            assertNull(failure.get(), () -> "Owned child stream drain failed: " + failure.get());
        }
    }


    @Test
    void outputFailureStopsReaderWithoutCancellingAuthority() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var entered = new CountDownLatch(1);
        var fixture = new Fixture((proxy, method, arguments) -> {
            if (method.getName().equals("content")) {
                entered.countDown();
                return held;
            }
            if (method.getName().equals("cancel"))
                return CompletableFuture.completedFuture(unconfirmed(
                        ((AppSessionProtocol.TurnCancelParams) arguments[0]).commandKey()));
            throw new AssertionError(method.getName());
        });
        try {
            fixture.initialize();
            fixture.send("held-on-failure", "session/content", contentParams());
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            fixture.output.failWrites = true;
            fixture.send("output-failure", "turn/cancel", cancelParams("output-failure-original", false));
            assertTrue(fixture.output.failedWrite.await(3, TimeUnit.SECONDS));
            fixture.reader.join(3000);
            assertFalse(fixture.reader.isAlive(), "Output failure must stop the connection reader");
            fixture.assertOutcome();
            int before = fixture.output.lineCount();
            assertFalse(held.isDone());
            held.complete(new AppSessionProtocol.SessionReadResult(Map.of("late", true)));
            assertEquals(before, fixture.output.lineCount());
        } finally {
            fixture.close();
        }
    }


    @Test
    void idleShutdownWakesWaitingPipeReader() throws Exception {
        var fixture = new Fixture((proxy, method, arguments) -> {
            throw new AssertionError("Idle connection must not invoke authority");
        });
        try {
            fixture.initialize();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (fixture.reader.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline)
                Thread.sleep(1);
            assertEquals(Thread.State.TIMED_WAITING, fixture.reader.getState());
            assertTrue(fixture.server.shutdownIfIdle());
            fixture.reader.join(3000);
            assertFalse(fixture.reader.isAlive());
        } finally {
            fixture.close();
        }
    }


    @Test
    void finiteJsonBatchHalfCloseDrainsAcceptedResponse() throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        var child = new ProcessBuilder(java.nio.file.Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", classpath, SessionTransportPublicPipeCrossTest.class.getName(), "--half-close-child")
                .directory(java.nio.file.Path.of(System.getProperty("user.dir")).toFile()).start();
        var output = new RecordingOutput();
        var errors = new RecordingOutput();
        PipeDrain stdout = drain(child.getInputStream(), output);
        PipeDrain stderr = drain(child.getErrorStream(), errors);
        try {
            String batch = frame("init", "initialize", "{\"protocolVersion\":\"2\",\"clientVersion\":\"batch-test\",\"capabilities\":{"
                    + "\"assistantDeltas\":false,\"approvalRequests\":false,\"questionRequests\":false,"
                    + "\"artifactRanges\":false,\"workspaceDiffPages\":false}}")
                    + frame("half-close-cancel", "turn/cancel", cancelParams("half-close-original", false));
            child.getOutputStream().write(batch.getBytes(StandardCharsets.UTF_8));
            child.getOutputStream().close();
            assertFalse(output.await("init", 1).contains("\"error\""));
            assertTrue(output.await("half-close-cancel", 1).contains("\"commandKey\":\"half-close-original\""),
                    "Clean stdin EOF must preserve a finite admitted response while stdout is open");
            assertTrue(child.waitFor(5, TimeUnit.SECONDS));
            assertEquals(0, child.exitValue());
            stdout.joinAndAssert(1000);
            stderr.joinAndAssert(1000);
            System.out.println("HALF_CLOSE_ORACLE finiteBatchReply=true childExit=0");
        } finally {
            if (child.isAlive()) {
                child.destroy();
                if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly();
                assertTrue(child.waitFor(3, TimeUnit.SECONDS));
            }
            stdout.joinAndAssert(1000);
            stderr.joinAndAssert(1000);
        }
    }


    @Test
    void outputFailureAfterPublicEofEndsConnectionPromptly() throws Exception {
        var held = new CompletableFuture<AppSessionProtocol.SessionReadResult>();
        var cancel = new CompletableFuture<AppSessionProtocol.SessionCommandResult>();
        var readEntered = new CountDownLatch(1);
        var cancelEntered = new CountDownLatch(1);
        var eofRead = new CountDownLatch(1);
        var fixture = new Fixture((proxy, method, arguments) -> {
            if (method.getName().equals("content")) {
                readEntered.countDown();
                return held;
            }
            if (method.getName().equals("cancel")) {
                cancelEntered.countDown();
                return cancel;
            }
            throw new AssertionError(method.getName());
        }, input -> new java.io.FilterInputStream(input) {
            @Override public int read() throws java.io.IOException {
                int value = super.read();
                if (value < 0) eofRead.countDown();
                return value;
            }
            @Override public int read(byte[] bytes, int offset, int length) throws java.io.IOException {
                int count = super.read(bytes, offset, length);
                if (count < 0) eofRead.countDown();
                return count;
            }
        });
        try {
            fixture.initialize();
            fixture.send("eof-held", "session/content", contentParams());
            assertTrue(readEntered.await(3, TimeUnit.SECONDS));
            fixture.send("eof-output", "turn/cancel", cancelParams("eof-original", false));
            assertTrue(cancelEntered.await(3, TimeUnit.SECONDS));
            fixture.requests.close();
            assertTrue(eofRead.await(3, TimeUnit.SECONDS));
            fixture.output.failWrites = true;
            cancel.complete(unconfirmed("eof-original"));
            assertTrue(fixture.output.failedWrite.await(3, TimeUnit.SECONDS));
            fixture.reader.join(1500);
            assertFalse(fixture.reader.isAlive(),
                    "Output failure must end clean-EOF response drain without waiting for unresolved authority");
            assertFalse(held.isDone());
            assertFalse(cancel.isCancelled());
            fixture.assertOutcome();
        } finally {
            fixture.close();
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
