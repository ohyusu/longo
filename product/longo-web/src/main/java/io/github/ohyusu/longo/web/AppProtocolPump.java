package io.github.ohyusu.longo.web;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.LongoAppServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Keeps the Java-authoritative App Server alive across WebSocket reconnects.
 */
final class AppProtocolPump implements AutoCloseable {
    private final LongoAppServer server;
    private final CompletableFuture<Void> stopped = new CompletableFuture<>();
    private final BoundedFrameInputStream input = new BoundedFrameInputStream();
    private final Thread worker;

    AppProtocolPump(LongoAppServer server, Consumer<String> outbound, Consumer<Throwable> failure,
            Runnable completed) {
        this.server = Objects.requireNonNull(server, "server");
        Objects.requireNonNull(outbound, "outbound");
        Objects.requireNonNull(failure, "failure");
        Objects.requireNonNull(completed, "completed");
        OutputStream output = new LineOutputStream(outbound);
        worker = new Thread(() -> {
            Throwable failureCause = null;
            try {
                server.serve(input, output);
            } catch (Throwable problem) {
                failureCause = problem;
            } finally {
                // Never acknowledge requests after the only consumer exits.
                input.close();
            }
            if (failureCause == null) {
                completed.run();
                stopped.complete(null);
            } else {
                failure.accept(failureCause);
                stopped.completeExceptionally(failureCause);
            }
        }, "compileflow-web-app-protocol");
        worker.setDaemon(true);
        worker.start();
    }

    boolean submit(String payload, Runnable afterAccepted) {
        return input.offer(payload, afterAccepted);
    }

    boolean shutdownIfIdle() throws IOException {
        return server.shutdownIfIdle();
    }

    void awaitStopped() throws IOException, InterruptedException {
        try {
            stopped.get(8, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException failure) {
            throw new IOException("App Protocol did not complete idle shutdown", failure);
        }
    }

    @Override
    public void close() {
        input.close();
        if (Thread.currentThread() == worker) {
            return;
        }
        try {
            worker.join(TimeUnit.SECONDS.toMillis(5));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (worker.isAlive()) {
            worker.interrupt();
        }
    }

    private static final class LineOutputStream extends OutputStream {
        private final Consumer<String> outbound;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream(4_096);

        private LineOutputStream(Consumer<String> outbound) {
            this.outbound = outbound;
        }

        @Override
        public synchronized void write(int value) throws IOException {
            if (value == '\n') {
                publish();
                return;
            }
            if (line.size() >= AppProtocolLimits.MAX_FRAME_BYTES) {
                throw new IOException("App Protocol output frame is too large");
            }
            line.write(value);
        }

        @Override
        public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, bytes.length);
            for (int index = offset; index < offset + length; index++) {
                write(bytes[index] & 0xff);
            }
        }

        @Override
        public synchronized void close() throws IOException {
            if (line.size() != 0) {
                throw new IOException("App Protocol output ended with a partial frame");
            }
        }

        private void publish() throws IOException {
            byte[] bytes = line.toByteArray();
            line.reset();
            if (bytes.length == 0) {
                throw new IOException("App Protocol emitted an empty frame");
            }
            outbound.accept(new String(bytes, StandardCharsets.UTF_8));
        }
    }
}
