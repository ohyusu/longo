package io.github.ohyusu.longo.http;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import static org.junit.jupiter.api.Assertions.*;

class HttpRequestDispatcherTest {
    @TestFactory
    Stream<DynamicTest> boundedLanesRejectBeforeInvocationAndRetirementDiscardsTheirQueuedExchanges() {
        return Stream.of(
                new Lane(HttpRequestDispatcher.Kind.ORDINARY, 1, 1),
                new Lane(HttpRequestDispatcher.Kind.CONTROL, 2, 8),
                new Lane(HttpRequestDispatcher.Kind.RECOVERY_OBSERVATION, 2, 8))
                .map(lane -> DynamicTest.dynamicTest(lane.kind().name(), () -> verifyLane(lane)));
    }

    private static void verifyLane(Lane lane) throws Exception {
        var dispatcher = new HttpRequestDispatcher(1, 1);
        var entered = new CountDownLatch(lane.workers());
        var release = new CountDownLatch(1);
        var otherLanesDone = new CountDownLatch(HttpRequestDispatcher.Kind.values().length - 1);
        var unexpectedInvocations = new AtomicInteger();
        List<Exchange> running = new ArrayList<>();
        List<Exchange> queued = new ArrayList<>();
        List<Exchange> otherLanes = new ArrayList<>();
        try {
            for (int i = 0; i < lane.workers(); i++) {
                var exchange = new Exchange();
                running.add(exchange);
                dispatcher.dispatch(exchange, ignored -> {
                    entered.countDown();
                    awaitReleaseIgnoringInterruption(release);
                }, lane.kind());
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS), "Every worker in the selected lane is occupied");
            for (int i = 0; i < lane.capacity(); i++) {
                var exchange = new Exchange();
                queued.add(exchange);
                dispatcher.dispatch(exchange, ignored -> unexpectedInvocations.incrementAndGet(), lane.kind());
            }
            var refused = new Exchange();
            dispatcher.dispatch(refused, ignored -> unexpectedInvocations.incrementAndGet(), lane.kind());
            assertTrue(refused.closed.get(), "Capacity rejection closes only the unadmitted transport");
            queued.forEach(exchange -> assertFalse(exchange.closed.get()));

            for (var other : HttpRequestDispatcher.Kind.values()) {
                if (other == lane.kind()) continue;
                var exchange = new Exchange();
                otherLanes.add(exchange);
                dispatcher.dispatch(exchange, ignored -> otherLanesDone.countDown(), other);
            }
            assertTrue(otherLanesDone.await(3, TimeUnit.SECONDS), "A saturated lane must not consume the other lanes");

            dispatcher.retire();
            queued.forEach(exchange -> assertTrue(exchange.closed.get()));
            assertFalse(dispatcher.awaitTermination(System.nanoTime()),
                    "The expired absolute deadline cannot confirm a still-entered authority");
            assertFalse(dispatcher.isTerminated());
            for (var kind : HttpRequestDispatcher.Kind.values()) {
                var afterClose = new Exchange();
                dispatcher.dispatch(afterClose, ignored -> unexpectedInvocations.incrementAndGet(), kind);
                assertTrue(afterClose.closed.get(), "Retired dispatch never enters any authority");
            }
            assertEquals(0, unexpectedInvocations.get());
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            assertTrue(dispatcher.awaitTermination(deadline), "All lanes share this one absolute termination deadline");
            assertTrue(dispatcher.isTerminated());
            running.forEach(exchange -> assertTrue(exchange.closed.get()));
            otherLanes.forEach(exchange -> assertTrue(exchange.closed.get()));
        } finally {
            release.countDown();
            dispatcher.retire();
            assertTrue(dispatcher.awaitTermination(System.nanoTime() + TimeUnit.SECONDS.toNanos(3)));
        }
    }

    private static void awaitReleaseIgnoringInterruption(CountDownLatch release) {
        boolean interrupted = false;
        while (release.getCount() != 0) {
            try {
                release.await();
            } catch (InterruptedException stop) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private record Lane(HttpRequestDispatcher.Kind kind, int workers, int capacity) {}

    /** Only exchange ownership is exercised here; authenticated routing is covered by actual HTTP tests. */
    private static final class Exchange extends HttpExchange {
        private final AtomicBoolean closed = new AtomicBoolean();
        @Override public Headers getRequestHeaders() { return new Headers(); }
        @Override public Headers getResponseHeaders() { return new Headers(); }
        @Override public URI getRequestURI() { return URI.create("/"); }
        @Override public String getRequestMethod() { return "GET"; }
        @Override public HttpContext getHttpContext() { return null; }
        @Override public void close() { closed.set(true); }
        @Override public InputStream getRequestBody() { return InputStream.nullInputStream(); }
        @Override public OutputStream getResponseBody() { return OutputStream.nullOutputStream(); }
        @Override public void sendResponseHeaders(int status, long length) {}
        @Override public InetSocketAddress getRemoteAddress() { return null; }
        @Override public int getResponseCode() { return -1; }
        @Override public InetSocketAddress getLocalAddress() { return null; }
        @Override public String getProtocol() { return "HTTP/1.1"; }
        @Override public Object getAttribute(String name) { return null; }
        @Override public void setAttribute(String name, Object value) {}
        @Override public void setStreams(InputStream input, OutputStream output) {}
        @Override public HttpPrincipal getPrincipal() { return null; }
    }
}
