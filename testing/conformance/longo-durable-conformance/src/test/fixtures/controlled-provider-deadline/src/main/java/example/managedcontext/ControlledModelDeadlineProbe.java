package example.managedcontext;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import example.managedchild.ControlledChildModel;
import example.managedmemory.ControlledMemoryModel;
import example.managedsummary.ControlledSummaryModel;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import tools.jackson.databind.json.JsonMapper;

/** Runs only the actual four controlled model adapters against one owned raw loopback peer. */
public final class ControlledModelDeadlineProbe {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("MODEL SCENARIO OWNED_DIRECTORY");
        String kind = args[0], scenario = args[1];
        Path owned = Path.of(args[2]);
        Files.createDirectories(owned);
        byte[] response = response(kind, scenario);
        AtomicBoolean cancellation = new AtomicBoolean();
        boolean deadlineCase = scenario.equals("headers-deadline") || scenario.startsWith("body-deadline");
        boolean blockCallback = scenario.endsWith("-callback");
        CountDownLatch callbackEntered = new CountDownLatch(1), releaseCallback = new CountDownLatch(1);
        Map<String, Object> observation = new LinkedHashMap<>();
        observation.put("model", kind);
        observation.put("scenario", scenario);
        observation.put("java", Runtime.version().toString());
        observation.put("responseBytes", response.length);
        try (Peer peer = new Peer(response, scenario)) {
            AgentModel model = create(kind, peer.endpoint(), owned);
            CompletableFuture<Void> closing = null;
            CompletableFuture<ModelResponse> result = null;
            Thread cancellationThread = null;
            boolean completed = false, succeeded = false;
            String failure = "";
            long started = System.nanoTime();
            try {
                Instant deadline = Instant.now().plusMillis(deadlineCase ? 600 : 10000);
                var context = new ModelCallContext(RunId.of("controlled-run"), TurnId.of("controlled-turn"),
                        deadline, cancellation::get).physicalAttempt(1, deadline);
                var request = new ModelRequest(List.of(AgentMessage.user(MessageId.of("input"), "probe")),
                        List.of(), Map.of());
                result = model.generate(request, context, ignored -> {}).toCompletableFuture();
                if (blockCallback) result.whenComplete((answer, error) -> {
                    callbackEntered.countDown();
                    try { releaseCallback.await(5, TimeUnit.SECONDS); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                });
                if (!peer.entered.await(2, TimeUnit.SECONDS)) throw new AssertionError("No actual HTTP entry");
                if (!scenario.equals("complete") && !scenario.equals("limit-exact")
                        && !scenario.equals("overflow") && !scenario.equals("headers-deadline"))
                    observation.put("blockedBodyReaderObserved", awaitBodyReader(model.getClass().getName()));
                if (scenario.startsWith("token-cancel")) cancellation.set(true);
                if (scenario.startsWith("future-cancel")) {
                    var target = result;
                    cancellationThread = new Thread(() -> target.cancel(true), "owned-caller-cancel");
                    cancellationThread.setDaemon(true);
                    cancellationThread.start();
                }
                if (scenario.equals("close")) closing = closeAsync((AutoCloseable) model);
                if (blockCallback) {
                    if (!callbackEntered.await(1500, TimeUnit.MILLISECONDS))
                        throw new AssertionError("External callback did not enter");
                    completed = result.isDone();
                    observation.put("resultDoneBeforePeerObservation", completed);
                    observation.put("peerDisconnectedBeforeAwaitingResult", peer.disconnected.get(1500, TimeUnit.MILLISECONDS));
                }
                try {
                    ModelResponse answer = result.get(1500, TimeUnit.MILLISECONDS);
                    completed = true;
                    succeeded = true;
                    if (!answer.message().requireTextOnly().startsWith("OK"))
                        throw new AssertionError("Exact controlled answer was not decoded");
                } catch (ExecutionException | CancellationException rejected) {
                    completed = true;
                    Throwable cause = rejected;
                    while ((cause instanceof ExecutionException || cause instanceof CompletionException)
                            && cause.getCause() != null) cause = cause.getCause();
                    failure = cause.getClass().getSimpleName();
                } catch (TimeoutException pending) {
                    failure = "STILL_PENDING";
                }
                long resultMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
                boolean expectedSuccess = scenario.equals("complete") || scenario.equals("limit-exact");
                boolean closedAtBoundary = expectedSuccess || peer.disconnected.get(1500, TimeUnit.MILLISECONDS);
                if (closing != null) closing.get(1500, TimeUnit.MILLISECONDS);
                boolean closeCompleted = closing == null || closeCompleted(closing);
                boolean passed = completed && succeeded == expectedSuccess && closedAtBoundary && closeCompleted;
                if (scenario.equals("overflow")) passed &= failure.equals("IllegalStateException");
                if (scenario.startsWith("future-cancel")) passed &= failure.equals("CancellationException");
                if (scenario.startsWith("token-cancel")) passed &= failure.equals("AgentCancellationException");
                if (deadlineCase) passed &= failure.equals("HttpTimeoutException");
                if (scenario.equals("close")) passed &= failure.equals("IllegalStateException");
                observation.put("resultCompletedBeforeCleanup", completed);
                observation.put("resultSucceeded", succeeded);
                observation.put("failure", failure);
                observation.put("resultMillis", resultMillis);
                observation.put("peerDisconnectRequired", !expectedSuccess);
                observation.put("peerObservedClientDisconnectBeforeCleanup", expectedSuccess ? null : closedAtBoundary);
                observation.put("closeCompletedBeforeCleanup", closing == null ? null : closeCompleted);
                observation.put("passed", passed);
            } catch (TimeoutException noDisconnect) {
                observation.put("resultCompletedBeforeCleanup", completed);
                observation.put("resultSucceeded", succeeded);
                observation.put("failure", failure);
                observation.put("peerObservedClientDisconnectBeforeCleanup", false);
                observation.put("closeCompletedBeforeCleanup", closing == null ? null : closeCompleted(closing));
                observation.put("passed", false);
            } finally {
                // Cleanup cannot turn an unconfirmed observed boundary into a passing result.
                if (blockCallback) {
                    observation.put("externalCallbackEnteredBeforeRelease", callbackEntered.getCount() == 0);
                    observation.put("callbackHeldDuringPeerObservation", releaseCallback.getCount() != 0);
                    releaseCallback.countDown();
                }
                peer.close();
                if (closing == null) closing = closeAsync((AutoCloseable) model);
                closing.get(3, TimeUnit.SECONDS);
                if (result != null && !result.isDone()) result.cancel(true);
                if (cancellationThread != null) {
                    cancellationThread.join(2000);
                    if (cancellationThread.isAlive()) throw new IllegalStateException("Owned cancellation did not exit");
                }
                observation.put("ownedCleanupCompleted", true);
                observation.put("requestCount", peer.requests);
            }
        }
        String serialized = JSON.writeValueAsString(observation);
        Files.writeString(owned.resolve("result.json"), serialized + "\n", StandardOpenOption.CREATE_NEW);
        System.out.println(serialized);
        if (!Boolean.TRUE.equals(observation.get("passed"))) System.exit(1);
    }

    private static boolean closeCompleted(CompletableFuture<Void> closing) {
        return closing.isDone() && !closing.isCompletedExceptionally();
    }

    /** Old adapters block here; the subscriber candidate has no blocking reader to find. */
    private static boolean awaitBodyReader(String modelClass) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
        do {
            for (StackTraceElement[] stack : Thread.getAllStackTraces().values()) {
                boolean modelFrame = Arrays.stream(stack).anyMatch(frame -> frame.getClassName().equals(modelClass));
                boolean bodyRead = Arrays.stream(stack).anyMatch(frame -> frame.getClassName().equals("java.io.InputStream")
                        && frame.getMethodName().equals("readNBytes"));
                if (modelFrame && bodyRead) return true;
            }
            Thread.sleep(5);
        } while (System.nanoTime() < until);
        return false;
    }

    private static CompletableFuture<Void> closeAsync(AutoCloseable model) {
        var result = new CompletableFuture<Void>();
        Thread thread = new Thread(() -> {
            try { model.close(); result.complete(null); }
            catch (Exception error) { result.completeExceptionally(error); }
        }, "owned-model-close");
        thread.setDaemon(true);
        thread.start();
        return result;
    }

    private static AgentModel create(String kind, URI endpoint, Path owned) throws Exception {
        return switch (kind) {
            case "child" -> new ControlledChildModel(endpoint, "owned-fixture-token", owned.resolve("entries"));
            case "memory" -> new ControlledMemoryModel(endpoint, "owned-fixture-token", owned.resolve("entries"));
            case "summary" -> new ControlledSummaryModel(endpoint, "owned-fixture-token", owned.resolve("entries"));
            case "context" -> new ContextApplicationFactory.ControlledHttpModel(endpoint, "owned-fixture-token",
                    new ContextApplicationFactory.Probe(owned));
            default -> throw new IllegalArgumentException("Unknown model");
        };
    }

    private static byte[] response(String kind, String scenario) {
        var value = new LinkedHashMap<String, Object>();
        value.put("schema", "example." + kind + "-model-response/1");
        value.put("text", "OK");
        if (kind.equals("child")) value.put("toolCalls", List.of());
        if (!kind.equals("context")) value.put("usage", AgentObservationCodec.encodeUsage(ModelUsage.tokens(1, 1)));
        byte[] simple = JSON.writeValueAsBytes(value);
        if (scenario.equals("limit-exact") || scenario.equals("overflow")) {
            int maximum = scenario.equals("limit-exact") ? 65536 : 65537;
            value.put("text", "OK" + "x".repeat(maximum - simple.length));
        }
        return JSON.writeValueAsBytes(value);
    }

    private static final class Peer implements AutoCloseable {
        private final ServerSocket listener;
        private final Thread thread;
        private final AtomicBoolean cleanup = new AtomicBoolean();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CompletableFuture<Boolean> disconnected = new CompletableFuture<>();
        private volatile Socket connection;
        private volatile int requests;

        private Peer(byte[] response, String scenario) throws IOException {
            listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            thread = new Thread(() -> serve(response, scenario), "owned-controlled-peer");
            thread.setDaemon(true);
            thread.start();
        }

        private URI endpoint() { return URI.create("http://127.0.0.1:" + listener.getLocalPort() + "/"); }

        private void serve(byte[] response, String scenario) {
            try (Socket socket = listener.accept()) {
                connection = socket;
                socket.setSoTimeout(6000);
                var input = new BufferedInputStream(socket.getInputStream());
                String first = line(input);
                if (!first.startsWith("POST ")) throw new IOException("Expected original POST");
                int length = 0;
                for (String header; !(header = line(input)).isEmpty();) {
                    if (header.toLowerCase(Locale.ROOT).startsWith("content-length:"))
                        length = Integer.parseInt(header.substring(header.indexOf(':') + 1).strip());
                }
                if (length < 1 || length > 1048576 || input.readNBytes(length).length != length)
                    throw new IOException("Request body boundary");
                requests++;
                boolean complete = scenario.equals("complete") || scenario.equals("limit-exact");
                var output = socket.getOutputStream();
                if (!scenario.equals("headers-deadline")) {
                    int declaredLength = scenario.equals("overflow") ? response.length + 1024 : response.length;
                    output.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                            + declaredLength + "\r\nConnection: keep-alive\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    output.write(response, 0, complete || scenario.equals("overflow") ? response.length : 1);
                    output.flush();
                }
                entered.countDown();
                if (complete) return;
                if (input.read() == -1 && !cleanup.get()) disconnected.complete(true);
            } catch (SocketTimeoutException staleConnection) {
                disconnected.complete(false);
            } catch (IOException reset) {
                if (!cleanup.get()) disconnected.complete(true);
            }
        }

        private static String line(InputStream input) throws IOException {
            var bytes = new ByteArrayOutputStream();
            for (int next; (next = input.read()) != -1;) {
                if (next == '\n') return bytes.toString(StandardCharsets.US_ASCII).stripTrailing();
                if (bytes.size() >= 16384) throw new IOException("Header bound");
                bytes.write(next);
            }
            throw new EOFException("Incomplete request");
        }

        @Override public void close() throws Exception {
            cleanup.set(true);
            listener.close();
            Socket current = connection;
            if (current != null) current.close();
            thread.join(2000);
            if (thread.isAlive()) throw new IllegalStateException("Owned peer did not exit");
        }
    }
}
