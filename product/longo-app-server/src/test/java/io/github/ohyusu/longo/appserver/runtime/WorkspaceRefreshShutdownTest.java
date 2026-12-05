package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import io.github.ohyusu.longo.appserver.protocol.ProtocolTransport;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(10)
class WorkspaceRefreshShutdownTest {
    @Test
    void waitsForAllThreeProjectionRepliesWithoutCancellingThem() throws Exception {
        try (var fixture = new Fixture()) {
            for (String method : List.of("session/open", "project/list", "session/list")) fixture.submit(method);
            var waiter = fixture.waitForRefresh();
            assertTrue(fixture.dispatcher.hasPending());
            assertFalse(waiter.result.isDone());
            fixture.reads.complete(reply());
            assertTrue(waiter.result.get(2, TimeUnit.SECONDS));
            assertFalse(fixture.dispatcher.hasPending());
        }
    }

    @Test
    void timeoutLeavesTheOriginalProjectionInFlight() {
        try (var fixture = new Fixture()) {
            fixture.submit("session/open");
            assertFalse(fixture.dispatcher.awaitWorkspaceRefresh(0));
            assertTrue(fixture.dispatcher.hasPending());
            assertFalse(fixture.reads.isCancelled());
        }
    }

    @Test
    void aPendingCommandPreventsWaitingForMixedWork() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.submit("session/open");
            fixture.submit("session/rename");
            assertFalse(fixture.startWaiter().result.get(2, TimeUnit.SECONDS));
            assertFalse(fixture.reads.isDone());
            assertFalse(fixture.write.isDone());
        }
    }

    @Test
    void aNewCommandEndsAnExistingWaitEvenIfItAlreadyCompleted() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.submit("project/list");
            var waiter = fixture.waitForRefresh();
            fixture.write.complete(reply());
            fixture.submit("session/rename");
            assertFalse(waiter.result.get(2, TimeUnit.SECONDS));
            assertFalse(fixture.reads.isDone());
        }
    }

    @Test
    void interruptionPreservesTheThreadFlagAndRefusesShutdown() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.submit("session/list");
            var waiter = fixture.waitForRefresh();
            waiter.thread.interrupt();
            assertFalse(waiter.result.get(2, TimeUnit.SECONDS));
            assertTrue(waiter.interrupted.get(2, TimeUnit.SECONDS));
            assertFalse(fixture.reads.isCancelled());
        }
    }

    private static AppServerRuntime.Dispatch reply() {
        return new AppServerRuntime.Dispatch("{}".getBytes(StandardCharsets.UTF_8), () -> {});
    }

    private record Waiter(Thread thread, CompletableFuture<Boolean> result, CompletableFuture<Boolean> interrupted) {}

    private static final class Fixture implements AutoCloseable {
        final CompletableFuture<AppServerRuntime.Dispatch> reads = new CompletableFuture<>();
        final CompletableFuture<AppServerRuntime.Dispatch> write = new CompletableFuture<>();
        final ProtocolTransport.Writer writer = new ProtocolTransport.Writer(OutputStream.nullOutputStream(),
                failure -> { throw new AssertionError(failure); });
        final AppRequestDispatcher dispatcher = new AppRequestDispatcher(
                request -> request.method().equals("session/rename") ? write : reads, writer,
                (request, failure) -> { throw new AssertionError(failure); },
                failure -> { throw new AssertionError(failure); });

        void submit(String method) {
            String json = "{\"jsonrpc\":\"2.0\",\"id\":\"" + method + "\",\"method\":\"" + method + "\",\"params\":{}}";
            dispatcher.submit(ProtocolJson.request(json.getBytes(StandardCharsets.UTF_8)));
        }

        Waiter startWaiter() {
            var result = new CompletableFuture<Boolean>();
            var interrupted = new CompletableFuture<Boolean>();
            Thread thread = new Thread(() -> {
                result.complete(dispatcher.awaitWorkspaceRefresh(TimeUnit.SECONDS.toNanos(5)));
                interrupted.complete(Thread.currentThread().isInterrupted());
            });
            thread.start();
            return new Waiter(thread, result, interrupted);
        }

        Waiter waitForRefresh() throws InterruptedException {
            Waiter waiter = startWaiter();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (waiter.thread.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            assertEquals(Thread.State.TIMED_WAITING, waiter.thread.getState());
            return waiter;
        }

        @Override public void close() {
            reads.complete(reply());
            write.complete(reply());
            dispatcher.close();
            writer.close();
        }
    }
}
