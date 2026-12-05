package io.github.ohyusu.longo.mcp;

import java.util.Arrays;
import java.util.concurrent.CompletionException;
import io.github.ohyusu.longo.api.runtime.CancellationToken;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** One owned modern stdio connection. Bounds count RPC exchanges, never remote executing handlers. */
final class McpStdioChannel implements AutoCloseable {
    static final String VERSION = "2026-07-28";
    static final int MAX_FRAME = 1_048_576;
    static final int MAX_PENDING = 32;
    static final int MAX_REQUESTS = 4096;
    private static final ObjectMapper JSON = McpCodec.JSON;
    private static final String SUB_ID = "io.modelcontextprotocol/subscriptionId";
    private final Process process;
    private final Duration timeout;
    private final Duration closeTimeout;
    private final OutputStream stdin;
    private final Object lifecycle = new Object();
    private final Map<String, Pending> pending = new HashMap<>();
    private final Set<String> retired = new HashSet<>();
    private final ArrayBlockingQueue<Outbound> writes = new ArrayBlockingQueue<>(MAX_PENDING * 2);
    private final String nonce = UUID.randomUUID().toString();
    private final Thread writer;
    private final Thread reader;
    private final Thread stderr;
    private final AtomicLong catalogGeneration = new AtomicLong();
    private long sequence;
    private volatile boolean closing;
    private volatile boolean stdinClosed;
    private volatile String subscriptionId;

    static McpStdioChannel launch(McpServerSpec spec) {
        // Caller has completed Host authorization. No shell or dependency installation is used.
        ProcessBuilder builder = new ProcessBuilder(spec.command()).directory(spec.directory().toFile());
        builder.environment().clear();
        builder.environment().putAll(spec.environment());
        try { return new McpStdioChannel(builder.start(), spec.requestTimeout(), spec.closeTimeout()); }
        catch (IOException failure) { throw new McpFailure("mcp.start-failed", false); }
    }

    // Package-private seam permits deterministic IO/admission tests without production scheduler hooks.
    McpStdioChannel(Process process, Duration timeout, Duration closeTimeout) {
        this.process = process;
        this.timeout = timeout;
        this.closeTimeout = closeTimeout;
        this.stdin = process.getOutputStream();
        writer = thread("writer", this::writeLoop);
        reader = thread("stdout", this::readLoop);
        stderr = thread("stderr", this::drainError);
        writer.start(); reader.start(); stderr.start();
    }
    private Thread thread(String role, Runnable task) {
        Thread result = new Thread(task, "cfa-mcp-" + role + "-" + nonce);
        result.setDaemon(true);
        return result;
    }

    long catalogGeneration() { return catalogGeneration.get(); }
    JsonNode request(String method, Map<String, Object> params) {
        return request(method, params, () -> {}, () -> false, Instant.now().plus(timeout));
    }
    JsonNode request(String method, Map<String, Object> params, Runnable currentAuthorization,
            CancellationToken cancellation, Instant deadline) {
        Runnable guarded = () -> {
            if (cancellation.isCancellationRequested() || !Instant.now().isBefore(deadline))
                throw new McpFailure("mcp.cancelled-or-timeout", false);
            currentAuthorization.run();
            if (cancellation.isCancellationRequested() || !Instant.now().isBefore(deadline))
                throw new McpFailure("mcp.cancelled-or-timeout", false);
        };
        Pending request = enqueue(method, params, guarded, false);
        return await(request, cancellation, deadline);
    }
    void subscribeTools() {
        Pending request = enqueue("subscriptions/listen", Map.of("notifications", Map.of("toolsListChanged", true)),
                () -> {}, true);
        JsonNode acknowledgement = await(request, () -> false, Instant.now().plus(timeout));
        if (!"notifications/subscriptions/acknowledged".equals(acknowledgement.path("method").asString()))
            throw new McpFailure("mcp.subscription-rejected", false);
    }

    private Pending enqueue(String method, Map<String, Object> params, Runnable authorization, boolean subscription) {
        synchronized (lifecycle) {
            if (closing) throw new McpFailure("mcp.closed", false);
            if (pending.size() >= MAX_PENDING || sequence >= MAX_REQUESTS)
                throw new McpFailure("mcp.capacity", false);
            if (subscription && subscriptionId != null) throw new McpFailure("mcp.subscription-exists", false);
            String id = nonce + ":" + ++sequence;
            Map<String, Object> envelope = new HashMap<>(params);
            envelope.put("_meta", Map.of("io.modelcontextprotocol/protocolVersion", VERSION,
                    "io.modelcontextprotocol/clientInfo", Map.of("name", "longo", "version", "1"),
                    "io.modelcontextprotocol/clientCapabilities", Map.of()));
            byte[] bytes = frame(Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", envelope));
            Pending request = new Pending(id, authorization, subscription);
            pending.put(id, request);
            if (subscription) subscriptionId = id;
            // Reserve one cancellation-notification slot per maximum pending exchange.
            if (writes.remainingCapacity() <= MAX_PENDING || !writes.offer(new Outbound(bytes, request))) {
                pending.remove(id); retired.add(id);
                if (subscription) subscriptionId = null;
                throw new McpFailure("mcp.capacity", false);
            }
            return request;
        }
    }
    private JsonNode await(Pending request, CancellationToken cancellation, Instant deadline) {
        long budget = Math.max(0, Math.min(timeout.toNanos(), Duration.between(Instant.now(), deadline).toNanos()));
        long end = System.nanoTime() + budget;
        for (;;) {
            // The same request lock orders authoritative response versus cancellation/deadline.
            synchronized (request) {
                if (request.reply.isDone()) return completed(request);
            }
            if (cancellation.isCancellationRequested() || System.nanoTime() >= end || Thread.currentThread().isInterrupted()) {
                cancel(request, "mcp.cancelled-or-timeout");
                return completed(request);
            }
            try { return request.reply.get(Math.min(TimeUnit.MILLISECONDS.toNanos(20), Math.max(1, end - System.nanoTime())),
                    TimeUnit.NANOSECONDS); }
            catch (TimeoutException ignored) { }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt(); cancel(request, "mcp.interrupted"); return completed(request);
            } catch (ExecutionException failed) { throw (McpFailure) failed.getCause(); }
        }
    }
    private JsonNode completed(Pending request) {
        try { return request.reply.join(); }
        catch (CompletionException failure) { throw (McpFailure) failure.getCause(); }
    }
    private void cancel(Pending request, String code) {
        boolean notify;
        synchronized (request) {
            if (request.reply.isDone()) return;
            notify = request.state == State.DISPATCHED;
            if (request.state == State.NEW) request.state = State.CANCELLED;
            request.reply.completeExceptionally(new McpFailure(code, notify));
        }
        retire(request);
        if (notify) {
            byte[] bytes = frame(Map.of("jsonrpc", "2.0", "method", "notifications/cancelled",
                    "params", Map.of("requestId", request.id)));
            // Best effort only: queue acceptance is not a receipt of remote cancellation.
            boolean queued;
            synchronized (lifecycle) { queued = closing || writes.offer(new Outbound(bytes, null)); }
            if (!queued) fail("mcp.cancel-notification-capacity");
        }
    }
    private void retire(Pending request) {
        synchronized (lifecycle) {
            pending.remove(request.id, request); retired.add(request.id);
            if (request.subscription && request.id.equals(subscriptionId)) subscriptionId = null;
        }
    }

    private void writeLoop() {
        try {
            while (!closing) {
                Outbound outbound = writes.poll(100, TimeUnit.MILLISECONDS);
                if (outbound == null) continue;
                Pending request = outbound.request;
                if (request != null) {
                    synchronized (request) { if (request.state != State.NEW || request.reply.isDone()) continue; }
                    try { request.authorization.run(); }
                    catch (RuntimeException denied) {
                        synchronized (request) {
                            if (request.state == State.NEW && !request.reply.isDone()) {
                                request.state = State.CANCELLED;
                                request.reply.completeExceptionally(new McpFailure(denied instanceof McpFailure mcp ? mcp.code : "mcp.permission-denied", false));
                            }
                        }
                        retire(request); continue;
                    }
                    synchronized (request) {
                        if (request.state != State.NEW || request.reply.isDone()) continue;
                        if (closing) {
                            request.state = State.CANCELLED;
                            request.reply.completeExceptionally(new McpFailure("mcp.closed", false));
                            continue;
                        }
                        // Admission occurs before the first possible pipe write, including partial writes.
                        request.state = State.DISPATCHED;
                    }
                } else if (closing) continue;
                stdin.write(outbound.bytes);
                stdin.flush();
            }
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        catch (IOException | RuntimeException broken) { fail("mcp.transport-write"); }
        finally {
            // The writer owns stdin. A stuck close remains part of its real, bounded join proof.
            try { stdin.close(); stdinClosed = true; }
            catch (IOException failure) { if (!closing) fail("mcp.stdin-close"); }
        }
    }

    private void readLoop() {
        try (InputStream input = process.getInputStream()) {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            long total = 0;
            for (int next; (next = input.read()) >= 0;) {
                if (++total > 64L * MAX_FRAME) throw new IOException("stdout budget");
                if (next == '\n') {
                    if (line.size() == 0) throw new IOException("empty frame");
                    receive(JSON.readTree(StrictJsonReader.read(line.toByteArray(), MAX_FRAME).bytes()));
                    line.reset();
                } else {
                    if (line.size() >= MAX_FRAME) throw new IOException("frame budget");
                    line.write(next);
                }
            }
            if (!closing) fail("mcp.transport-eof");
        } catch (McpFailure protocol) { if (!closing) fail(protocol.code); }
        catch (IOException | RuntimeException malformed) { if (!closing) fail("mcp.protocol-or-read"); }
    }
    private void receive(JsonNode message) {
        if (!message.isObject() || !"2.0".equals(message.path("jsonrpc").asString()))
            throw new McpFailure("mcp.invalid-envelope", true);
        if (message.has("method")) {
            if (message.has("id")) throw new McpFailure("mcp.server-request-unsupported", true);
            notification(message); return;
        }
        JsonNode id = message.get("id");
        if (id == null || !id.isString() || message.has("result") == message.has("error"))
            throw new McpFailure("mcp.invalid-response", true);
        Pending request;
        synchronized (lifecycle) {
            request = pending.get(id.asString());
            if (request == null) {
                if (retired.contains(id.asString())) return; // Bounded original IDs only; no new admission.
                throw new McpFailure("mcp.unknown-response-id", true);
            }
        }
        synchronized (request) {
            if (request.state != State.DISPATCHED) throw new McpFailure("mcp.response-before-dispatch", true);
            if (request.subscription) throw new McpFailure("mcp.subscription-ended", true);
            if (!request.reply.isDone()) request.reply.complete(message);
        }
        retire(request);
    }
    private void notification(JsonNode message) {
        String method = message.path("method").asString();
        String id = message.path("params").path("_meta").path(SUB_ID).asString();
        Pending request;
        synchronized (lifecycle) { request = pending.get(id); }
        if (request == null || !request.subscription || !id.equals(subscriptionId))
            throw new McpFailure("mcp.unsupported-notification", true);
        synchronized (request) {
            if (request.state != State.DISPATCHED) throw new McpFailure("mcp.notification-before-dispatch", true);
            if ("notifications/subscriptions/acknowledged".equals(method)) {
                if (request.reply.isDone() || !message.path("params").path("notifications").path("toolsListChanged").asBoolean())
                    throw new McpFailure("mcp.invalid-subscription-ack", true);
                request.reply.complete(message);
            } else if ("notifications/tools/list_changed".equals(method)) {
                if (!request.reply.isDone()) throw new McpFailure("mcp.unacknowledged-subscription", true);
                catalogGeneration.incrementAndGet();
            } else throw new McpFailure("mcp.unsupported-notification", true);
        }
    }
    private void drainError() {
        try (InputStream error = process.getErrorStream()) {
            byte[] buffer = new byte[4096]; long total = 0;
            for (int count; (count = error.read(buffer)) >= 0;) {
                total += count;
                if (total > MAX_FRAME) { fail("mcp.stderr-budget"); return; }
            }
        } catch (IOException failure) { if (!closing) fail("mcp.stderr-read"); }
    }
    private void fail(String code) { stop(code, true); }
    private void stop(String code, boolean destroy) {
        Pending[] active;
        synchronized (lifecycle) {
            if (!closing) catalogGeneration.incrementAndGet();
            closing = true;
            active = pending.values().toArray(Pending[]::new);
            writes.clear();
        }
        for (Pending request : active) {
            synchronized (request) {
                boolean dispatched = request.state == State.DISPATCHED;
                if (!dispatched) request.state = State.CANCELLED;
                request.reply.completeExceptionally(new McpFailure(code, dispatched));
            }
            retire(request);
        }
        // Nonblocking fault path; only close() may confirm real process and IO-thread termination.
        if (destroy) process.destroy();
        writer.interrupt();
    }
    @Override public void close() {
        long end = System.nanoTime() + closeTimeout.toNanos();
        stop("mcp.closed", false);
        try {
            // Portable graceful shutdown is stdin EOF; escalate only inside the same close budget.
            if (!process.waitFor(Math.max(1, remainingMillis(end) / 3), TimeUnit.MILLISECONDS)) {
                process.destroy();
                if (!process.waitFor(Math.max(1, remainingMillis(end) / 2), TimeUnit.MILLISECONDS)) process.destroyForcibly();
            }
            if (!process.waitFor(Math.max(1, remainingMillis(end)), TimeUnit.MILLISECONDS))
                throw new McpFailure("mcp.close-unconfirmed", true);
            // Process death breaks a real pipe write. Do not synchronously close a stream before that proof.
            for (Thread owned : new Thread[] {writer, reader, stderr}) {
                long remaining = remainingMillis(end);
                if (remaining > 0) owned.join(remaining);
                if (owned.isAlive()) throw new McpFailure("mcp.close-unconfirmed", true);
            }
            if (!stdinClosed) throw new McpFailure("mcp.close-unconfirmed", true);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw new McpFailure("mcp.close-unconfirmed", true);
        }
    }
    private static long remainingMillis(long end) { return Math.max(0, TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime())); }
    private static byte[] frame(Map<String, Object> value) {
        byte[] json = JSON.writeValueAsBytes(value);
        if (json.length > MAX_FRAME) throw new McpFailure("mcp.request-budget", false);
        byte[] result = Arrays.copyOf(json, json.length + 1); result[json.length] = '\n'; return result;
    }
    private enum State { NEW, DISPATCHED, CANCELLED }
    private record Outbound(byte[] bytes, Pending request) { }
    private static final class Pending {
        final String id; final Runnable authorization; final boolean subscription;
        final CompletableFuture<JsonNode> reply = new CompletableFuture<>();
        State state = State.NEW;
        Pending(String id, Runnable authorization, boolean subscription) {
            this.id = id; this.authorization = authorization; this.subscription = subscription;
        }
    }
}
