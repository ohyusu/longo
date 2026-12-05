package io.github.ohyusu.longo.appserver.protocol;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Rejected frames cannot retire request correlation as though Writer accepted their response. */
@Timeout(10)
class ProtocolWriterAcceptanceFailureTest {
    @Test
    void invalidOrClosedOutputDoesNotSignalAcceptance() {
        var accepted = new AtomicInteger();
        var continued = new AtomicInteger();
        var failure = new AtomicReference<IOException>();
        var writer = new ProtocolTransport.Writer(OutputStream.nullOutputStream(), failure::set);
        try {
            assertThrows(IllegalArgumentException.class, () -> writer.send(
                    new byte[AppProtocolLimits.MAX_FRAME_BYTES + 1], continued::incrementAndGet, accepted::incrementAndGet));
        } finally {
            writer.close();
        }
        assertThrows(ProtocolTransport.TransportClosedException.class,
                () -> writer.send(new byte[] {1}, continued::incrementAndGet, accepted::incrementAndGet));
        assertEquals(0, accepted.get());
        assertEquals(0, continued.get());
        assertNull(failure.get());
    }

    @Test
    void backpressureTimeoutDoesNotSignalAcceptance() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var accepted = new AtomicInteger();
        var continued = new AtomicInteger();
        var failure = new AtomicReference<IOException>();
        var sink = new OutputStream() {
            @Override public void write(byte[] value, int offset, int length) throws IOException {
                entered.countDown();
                try {
                    if (!release.await(3, TimeUnit.SECONDS)) throw new IOException("Test did not release output");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException(interrupted);
                }
            }
            @Override public void write(int value) {}
        };
        var writer = new ProtocolTransport.Writer(sink, failure::set, TimeUnit.MILLISECONDS.toNanos(50));
        try {
            byte[] frame = new byte[AppProtocolLimits.MAX_FRAME_BYTES];
            writer.send(frame);
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            writer.send(frame);
            writer.send(frame);
            writer.send(frame);
            assertThrows(ProtocolTransport.TransportClosedException.class,
                    () -> writer.send(new byte[] {1}, continued::incrementAndGet, accepted::incrementAndGet));
            assertEquals(0, accepted.get(), "Capacity rejection is not a Writer acceptance");
            assertEquals(0, continued.get());
            assertNotNull(failure.get());
        } finally {
            release.countDown();
            writer.close();
        }
    }

    @Test
    void failedBookkeepingCannotPublishTheFrameOrItsPostWriteAction() {
        var sink = new ByteArrayOutputStream();
        var continued = new AtomicInteger();
        var failures = new AtomicInteger();
        var failure = new AtomicReference<IOException>();
        try (var writer = new ProtocolTransport.Writer(sink, problem -> {
            failure.set(problem);
            failures.incrementAndGet();
        })) {
            assertThrows(ProtocolTransport.TransportClosedException.class,
                    () -> writer.send(new byte[] {1}, continued::incrementAndGet, () -> {
                        throw new IllegalStateException("Controlled acceptance failure");
                    }));
        }
        assertEquals(0, sink.size(), "The Writer lock must hide the rejected frame");
        assertEquals(0, continued.get());
        assertEquals(1, failures.get());
        assertEquals("Protocol response handoff failed", failure.get().getMessage());
    }
}
