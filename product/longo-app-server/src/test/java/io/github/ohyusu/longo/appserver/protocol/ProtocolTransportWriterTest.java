package io.github.ohyusu.longo.appserver.protocol;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProtocolTransportWriterTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @Timeout(5)
    void postWriteFailureClosesTheTransport(boolean fatal) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        CountDownLatch failed = new CountDownLatch(1);
        AtomicReference<IOException> observed = new AtomicReference<>();
        AtomicInteger failures = new AtomicInteger();
        Throwable injected = fatal ? new LinkageError("post-write transition failed")
                : new IllegalStateException("post-write transition failed");
        try (var writer = new ProtocolTransport.Writer(output, failure -> {
            observed.set(failure);
            failures.incrementAndGet();
            failed.countDown();
        })) {
            writer.send("{}".getBytes(StandardCharsets.UTF_8), () -> throwUnchecked(injected));
            assertThat(failed.await(2, TimeUnit.SECONDS)).as("Every failed continuation must notify its transport owner").isTrue();
            assertThat(output.toString(StandardCharsets.UTF_8)).isEqualTo("{}\n");
            assertThat(observed.get()).hasMessage("Protocol post-write action failed");
            assertThat(observed.get().getCause()).isSameAs(injected);
            assertThatThrownBy(() -> writer.send(new byte[] {1}))
                .isInstanceOf(ProtocolTransport.TransportClosedException.class);
        }
        assertThat(failures.get()).isEqualTo(1);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    @Timeout(5)
    void uncheckedPhysicalWriteFailureClosesTheTransport(boolean fatal) throws Exception {
        CountDownLatch failed = new CountDownLatch(1);
        AtomicReference<IOException> observed = new AtomicReference<>();
        AtomicInteger failures = new AtomicInteger();
        AtomicInteger callbacks = new AtomicInteger();
        Throwable injected = fatal ? new LinkageError("physical output failed")
                : new IllegalStateException("physical output failed");
        OutputStream output = new OutputStream() {
            @Override public void write(int value) { throwUnchecked(injected); }
        };
        try (var writer = new ProtocolTransport.Writer(output, failure -> {
            observed.set(failure);
            failures.incrementAndGet();
            failed.countDown();
        })) {
            writer.send(new byte[] {1}, callbacks::incrementAndGet);
            assertThat(failed.await(2, TimeUnit.SECONDS)).as("A failed physical writer must notify its transport owner").isTrue();
            assertThat(observed.get().getCause()).isSameAs(injected);
            assertThatThrownBy(() -> writer.send(new byte[] {2}))
                .isInstanceOf(ProtocolTransport.TransportClosedException.class);
        }
        assertThat(callbacks.get()).isZero();
        assertThat(failures.get()).isEqualTo(1);
    }

    private static void throwUnchecked(Throwable failure) {
        if (failure instanceof Error fatal) throw fatal;
        throw (RuntimeException) failure;
    }

    @Test
    @Timeout(5)
    void slowReaderAppliesBoundedPhysicalWriteBackpressure() throws Exception {
        CountDownLatch writeEntered = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        CountDownLatch senderStarted = new CountDownLatch(1);
        CountDownLatch senderCompleted = new CountDownLatch(1);
        AtomicReference<IOException> observed = new AtomicReference<>();
        OutputStream output = new OutputStream() {
            private boolean first = true;

            @Override
            public void write(byte[] value, int offset, int length) throws IOException {
                if (first) {
                    first = false;
                    writeEntered.countDown();
                    try {
                        if (!releaseWrite.await(2, TimeUnit.SECONDS)) {
                            throw new IOException("Slow-reader fixture timed out");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException("Slow-reader fixture interrupted", interrupted);
                    }
                }
            }

            @Override
            public void write(int value) {
                // Discard the JSONL delimiter after the blocked frame.
            }
        };
        ProtocolTransport.Writer writer = new ProtocolTransport.Writer(output, observed::set);
        byte[] frame = new byte[AppProtocolLimits.MAX_FRAME_BYTES];
        writer.send(frame);
        assertThat(writeEntered.await(1, TimeUnit.SECONDS)).isTrue();
        writer.send(frame);
        writer.send(frame);
        writer.send(frame);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            executor.submit(() -> {
                senderStarted.countDown();
                writer.send(new byte[] {1});
                senderCompleted.countDown();
            });
            assertThat(senderStarted.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(senderCompleted.await(100, TimeUnit.MILLISECONDS)).isFalse();
            releaseWrite.countDown();
            assertThat(senderCompleted.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            executor.shutdownNow();
            releaseWrite.countDown();
            writer.close();
        }
        assertThat(observed.get()).isNull();
    }

    @Test
    @Timeout(5)
    void postWriteActionCanSendWhenConcurrentProducersRefillTheQueue() throws Exception {
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch beginFollowUp = new CountDownLatch(1);
        CountDownLatch followUpAttempted = new CountDownLatch(1);
        CountDownLatch followUpQueued = new CountDownLatch(1);
        CountDownLatch releaseWrites = new CountDownLatch(1);
        AtomicBoolean blockWrites = new AtomicBoolean();
        AtomicReference<IOException> observed = new AtomicReference<>();
        OutputStream output = new OutputStream() {
            @Override
            public void write(byte[] value, int offset, int length) throws IOException {
                if (blockWrites.get()) {
                    try {
                        if (!releaseWrites.await(3, TimeUnit.SECONDS)) {
                            throw new IOException("Test did not release the physical writer");
                        }
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException(interrupted);
                    }
                }
            }

            @Override
            public void write(int value) {}
        };
        ProtocolTransport.Writer writer = new ProtocolTransport.Writer(output, observed::set,
                TimeUnit.MILLISECONDS.toNanos(250));
        try {
            writer.send(new byte[] {1}, () -> {
                blockWrites.set(true);
                callbackEntered.countDown();
                await(beginFollowUp);
                followUpAttempted.countDown();
                writer.send(new byte[] {3});
                followUpQueued.countDown();
            });
            assertThat(callbackEntered.await(1, TimeUnit.SECONDS)).isTrue();
            // The first completed frame no longer consumes capacity. Refill all
            // 128 slots before its continuation attempts to produce another frame.
            for (int index = 0; index < 128; index++) {
                writer.send(new byte[] {2});
            }
            beginFollowUp.countDown();
            assertThat(followUpAttempted.await(1, TimeUnit.SECONDS)).isTrue();
            releaseWrites.countDown();
            assertThat(followUpQueued.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(observed.get()).isNull();
        } finally {
            beginFollowUp.countDown();
            releaseWrites.countDown();
            writer.close();
        }
    }

    @Test
    @Timeout(5)
    void closeDrainsFlushedActionsInWireOrder() {
        List<Integer> observedOrder = new CopyOnWriteArrayList<>();
        AtomicReference<IOException> failure = new AtomicReference<>();
        ProtocolTransport.Writer writer = new ProtocolTransport.Writer(OutputStream.nullOutputStream(), failure::set);
        for (int index = 0; index < 20; index++) {
            int value = index;
            writer.send(new byte[] {(byte) value}, () -> observedOrder.add(value));
        }

        writer.close();

        assertThat(observedOrder).containsExactlyElementsOf(java.util.stream.IntStream.range(0, 20).boxed().toList());
        assertThat(failure.get()).isNull();
    }

    @Test
    @Timeout(5)
    void postWriteActionCanCloseWithoutAwaitingItself() throws Exception {
        CountDownLatch closed = new CountDownLatch(1);
        AtomicReference<IOException> failure = new AtomicReference<>();
        ProtocolTransport.Writer writer = new ProtocolTransport.Writer(OutputStream.nullOutputStream(), failure::set);
        try {
            writer.send(new byte[] {1}, () -> {
                writer.close();
                closed.countDown();
            });
            assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(failure.get()).isNull();
        } finally {
            writer.close();
        }
    }

    @Test
    @Timeout(5)
    void writerFailureAndPostWriteCloseDoNotWaitForEachOther() throws Exception {
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch beginClose = new CountDownLatch(1);
        CountDownLatch callbackClosing = new CountDownLatch(1);
        CountDownLatch callbackClosed = new CountDownLatch(1);
        CountDownLatch failureHandled = new CountDownLatch(1);
        AtomicReference<ProtocolTransport.Writer> owner = new AtomicReference<>();
        AtomicInteger failures = new AtomicInteger();
        OutputStream output = new OutputStream() {
            private int frames;

            @Override
            public void write(byte[] value, int offset, int length) throws IOException {
                if (++frames == 2) {
                    await(callbackClosing);
                    throw new IOException("Physical writer failed during callback close");
                }
            }

            @Override
            public void write(int value) {}
        };
        ProtocolTransport.Writer writer = new ProtocolTransport.Writer(output, failure -> {
            failures.incrementAndGet();
            owner.get().close();
            failureHandled.countDown();
        });
        owner.set(writer);
        try {
            writer.send(new byte[] {1}, () -> {
                callbackEntered.countDown();
                await(beginClose);
                callbackClosing.countDown();
                writer.close();
                callbackClosed.countDown();
            });
            assertThat(callbackEntered.await(1, TimeUnit.SECONDS)).isTrue();
            writer.send(new byte[] {2});
            beginClose.countDown();
            assertThat(failureHandled.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(callbackClosed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(failures.get()).isEqualTo(1);
        } finally {
            beginClose.countDown();
            callbackClosing.countDown();
            writer.close();
        }
    }

    @Test
    @Timeout(5)
    void pendingPostWriteActionsStayBoundedAndDisconnectOnce() throws Exception {
        CountDownLatch callbackEntered = new CountDownLatch(1);
        CountDownLatch releaseCallback = new CountDownLatch(1);
        CountDownLatch failureHandled = new CountDownLatch(1);
        AtomicReference<IOException> observed = new AtomicReference<>();
        AtomicInteger failures = new AtomicInteger();
        AtomicInteger laterActions = new AtomicInteger();
        ProtocolTransport.Writer writer = new ProtocolTransport.Writer(OutputStream.nullOutputStream(), failure -> {
            observed.set(failure);
            failures.incrementAndGet();
            failureHandled.countDown();
        });
        try {
            writer.send(new byte[] {1}, () -> {
                callbackEntered.countDown();
                await(releaseCallback);
            });
            assertThat(callbackEntered.await(1, TimeUnit.SECONDS)).isTrue();
            for (int index = 0; index < 129; index++) {
                writer.send(new byte[] {2}, laterActions::incrementAndGet);
            }
            assertThat(failureHandled.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(observed.get()).hasMessage("Protocol post-write action capacity was exhausted");
            assertThat(failures.get()).isEqualTo(1);
            assertThat(laterActions.get()).isZero();
        } finally {
            releaseCallback.countDown();
            writer.close();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Test coordination timed out");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }

    @Test
    @Timeout(5)
    void fullQueueFailsAfterBoundedBackpressureWait() throws Exception {
        CountDownLatch writeEntered = new CountDownLatch(1);
        CountDownLatch releaseWrite = new CountDownLatch(1);
        CountDownLatch failed = new CountDownLatch(1);
        AtomicReference<IOException> observed = new AtomicReference<>();
        OutputStream output = new OutputStream() {
            @Override
            public void write(byte[] value, int offset, int length) throws IOException {
                writeEntered.countDown();
                try {
                    releaseWrite.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Slow-reader fixture interrupted", interrupted);
                }
            }

            @Override
            public void write(int value) {
                // Discard the JSONL delimiter after the blocked frame.
            }
        };
        ProtocolTransport.Writer writer =
                new ProtocolTransport.Writer(output, failure -> {
            observed.set(failure);
            failed.countDown();
        }, TimeUnit.MILLISECONDS.toNanos(50));
        try {
            byte[] frame = new byte[AppProtocolLimits.MAX_FRAME_BYTES];
            writer.send(frame);
            assertThat(writeEntered.await(1, TimeUnit.SECONDS)).isTrue();
            writer.send(frame);
            writer.send(frame);
            writer.send(frame);

            assertThatThrownBy(() -> writer.send(new byte[] {1}))
                .isInstanceOf(ProtocolTransport.TransportClosedException.class)
                .hasMessage("Protocol output backpressure deadline exceeded")
                .hasCauseInstanceOf(IOException.class);
            assertThat(failed.await(1, TimeUnit.SECONDS)).isTrue();
            assertThat(observed.get()).hasMessage("Protocol output queue did not drain before send deadline");
        } finally {
            releaseWrite.countDown();
            writer.close();
        }
    }
}
