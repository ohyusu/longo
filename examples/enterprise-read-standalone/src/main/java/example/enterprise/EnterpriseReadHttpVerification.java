package example.enterprise;

import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.service.application.ManagedApplicationFactory.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import tools.jackson.databind.json.JsonMapper;

/** Controlled loopback verification of the public reader callback; no database or qualification. */
public final class EnterpriseReadHttpVerification {
    private static final byte[] REPORT = "{\"reportId\":\"daily-sales\",\"value\":\"verified\"}".getBytes(StandardCharsets.UTF_8);

    public static void main(String[] args) throws Exception {
        if (args.length != 0) throw new IllegalArgumentException("This verifier takes no arguments");
        var checks = new LinkedHashMap<String, Object>();
        checks.put("completeResponse", ordinary(Body.COMPLETE));
        checks.put("bodyDeadline", stopped(false));
        checks.put("interruptedBody", stopped(true));
        checks.put("receiveBound", ordinary(Body.OVERSIZED));
        checks.put("alreadyCancelled", beforeDispatch(false));
        checks.put("alreadyExpired", beforeDispatch(true));
        System.out.println(JsonMapper.builder().build().writeValueAsString(Map.of(
                "jdk", System.getProperty("java.version"), "checks", checks,
                "productionQualification", "NOT_EVALUATED")));
    }

    private static Map<String, Object> ordinary(Body body) throws Exception {
        try (var fixture = new Fixture(body)) {
            Observation observed = fixture.start(Instant.now().plusSeconds(3), false).get(4, TimeUnit.SECONDS);
            ToolResult result = observed.result();
            if (body == Body.COMPLETE) {
                check(result.outcome() == ToolResult.Outcome.SUCCEEDED, "Complete response must remain successful");
                check(result.requireTextOnly().equals(new String(REPORT, StandardCharsets.UTF_8)), "Exact response changed");
            } else {
                check(result.outcome() == ToolResult.Outcome.KNOWN_FAILURE
                        && result.disposition() == ToolResult.Disposition.STOP
                        && result.errorCode().equals("read.unavailable"), "Oversized body must stop the reader");
            }
            check(fixture.calls.get() == 1, "Reader must make exactly one business HTTP call");
            return description(observed, fixture.calls.get());
        }
    }

    private static Map<String, Object> stopped(boolean interrupt) throws Exception {
        try (var fixture = new Fixture(Body.STALLED)) {
            long budgetMillis = interrupt ? 5_000 : 500;
            Future<Observation> original = fixture.start(Instant.now().plusMillis(budgetMillis), false);
            check(fixture.headers.await(2, TimeUnit.SECONDS), "Fixture did not send headers and first body byte");
            if (interrupt) fixture.readerThread.get().interrupt();
            Observation observed = original.get(2, TimeUnit.SECONDS);
            ToolResult result = observed.result();
            check(result.outcome() == ToolResult.Outcome.UNKNOWN
                    && result.disposition() == ToolResult.Disposition.STOP
                    && result.errorCode().equals(interrupt ? "read.interrupted" : "read.timeout"),
                    "Incomplete dispatched response must stop with an unknown outcome");
            check(!interrupt || observed.interrupted(), "Reader must preserve the interrupt flag");
            check(observed.elapsedMillis() < 1_500, "Incomplete body exceeded the bounded completion window");
            check(fixture.calls.get() == 1, "Timeout or interruption must not redispatch");
            // Keep the server body blocked: this detects a wait timeout that forgets to cancel its HTTP owner.
            long closeStarted = System.nanoTime();
            fixture.callers.submit(() -> { fixture.instance.close(); return null; }).get(2, TimeUnit.SECONDS);
            long closeMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closeStarted);
            check(fixture.releaseBody.getCount() == 1, "Fixture released the body before owner close completed");
            var details = new LinkedHashMap<>(description(observed, fixture.calls.get()));
            details.put("deadlineMillis", budgetMillis);
            details.put("ownerClosedWithBodyBlocked", true);
            details.put("ownerCloseMillis", closeMillis);
            return details;
        }
    }

    private static Map<String, Object> beforeDispatch(boolean expired) throws Exception {
        try (var fixture = new Fixture(Body.COMPLETE)) {
            Instant deadline = expired ? Instant.now().minusMillis(1) : Instant.now().plusSeconds(3);
            Observation observed = fixture.start(deadline, !expired).get(1, TimeUnit.SECONDS);
            check(observed.result().outcome() == ToolResult.Outcome.KNOWN_FAILURE
                    && observed.result().errorCode().equals("read.cancelled"), "Pre-dispatch cancellation must stop");
            check(fixture.calls.get() == 0 && fixture.credentialReads.get() == 0,
                    "A cancelled reader must not resolve credentials or dispatch");
            return description(observed, fixture.calls.get());
        }
    }

    private static Map<String, Object> description(Observation observed, int calls) {
        return Map.of("outcome", observed.result().outcome().name(),
                "disposition", observed.result().disposition().name(),
                "errorCode", observed.result().errorCode(), "elapsedMillis", observed.elapsedMillis(),
                "businessHttpCalls", calls, "interruptPreserved", observed.interrupted());
    }

    private static void check(boolean accepted, String message) {
        if (!accepted) throw new AssertionError(message);
    }

    private record Observation(ToolResult result, long elapsedMillis, boolean interrupted) {}
    private enum Body { COMPLETE, STALLED, OVERSIZED }

    private static final class Fixture implements AutoCloseable {
        private final CountDownLatch headers = new CountDownLatch(1);
        private final CountDownLatch releaseBody = new CountDownLatch(1);
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicInteger credentialReads = new AtomicInteger();
        private final AtomicReference<Thread> readerThread = new AtomicReference<>();
        private final ExecutorService workers = Executors.newFixedThreadPool(2);
        private final ExecutorService callers = Executors.newFixedThreadPool(2);
        private final HttpServer server;
        private final Instance instance;

        private Fixture(Body mode) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(workers);
            server.createContext("/reports/daily-sales", exchange -> {
                calls.incrementAndGet();
                try (exchange) {
                    byte[] body = mode == Body.OVERSIZED ? new byte[65_537] : REPORT;
                    exchange.sendResponseHeaders(200, body.length);
                    if (mode == Body.STALLED) {
                        exchange.getResponseBody().write(body, 0, 1);
                        exchange.getResponseBody().flush();
                        headers.countDown();
                        if (!releaseBody.await(8, TimeUnit.SECONDS)) throw new java.io.IOException("Fixture body wait expired");
                        exchange.getResponseBody().write(body, 1, body.length - 1);
                    } else {
                        exchange.getResponseBody().write(body);
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } catch (java.io.IOException disconnected) {
                    // Cancelling the original exchange or rejecting an oversized body may close this socket.
                }
            });
            server.start();
            try {
                URI endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
                instance = new EnterpriseReadFactory().open(EnterpriseReadFactory.definition(endpoint), credential -> {
                    credentialReads.incrementAndGet();
                    return "owned-loopback-fixture";
                });
            } catch (RuntimeException | Error failure) {
                server.stop(0); workers.shutdownNow(); callers.shutdownNow(); throw failure;
            }
        }

        private Future<Observation> start(Instant deadline, boolean cancelled) {
            return callers.submit(() -> {
                readerThread.set(Thread.currentThread());
                var invocation = new ToolInvocation(RunId.of("http-verification"), TurnId.of("provider-1"),
                        ToolCallId.of("read-1"), EnterpriseReadFactory.SPEC.name(),
                        ToolInput.json("{\"period\":\"today\"}"), Map.of());
                var request = new OnlineReadRequest(EnterpriseReadAccess.ALICE, EnterpriseReadAccess.OWNER,
                        TurnRef.of(SessionRef.of("http-verification", "session"), "turn"),
                        EnterpriseReadAccess.REPORT, invocation);
                long started = System.nanoTime();
                ToolResult result = instance.onlineReaders().get(EnterpriseReadFactory.SPEC.name())
                        .read(request, new ToolExecutionContext(deadline, () -> cancelled));
                return new Observation(result, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                        Thread.currentThread().isInterrupted());
            });
        }

        public void close() throws Exception {
            releaseBody.countDown();
            server.stop(0);
            callers.shutdownNow();
            workers.shutdownNow();
            try {
                instance.close();
            } finally {
                check(callers.awaitTermination(2, TimeUnit.SECONDS), "Reader threads did not stop");
                check(workers.awaitTermination(2, TimeUnit.SECONDS), "Business API threads did not stop");
            }
        }
    }
}
