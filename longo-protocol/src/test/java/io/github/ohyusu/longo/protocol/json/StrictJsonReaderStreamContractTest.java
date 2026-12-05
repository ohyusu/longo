package io.github.ohyusu.longo.protocol.json;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Borrowed-source and bounded-consumption tests use deterministic guarded streams.
 */
class StrictJsonReaderStreamContractTest {
    private static final String IO_CANARY = "secret_io_canary_8391";

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 8192})
    void shortReadsReachEofAndNeverCloseTheBorrowedBody(int chunkSize) throws Exception {
        byte[] body = utf8(" {" + quote("text") + ":" + quote("hello") + "} " + Character.toString(10));
        GuardedStream source = new GuardedStream(body, body.length, chunkSize, false);
        RawJsonDocument document = StrictJsonReader.read(source, body.length);
        assertArrayEquals(body, document.bytes());
        assertEquals(body.length, source.position);
        assertEquals(0, source.closeCalls);
        assertTrue(source.eofReads > 0);
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 32, 1_048_576})
    void exactCapIsAcceptedAndCapPlusOneStopsImmediately(int cap) throws Exception {
        byte[] exact = cap == 2 ? utf8("{}") : asciiObject(cap);
        GuardedStream accepted = new GuardedStream(exact, cap, 3, false);
        assertArrayEquals(exact, StrictJsonReader.read(accepted, cap).bytes());
        assertEquals(exact.length, accepted.position);
        assertEquals(0, accepted.closeCalls);

        byte[] oversized = cap == 2 ? utf8(" {}") : asciiObject(cap + 100);
        GuardedStream rejected = new GuardedStream(oversized, cap, 3, false);
        WireDecodeException failure =
                assertThrows(WireDecodeException.class, () -> StrictJsonReader.read(rejected, cap));
        assertEquals(WireDecodeException.Reason.BYTE_LIMIT, failure.reason());
        assertEquals(cap + 1, rejected.position);
        assertEquals(0, rejected.closeCalls);
        assertEquals(0, rejected.eofReads);
    }

    @Test
    void zeroBulkReadsMakeSingleByteProgressInsteadOfSpinning() throws Exception {
        byte[] body = utf8("{" + quote("a") + ":0}");
        GuardedStream source = new GuardedStream(body, body.length, 1, true);
        assertArrayEquals(body, StrictJsonReader.read(source, body.length).bytes());
        assertEquals(body.length, source.position);
        assertTrue(source.singleCalls >= body.length);
        assertEquals(0, source.closeCalls);
    }

    @Test
    void zeroBulkReadsStillRespectCapPlusOne() {
        byte[] body = asciiObject(100);
        GuardedStream source = new GuardedStream(body, 20, 1, true);
        WireDecodeException failure = assertThrows(WireDecodeException.class, () -> StrictJsonReader.read(source, 20));
        assertEquals(WireDecodeException.Reason.BYTE_LIMIT, failure.reason());
        assertEquals(21, source.position);
        assertEquals(0, source.closeCalls);
    }

    @Test
    void singleByteZeroIsAnActualNulRatherThanAnEmptyRead() {
        byte[] body = {0, 123, 125};
        GuardedStream source = new GuardedStream(body, body.length, 1, true);
        WireDecodeException failure =
                assertThrows(WireDecodeException.class, () -> StrictJsonReader.read(source, body.length));
        assertEquals(WireDecodeException.Reason.INVALID_JSON, failure.reason());
        assertEquals(body.length, source.position);
        assertEquals(0, source.closeCalls);
    }

    @Test
    void zeroBulkAtEofTerminatesAsInvalidEmptyJson() {
        GuardedStream source = new GuardedStream(new byte[0], 10, 1, true);
        WireDecodeException failure = assertThrows(WireDecodeException.class, () -> StrictJsonReader.read(source, 10));
        assertEquals(WireDecodeException.Reason.INVALID_JSON, failure.reason());
        assertEquals(1, source.singleCalls);
        assertEquals(0, source.closeCalls);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{} {}", "{", "not-json"})
    void syntaxFailureDoesNotCloseTheSourceOrDeliverTheFirstDocument(String input) {
        byte[] body = utf8(input);
        GuardedStream source = new GuardedStream(body, body.length, 2, false);
        assertThrows(WireDecodeException.class, () -> StrictJsonReader.read(source, body.length));
        assertEquals(0, source.closeCalls);
        assertTrue(source.position <= body.length + 1);
    }

    @ParameterizedTest
    @MethodSource("ioCases")
    void ioErrorsAreSanitizedWithoutInventingOrClearingInterrupts(String kind, boolean initiallyInterrupted,
            int prefixBytes) throws Exception {
        AtomicReference<Throwable> threadFailure = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                IOException original = switch (kind) {
                    case "timeout" -> new SocketTimeoutException(IO_CANARY);
                    case "interrupted-io" -> new InterruptedIOException(IO_CANARY);
                    default -> new IOException(IO_CANARY);
                };
                original.initCause(new IllegalStateException(IO_CANARY));
                original.addSuppressed(new IOException(IO_CANARY));
                FailingStream source = new FailingStream(prefixBytes, original);
                if (initiallyInterrupted) {
                    Thread.currentThread().interrupt();
                }
                IOException failure = assertThrows(IOException.class, () -> StrictJsonReader.read(source, 32));
                assertNotSame(original, failure);
                assertFalse(failure.toString().contains(IO_CANARY));
                assertNull(failure.getCause());
                assertEquals(0, failure.getSuppressed().length);
                assertEquals(initiallyInterrupted, Thread.currentThread().isInterrupted());
                assertEquals(1, source.failureCalls);
                assertEquals(0, source.closeCalls);
            } catch (Throwable failure) {
                threadFailure.set(failure);
            } finally {
                Thread.interrupted();
            }
        }, "c1-io-contract");
        thread.start();
        thread.join();
        if (threadFailure.get() != null) {
            throw new AssertionError("I/O contract failed", threadFailure.get());
        }
    }

    static Stream<Arguments> ioCases() {
        return Stream
            .of("plain", "timeout", "interrupted-io")
            .flatMap(kind -> Stream
                .of(false, true)
                .flatMap(flag -> Stream
                    .of(0, 3)
                    .map(prefix -> Arguments.of(kind, flag, prefix))));
    }

    @ParameterizedTest
    @MethodSource("sourceInterruptChanges")
    void sourceCannotEraseEntryInterruptAndItsNewInterruptIsPreserved(boolean entryInterrupted,
            boolean sourceSetsInterrupt, boolean fails) throws Exception {
        AtomicReference<Throwable> threadFailure = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                InputStream source = new InputStream() {
                    private final ByteArrayInputStream delegate = new ByteArrayInputStream(utf8("{}"));

                    private void sourceAction() throws IOException {
                        if (sourceSetsInterrupt) {
                            Thread.currentThread().interrupt();
                        } else {
                            Thread.interrupted();
                        }
                        if (fails) {
                            throw new InterruptedIOException(IO_CANARY);
                        }
                    }

                    @Override
                    public int read(byte[] bytes, int offset, int length) throws IOException {
                        sourceAction();
                        return delegate.read(bytes, offset, length);
                    }

                    @Override
                    public int read() throws IOException {
                        sourceAction();
                        return delegate.read();
                    }
                };
                if (entryInterrupted) {
                    Thread.currentThread().interrupt();
                }
                if (fails) {
                    IOException failure = assertThrows(IOException.class, () -> StrictJsonReader.read(source, 2));
                    assertFalse(failure.toString().contains(IO_CANARY));
                    assertNull(failure.getCause());
                    assertEquals(0, failure.getSuppressed().length);
                } else {
                    assertArrayEquals(utf8("{}"), StrictJsonReader.read(source, 2).bytes());
                }
                assertTrue(Thread.currentThread().isInterrupted());
            } catch (Throwable failure) {
                threadFailure.set(failure);
            } finally {
                Thread.interrupted();
            }
        }, "c1-source-interrupt-contract");
        thread.start();
        thread.join();
        if (threadFailure.get() != null) {
            throw new AssertionError("Source interrupt contract failed", threadFailure.get());
        }
    }

    static Stream<Arguments> sourceInterruptChanges() {
        return Stream.of(Arguments.of(true, false, false), Arguments.of(true, false, true),
                Arguments.of(false, true, false), Arguments.of(false, true, true));
    }

    @Test
    void unexpectedErrorsAreNotRelabeledAsUserJsonFailures() {
        AssertionError original = new AssertionError("test-source-error");
        InputStream source = new InputStream() {
            @Override
            public int read() {
                throw original;
            }
        };
        assertSame(original, assertThrows(AssertionError.class, () -> StrictJsonReader.read(source, 32)));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1, 16_777_217})
    void invalidCapsDoNotTouchOrCloseTheBorrowedSource(int cap) {
        GuardedStream source = new GuardedStream(utf8("{}"), 2, 1, false);
        IllegalArgumentException failure =
                assertThrows(IllegalArgumentException.class, () -> StrictJsonReader.read(source, cap));
        assertFalse(failure instanceof WireDecodeException);
        assertEquals(0, source.bulkCalls + source.singleCalls);
        assertEquals(0, source.closeCalls);
    }

    @Test
    void nullStreamIsACallerError() {
        assertThrows(NullPointerException.class, () -> StrictJsonReader.read((InputStream) null, 2));
    }

    private static final class GuardedStream extends InputStream {
        private final byte[] bytes;
        private final int cap;
        private final int chunkSize;
        private final boolean zeroBulk;
        private int position;
        private int bulkCalls;
        private int singleCalls;
        private int closeCalls;
        private int eofReads;
        private boolean singleRequired;

        private GuardedStream(byte[] bytes, int cap, int chunkSize, boolean zeroBulk) {
            this.bytes = bytes.clone();
            this.cap = cap;
            this.chunkSize = chunkSize;
            this.zeroBulk = zeroBulk;
        }

        @Override
        public int read(byte[] target, int offset, int length) {
            assertFalse(singleRequired, "A zero-progress bulk read requires single-byte progress");
            bulkCalls++;
            assertTrue(bulkCalls + singleCalls <= 3L * (cap + 2), "Read loop did not make bounded progress");
            assertTrue(length > 0, "A zero-length bulk request cannot make progress");
            assertTrue(length <= cap + 1 - position, "Bulk request exceeded the remaining cap+1 budget");
            if (zeroBulk) {
                singleRequired = true;
                return 0;
            }
            if (position == bytes.length) {
                eofReads++;
                return -1;
            }
            int copied = Math.min(Math.min(length, chunkSize), bytes.length - position);
            System.arraycopy(bytes, position, target, offset, copied);
            position += copied;
            return copied;
        }

        @Override
        public int read() {
            singleCalls++;
            singleRequired = false;
            assertTrue(bulkCalls + singleCalls <= 3L * (cap + 2), "Read loop did not make bounded progress");
            assertTrue(position < cap + 1, "Reader continued after consuming cap+1 bytes");
            if (position == bytes.length) {
                eofReads++;
                return -1;
            }
            return bytes[position++] & 255;
        }

        @Override
        public void close() {
            closeCalls++;
        }

        @Override
        public synchronized void reset() {
            throw new AssertionError("Reader must not seek or replay the source");
        }
    }

    private static final class FailingStream extends InputStream {
        private final byte[] prefix;
        private final IOException original;
        private int position;
        private int failureCalls;
        private int closeCalls;

        private FailingStream(int prefixBytes, IOException original) {
            prefix = Arrays.copyOf(utf8("{\"x\":"), prefixBytes);
            this.original = original;
        }

        @Override
        public int read(byte[] target, int offset, int length) throws IOException {
            if (position == prefix.length) {
                failureCalls++;
                if (failureCalls > 1) {
                    throw new AssertionError("InputStream failure must not cause retry");
                }
                throw original;
            }
            int copied = Math.min(length, prefix.length - position);
            System.arraycopy(prefix, position, target, offset, copied);
            position += copied;
            return copied;
        }

        @Override
        public int read() throws IOException {
            if (position < prefix.length) {
                return prefix[position++] & 255;
            }
            failureCalls++;
            if (failureCalls > 1) {
                throw new AssertionError("InputStream failure must not cause retry");
            }
            throw original;
        }

        @Override
        public void close() {
            closeCalls++;
        }
    }

    private static byte[] asciiObject(int length) {
        return utf8("{" + quote("x") + ":" + quote("a".repeat(length - 8)) + "}");
    }

    private static String quote(String value) {
        return Character.toString(34) + value + Character.toString(34);
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
