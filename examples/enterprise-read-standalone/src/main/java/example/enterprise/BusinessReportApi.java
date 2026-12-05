package example.enterprise;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Owned loopback business API. It independently verifies the current credential and trusted actor. */
public final class BusinessReportApi implements AutoCloseable {
    private final HttpServer server;
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private final EnterpriseReadAccess access;
    public final AtomicReference<String> credential = new AtomicReference<>("fixture-read-key-v1");
    public final AtomicInteger acceptedReads = new AtomicInteger();
    public final AtomicReference<Hold> next = new AtomicReference<>();

    public BusinessReportApi(EnterpriseReadAccess access) throws Exception {
        this.access = access;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.setExecutor(workers);
        server.createContext("/reports/", exchange -> {
            try (exchange) {
                var headers = exchange.getRequestHeaders();
                byte[] body = exchange.getRequestBody().readNBytes(4097);
                boolean allowed = exchange.getRequestMethod().equals("POST")
                        && exchange.getRequestURI().getPath().equals("/reports/daily-sales")
                        && ("Bearer " + credential.get()).equals(headers.getFirst("Authorization"))
                        && EnterpriseReadAccess.ALICE.issuerId().equals(headers.getFirst("X-Actor-Issuer"))
                        && EnterpriseReadAccess.ALICE.subjectId().equals(headers.getFirst("X-Actor-Subject"))
                        && EnterpriseReadAccess.ALICE.kind().name().equals(headers.getFirst("X-Actor-Kind"))
                        && EnterpriseReadAccess.REPORT.tenantId().equals(headers.getFirst("X-Tenant"))
                        && EnterpriseReadAccess.REPORT.applicationId().equals(headers.getFirst("X-Application"))
                        && access.resourceAllowed.get() && body.length <= 4096
                        && "{\"period\":\"today\"}".equals(new String(body, StandardCharsets.UTF_8));
                if (!allowed) { exchange.sendResponseHeaders(403, -1); return; }
                acceptedReads.incrementAndGet();
                Hold hold = next.getAndSet(null);
                if (hold != null) {
                    hold.entered.countDown();
                    try { if (!hold.release.await(15, TimeUnit.SECONDS)) { exchange.sendResponseHeaders(504, -1); return; } }
                    catch (InterruptedException stopped) { Thread.currentThread().interrupt(); exchange.sendResponseHeaders(503, -1); return; }
                }
                byte[] output = "{\"reportId\":\"daily-sales\",\"value\":\"controlled-sensitive-report\"}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, output.length); exchange.getResponseBody().write(output);
            }
        });
        server.start();
    }

    public URI uri() { return URI.create("http://127.0.0.1:" + server.getAddress().getPort()); }
    public Hold holdNext() { Hold hold = new Hold(); if (!next.compareAndSet(null, hold)) throw new IllegalStateException("Already held"); return hold; }
    public void close() throws Exception {
        Hold hold = next.getAndSet(null); if (hold != null) hold.release.countDown();
        server.stop(0); workers.shutdownNow();
        if (!workers.awaitTermination(5, TimeUnit.SECONDS)) throw new IllegalStateException("Business API shutdown unconfirmed");
    }
    public static final class Hold {
        public final CountDownLatch entered = new CountDownLatch(1);
        public final CountDownLatch release = new CountDownLatch(1);
    }
}
