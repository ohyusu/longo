package io.github.ohyusu.longo.examples;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Small external consumer for the public App Protocol.
 *
 * <p>The consumer deliberately starts {@code LongoAppServerMain}
 * as a separate process. It does not instantiate a Product Host, service or
 * store, and it does not use test-only assembly classes. The only wire input
 * is JSONL App Protocol; the command body below is the canonical public
 * cfa.command-intent/1 submit shape.</p>
 */
public final class ManagedAppServerPublicConsumer {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String HOST =
            "io.github.ohyusu.longo.producthost.session.ManagedSessionProductHost";
    private static final String APP_SERVER =
            "io.github.ohyusu.longo.appserver.LongoAppServerMain";
    private static final String INTENT = "cfa.command-intent/1";
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration SHUTDOWN_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration READINESS_TIMEOUT = Duration.ofMinutes(2);

    private ManagedAppServerPublicConsumer() {}

    public static void main(String[] args) throws Exception {
        try {
            run();
        } catch (StageFailure failure) {
            System.out.println("STATUS=BLOCKED stage=" + failure.stage + " detail=" + oneLine(failure.getMessage()));
            System.exit(2);
        }
    }

    private static void run() throws Exception {
        if (Runtime.version().feature() < 21) {
            fail("JAVA_RUNTIME_UNSUPPORTED", "Managed App Server requires Java 21 or later");
        }
        String config = requiredEnv("LONGO_MANAGED_CONFIGURATION_FILE");
        String workerHome = requiredEnv("LONGO_WORKER_HOME");
        requireFile(config, "CONFIGURATION_MISSING");
        requireDirectory(workerHome, "WORKER_HOME_MISSING");
        String classPath = System.getenv().getOrDefault("LONGO_RUNTIME_CLASSPATH", System.getProperty("java.class.path"));
        if (classPath.isBlank()) fail("RUNTIME_CLASSPATH_MISSING", "No runtime classpath is available");
        String canonicalHome;
        try { canonicalHome = Path.of(workerHome).toRealPath().toString(); }
        catch (IOException unavailable) { fail("WORKER_HOME_UNAVAILABLE", "Worker home cannot be resolved"); return; }

        Process process = new ProcessBuilder(javaBinary(), "-Duser.home=" + canonicalHome,
                "-Dlongo.appserver.host=" + HOST, "-cp", classPath, APP_SERVER)
                .redirectErrorStream(false)
                .start();
        StringBuilder stderr = new StringBuilder();
        Thread diagnostics = new Thread(() -> copyDiagnostics(process, stderr), "app-server-stderr");
        diagnostics.setDaemon(true);
        diagnostics.start();
        try (Rpc rpc = new Rpc(process)) {
            JsonNode initialized = rpc.call("initialize", "initialize", Map.of(
                    "protocolVersion", "2",
                    "clientVersion", "managed-appserver-public-consumer/1",
                    "capabilities", Map.of("assistantDeltas", false, "approvalRequests", true,
                            "questionRequests", true, "artifactRanges", true, "workspaceDiffPages", true)));
            report("INITIALIZED", initialized);

            JsonNode authority = rpc.call("authority", "session/authority", Map.of());
            report("AUTHORITY", authority);
            if (!authority.path("result").path("available").asBoolean(false))
                fail("AUTHORITY_UNAVAILABLE", authority.toString());
            if (!"MANAGED".equals(required(authority, "result", "mode").stringValue()))
                fail("MANAGED_AUTHORITY_REQUIRED", authority.toString());
            String releaseRef = required(authority, "result", "defaultCreateRequest", "releaseRef").stringValue();

            JsonNode scopeFrame = rpc.call("scope", "session/creationScope", Map.of());
            JsonNode scope = required(scopeFrame, "result", "declaration", "scope");
            report("CREATION_SCOPE", scopeFrame);

            JsonNode created = rpc.call("create", "session/create", Map.of(
                    "parentScope", scope.stringValue(), "commandKey", "managed-public-consumer-create",
                    "intentVersion", INTENT, "request", Map.of("releaseRef", releaseRef), "retryOriginal", false));
            report("CREATE", created);
            JsonNode declaration = required(created, "result", "declaration");
            String disposition = required(created, "result", "disposition").stringValue();
            if (!"ACCEPTED".equals(disposition)) fail("CREATE_REJECTED", created.toString());
            JsonNode session = required(declaration, "receipt", "result", "sessionRef");
            String sessionScope = required(session, "scope").stringValue();
            String sessionId = required(session, "sessionId").stringValue();

            JsonNode readiness;
            long readinessDeadline = System.nanoTime() + READINESS_TIMEOUT.toNanos();
            while (true) {
                long remaining = readinessDeadline - System.nanoTime();
                if (remaining <= 0) { fail("READY_NOT_REACHED", "Workspace readiness deadline elapsed"); }
                readiness = rpc.call("ready", "session/workspaceReadiness",
                        Map.of("scope", sessionScope, "sessionId", sessionId), Duration.ofNanos(remaining));
                String state = required(readiness, "result", "state").stringValue();
                if ("READY".equals(state) || "UNKNOWN".equals(state)
                        || System.nanoTime() >= readinessDeadline) break;
                try { Thread.sleep(250); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    fail("READY_WAIT_INTERRUPTED", "Readiness wait was interrupted");
                }
            }
            report("WORKSPACE_READINESS", readiness);
            String readinessState = required(readiness, "result", "state").stringValue();
            if (!"READY".equals(readinessState)) fail("READY_NOT_REACHED", readiness.toString());

            JsonNode submitted = rpc.call("submit", "session/submit", Map.of(
                    "scope", sessionScope, "sessionId", sessionId, "commandKey", "managed-public-consumer-submit",
                    "intentVersion", INTENT, "request", Map.of("input", Map.of("content",
                            java.util.List.of(Map.of("type", "text", "text", "public consumer probe")))),
                    "retryOriginal", false));
            report("SUBMIT", submitted);
            String submitDisposition = required(submitted, "result", "disposition").stringValue();
            if (!"ACCEPTED".equals(submitDisposition)) fail("SUBMIT_REJECTED", submitted.toString());
            JsonNode turn = required(submitted, "result", "declaration", "receipt", "result", "turnRef");
            String turnId = required(turn, "turnId").stringValue();
            verifyTurnIdentity(turn, sessionScope, sessionId, turnId);

            JsonNode read = rpc.call("read", "turn/read",
                    Map.of("scope", sessionScope, "sessionId", sessionId, "turnId", turnId));
            report("TURN_READ", read);
            verifyTurnRead(read, sessionScope, sessionId, turnId);
        } finally {
            // Rpc.close owns bounded process/reader cleanup. Diagnostic collection must not replace its first failure.
            try { diagnostics.join(2_000); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            synchronized (stderr) {
                if (!process.isAlive() && process.exitValue() != 0 && stderr.length() > 0)
                    System.out.println("APP_SERVER_STDERR=" + oneLine(stderr.toString()));
            }
        }
        if (process.exitValue() != 0) fail("APP_SERVER_EXIT", Integer.toString(process.exitValue()));
        System.out.println("STATUS=PASS stage=CREATE_READY_SUBMIT_READ");
    }

    private static void verifyTurnIdentity(JsonNode turnRef, String scope, String sessionId, String turnId) {
        JsonNode session = required(turnRef, "sessionRef");
        if (scope == null || sessionId == null || turnId == null
                || !scope.equals(required(session, "scope").stringValue())
                || !sessionId.equals(required(session, "sessionId").stringValue())
                || !turnId.equals(required(turnRef, "turnId").stringValue()))
            fail("TURN_REFERENCE_MISMATCH", turnRef.toString());
    }

    static void verifyTurnRead(JsonNode read, String scope, String sessionId, String turnId) {
        JsonNode declaration = required(read, "result", "declaration");
        if (declaration.has("error") || declaration.has("reply")
                || !"1".equals(required(declaration, "apiVersion").stringValue())
                || !scope.equals(required(declaration, "readCut", "scope").stringValue()))
            fail("TURN_READ_FAILED", declaration.toString());
        JsonNode turn = required(declaration, "turn");
        verifyTurnIdentity(required(turn, "turnRef"), scope, sessionId, turnId);
        JsonNode state = required(turn, "progress", "state");
        if (!state.isTextual() || !java.util.Set.of("QUEUED", "RUNNING", "WAITING", "BLOCKED", "TERMINAL")
                .contains(state.stringValue()))
            fail("TURN_PROGRESS_INVALID", state.toString());
    }

    /** Sequential RPC owner; the package-private timeout seam is exercised by the standalone probe. */
    static final class Rpc implements AutoCloseable {
        private final Process process;
        private final BufferedReader reader;
        private final BufferedWriter writer;
        private final Duration requestTimeout;
        private final Duration shutdownTimeout;
        private final ExecutorService exchangeWorker;
        private boolean closed;

        Rpc(Process process) {
            this(process, REQUEST_TIMEOUT, SHUTDOWN_TIMEOUT);
        }

        Rpc(Process process, Duration requestTimeout, Duration shutdownTimeout) {
            this.process = Objects.requireNonNull(process, "process");
            this.requestTimeout = positive(requestTimeout);
            this.shutdownTimeout = positive(shutdownTimeout);
            this.reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            this.writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            this.exchangeWorker = Executors.newSingleThreadExecutor(task -> {
                Thread worker = new Thread(task, "managed-appserver-consumer-rpc-" + process.pid());
                worker.setDaemon(true);
                return worker;
            });
        }

        JsonNode call(String id, String method, Map<String, Object> params) throws IOException {
            return call(id, method, params, requestTimeout);
        }

        JsonNode call(String id, String method, Map<String, Object> params, Duration remaining) throws IOException {
            if (closed) throw new IllegalStateException("RPC owner is closed");
            Duration timeout = positive(remaining).compareTo(requestTimeout) < 0 ? remaining : requestTimeout;
            var response = exchangeWorker.submit(() -> exchange(id, method, params));
            try {
                return response.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException timeoutFailure) {
                response.cancel(true);
                StageFailure failure = new StageFailure("RPC_RESPONSE_TIMEOUT", "No response for " + method, timeoutFailure);
                abort(failure);
                throw failure;
            } catch (InterruptedException interrupted) {
                response.cancel(true);
                Thread.currentThread().interrupt();
                StageFailure failure = new StageFailure("RPC_INTERRUPTED", "Interrupted while awaiting " + method, interrupted);
                abort(failure);
                throw failure;
            } catch (ExecutionException failed) {
                Throwable cause = failed.getCause();
                if (cause instanceof IOException io) throw io;
                if (cause instanceof RuntimeException runtime) throw runtime;
                if (cause instanceof Error error) throw error;
                throw new IOException("RPC failed for " + method, cause);
            }
        }

        private JsonNode exchange(String id, String method, Map<String, Object> params) throws IOException {
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("jsonrpc", "2.0"); frame.put("id", id); frame.put("method", method); frame.put("params", params);
            writer.write(JSON.writeValueAsString(frame)); writer.newLine(); writer.flush();
            String line;
            while ((line = reader.readLine()) != null) {
                JsonNode response = JSON.readTree(line);
                if (response.has("id") && id.equals(response.path("id").stringValue())) {
                    if (response.has("error")) throw new StageFailure(method.toUpperCase(), response.toString());
                    return response;
                }
            }
            throw new StageFailure("APP_SERVER_EXITED", "No response for " + method + "; processAlive=" + process.isAlive());
        }

        private void abort(Throwable primary) {
            process.destroyForcibly();
            try { close(); }
            catch (IOException cleanup) { primary.addSuppressed(cleanup); }
        }

        @Override public void close() throws IOException {
            if (closed) return;
            closed = true;
            exchangeWorker.shutdownNow();
            IOException failure = null;
            try { process.getOutputStream().close(); }
            catch (IOException closeFailure) { failure = closeFailure; }
            boolean interrupted = Thread.interrupted();
            try {
                long deadline = System.nanoTime() + shutdownTimeout.toNanos();
                boolean forced = false;
                while (process.isAlive()) {
                    long left = deadline - System.nanoTime();
                    if (left <= 0) {
                        if (forced) {
                            throw new IOException("App Server exit was not confirmed after forced termination");
                        }
                        process.destroyForcibly();
                        forced = true;
                        deadline = System.nanoTime() + shutdownTimeout.toNanos();
                        continue;
                    }
                    try { process.waitFor(left, TimeUnit.NANOSECONDS); }
                    catch (InterruptedException stop) {
                        interrupted = true;
                        process.destroyForcibly();
                    }
                }
                deadline = System.nanoTime() + shutdownTimeout.toNanos();
                while (!exchangeWorker.isTerminated()) {
                    long left = deadline - System.nanoTime();
                    if (left <= 0) throw new IOException("RPC reader did not stop after App Server exit");
                    try { exchangeWorker.awaitTermination(left, TimeUnit.NANOSECONDS); }
                    catch (InterruptedException stop) { interrupted = true; }
                }
                reader.close();
            } catch (IOException cleanup) {
                if (failure == null) failure = cleanup; else failure.addSuppressed(cleanup);
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            if (failure != null) throw failure;
        }

        private static Duration positive(Duration value) {
            Objects.requireNonNull(value, "timeout");
            if (value.isZero() || value.isNegative() || value.compareTo(Duration.ofMinutes(2)) > 0)
                throw new IllegalArgumentException("Timeout must be positive and at most two minutes");
            return value;
        }
    }

    private static JsonNode required(JsonNode node, String... path) {
        JsonNode value = node;
        for (String segment : path) value = value.path(segment);
        if (value.isMissingNode() || value.isNull() || (value.isTextual() && value.stringValue().isBlank()))
            fail("PROTOCOL_SHAPE_INVALID", String.join(".", path));
        return value;
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) fail("" + name + "_MISSING", "Required environment variable is absent");
        return value;
    }

    private static void requireFile(String value, String stage) {
        try { if (!Path.of(value).isAbsolute() || !Files.isRegularFile(Path.of(value))) fail(stage, "path is not an absolute regular file"); }
        catch (RuntimeException invalid) { fail(stage, "path is invalid"); }
    }

    private static void requireDirectory(String value, String stage) {
        try { if (!Path.of(value).isAbsolute() || !Files.isDirectory(Path.of(value))) fail(stage, "path is not an absolute directory"); }
        catch (RuntimeException invalid) { fail(stage, "path is invalid"); }
    }

    private static String javaBinary() { return Path.of(System.getProperty("java.home"), "bin", "java").toString(); }

    private static void copyDiagnostics(Process process, StringBuilder destination) {
        try (BufferedReader errors = process.errorReader()) {
            String line;
            while ((line = errors.readLine()) != null) {
                synchronized (destination) {
                    int remaining = 8192 - destination.length();
                    if (remaining > 0) destination.append(line, 0, Math.min(line.length(), remaining));
                    if (destination.length() < 8192) destination.append(' ');
                }
            }
        } catch (IOException ignored) { }
    }

    private static void report(String stage, JsonNode frame) {
        String digest = Integer.toHexString(frame.toString().hashCode());
        System.out.println("STAGE=" + stage + " responseHash=" + digest);
    }

    private static String oneLine(String value) { return value.replace('\n', ' ').replace('\r', ' '); }

    private static void fail(String stage, String message) { throw new StageFailure(stage, message); }

    private static final class StageFailure extends RuntimeException {
        private final String stage;
        StageFailure(String stage, String message) { this(stage, message, null); }
        StageFailure(String stage, String message, Throwable cause) { super(Objects.requireNonNull(message), cause); this.stage = stage; }
    }
}