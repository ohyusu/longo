package io.github.ohyusu.longo.examples;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Standalone regression probe; this deliberately has no JUnit or Maven execution dependency.
 *
 * <p>Compile this file together with the current ManagedAppServerPublicConsumer.java using
 * {@code javac --release 17 -cp <jackson-classpath> -d <fresh-classes> <both-source-files>}.
 * Run {@code java -cp <fresh-classes>:<jackson-classpath>
 * io.github.ohyusu.longo.examples.ManagedAppServerPublicConsumerProbe} under a 30-second outer deadline.
 * This consumer runs with Jackson alone.
 * Five real child-process scenarios must print PASS. The peer is only a controlled JSONL
 * transport fixture; this does not validate the managed Session implementation.</p>
 */
public final class ManagedAppServerPublicConsumerProbe {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration REQUEST = Duration.ofSeconds(2);
    private static final Duration STOP = Duration.ofMillis(500);

    private ManagedAppServerPublicConsumerProbe() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 1) { peer(args[0]); return; }
        turnRead();
        normal();
        timeout("silent");
        timeout("partial");
        earlyExit();
        remoteFailure();
        System.out.println("PASS managed-appserver-consumer bounded RPC scenarios=5");
    }

    private static void turnRead() {
        var turn = Map.of("turnRef", Map.of("sessionRef", Map.of("scope", "scope", "sessionId", "s"), "turnId", "t"),
                "progress", Map.of("state", "RUNNING"));
        var read = JSON.valueToTree(Map.of("result", Map.of("declaration", Map.of(
                "apiVersion", "1", "turn", turn, "readCut", Map.of("scope", "scope")))));
        ManagedAppServerPublicConsumer.verifyTurnRead(read, "scope", "s", "t");
        var error = JSON.valueToTree(Map.of("result", Map.of("declaration", Map.of(
                "apiVersion", "1", "reply", "error", "error", Map.of("code", "NOT_FOUND")))));
        rejectRead(error, "scope", "s", "t");
        rejectRead(read, "other", "s", "t");
        rejectRead(read, "scope", "other", "t");
        rejectRead(read, "scope", "s", "other");
        System.out.println("PASS ongoing turn and declared read failure or wrong reference");
    }

    private static void rejectRead(tools.jackson.databind.JsonNode read, String scope, String session, String turn) {
        try { ManagedAppServerPublicConsumer.verifyTurnRead(read, scope, session, turn); }
        catch (RuntimeException rejected) { return; }
        throw new AssertionError("Turn read passed without the original observation");
    }

    private static void normal() throws Exception {
        Process child = start("normal");
        try {
            try (var rpc = new ManagedAppServerPublicConsumer.Rpc(child, REQUEST, STOP)) {
                for (String id : new String[]{"first", "second"}) {
                    var response = rpc.call(id, "initialize", Map.of());
                    require(id.equals(response.path("id").stringValue()), "Response identity changed");
                    require(response.path("result").path("accepted").asBoolean(), "Response was not read");
                }
            }
            stopped(child);
            require(child.exitValue() == 0, "Normal EOF should permit graceful child exit");
            System.out.println("PASS normal repeated response and graceful exit");
        } finally { cleanup(child); }
    }

    private static void timeout(String mode) throws Exception {
        Process child = start(mode);
        long started = System.nanoTime();
        try {
            try (var rpc = new ManagedAppServerPublicConsumer.Rpc(child, REQUEST, STOP)) {
                RuntimeException failure = null;
                try { rpc.call("held", "initialize", Map.of(), Duration.ofMillis(800)); }
                catch (RuntimeException expected) { failure = expected; }
                require(failure != null && failure.getCause() instanceof TimeoutException,
                        mode + " must preserve the response timeout as the first cause");
                stopped(child);
                try {
                    rpc.call("forbidden", "initialize", Map.of());
                    throw new AssertionError("A timed-out owner admitted another RPC");
                } catch (IllegalStateException closed) {
                    require(closed.getMessage().contains("closed"), "Owner was not quarantined");
                }
            }
            require(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5), "Timeout exceeded its cleanup bound");
            System.out.println("PASS " + mode + " response deadline, child exit and reader stop");
        } finally { cleanup(child); }
    }

    private static void earlyExit() throws Exception {
        Process child = start("early-exit");
        try {
            RuntimeException failure = null;
            try (var rpc = new ManagedAppServerPublicConsumer.Rpc(child, REQUEST, STOP)) {
                rpc.call("gone", "initialize", Map.of());
            } catch (RuntimeException expected) { failure = expected; }
            require(failure != null && failure.getCause() == null && failure.getMessage().contains("No response for initialize"),
                    "Early EOF must remain the primary failure");
            stopped(child);
            require(child.exitValue() == 7, "Early child exit code changed");
            System.out.println("PASS early exit keeps EOF cause");
        } finally { cleanup(child); }
    }

    private static void remoteFailure() throws Exception {
        Process child = start("remote-error");
        try {
            RuntimeException failure = null;
            try (var rpc = new ManagedAppServerPublicConsumer.Rpc(child, REQUEST, STOP)) {
                rpc.call("bad", "initialize", Map.of());
            } catch (RuntimeException expected) { failure = expected; }
            require(failure != null && failure.getMessage().contains("controlled-remote-error"),
                    "Forced cleanup replaced the original remote error");
            stopped(child);
            System.out.println("PASS remote failure survives forced cleanup");
        } finally { cleanup(child); }
    }

    private static Process start(String mode) throws Exception {
        var command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), ManagedAppServerPublicConsumerProbe.class.getName(), mode)
                .redirectError(ProcessBuilder.Redirect.INHERIT);
        command.environment().clear();
        return command.start();
    }

    private static void peer(String mode) throws Exception {
        try (var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = input.readLine()) != null) {
                var request = JSON.readTree(line);
                if (mode.equals("early-exit")) System.exit(7);
                if (mode.equals("partial")) { System.out.print("{"); System.out.flush(); }
                if (mode.equals("silent") || mode.equals("partial")) new CountDownLatch(1).await();
                var response = mode.equals("remote-error")
                        ? Map.of("jsonrpc", "2.0", "id", request.path("id").stringValue(),
                                "error", Map.of("code", -32000, "message", "controlled-remote-error"))
                        : Map.of("jsonrpc", "2.0", "id", request.path("id").stringValue(),
                                "result", Map.of("accepted", true));
                System.out.println(JSON.writeValueAsString(response)); System.out.flush();
                if (mode.equals("remote-error")) new CountDownLatch(1).await();
            }
        }
    }

    private static void stopped(Process child) {
        require(!child.isAlive(), "Owned child remains alive");
        String owner = "managed-appserver-consumer-rpc-" + child.pid();
        require(Thread.getAllStackTraces().keySet().stream().noneMatch(t -> t.isAlive() && t.getName().equals(owner)),
                "Owned RPC reader remains blocked");
    }

    private static void cleanup(Process child) throws Exception {
        if (child.isAlive()) {
            child.destroyForcibly();
            require(child.waitFor(2, TimeUnit.SECONDS), "Probe could not stop its exact child");
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
