package io.github.ohyusu.longo.producthost.session;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class FixtureProcessesTest {
    @TempDir Path temporary;
    private final List<Path> childMarkers = new ArrayList<>();

    @Test void noOutputChildCannotHideBehindAnEofRead() throws Exception {
        Path marker = temporary.resolve("hang.pid");
        assertThrows(TimeoutException.class,
                () -> FixtureProcesses.run(child("hang", marker), Duration.ofSeconds(5), 1 << 20));
        assertStopped(marker);
    }

    @Test void outputLargerThanAPipeCompletesWithinTheCaptureBudget() throws Exception {
        Path marker = temporary.resolve("large.pid");
        var result = FixtureProcesses.run(child("large", marker), Duration.ofSeconds(5), 1 << 20);
        assertEquals(0, result.exitCode(), result.output());
        assertEquals(256 * 1024, result.output().length());
        assertTrue(result.output().chars().allMatch(character -> character == 'x'));
        assertStopped(marker);
    }

    @Test void outputBeyondTheCaptureBudgetStopsTheChild() throws Exception {
        Path marker = temporary.resolve("overflow.pid");
        var failure = assertThrows(IOException.class,
                () -> FixtureProcesses.run(child("overflow", marker), Duration.ofSeconds(5), 128 << 10));
        assertTrue(failure.getMessage().contains("capture limit"), failure::getMessage);
        assertStopped(marker);
    }

    @Test void interruptionStopsTheChildAndPreservesTheInterruptFlag() throws Exception {
        Path marker = temporary.resolve("interrupt.pid");
        var builder = child("hang", marker);
        var failure = new AtomicReference<Throwable>();
        var interrupted = new AtomicBoolean();
        var runner = new Thread(() -> {
            try {
                FixtureProcesses.run(builder, Duration.ofSeconds(30), 1 << 20);
                failure.set(new AssertionError("interrupted child run completed normally"));
            } catch (Throwable problem) {
                failure.set(problem);
            } finally {
                interrupted.set(Thread.currentThread().isInterrupted());
            }
        }, "fixture-process-interrupt-test");
        runner.setDaemon(true);
        runner.start();
        try {
            long started = System.nanoTime();
            while (!Files.exists(marker) && runner.isAlive()
                    && System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5)) {
                Thread.sleep(10);
            }
            assertTrue(Files.exists(marker), "child did not publish its pid");
            runner.interrupt();
            runner.join(5000);
            assertFalse(runner.isAlive(), "interrupted supervision did not finish");
            assertInstanceOf(InterruptedException.class, failure.get());
            assertTrue(interrupted.get(), "cleanup cleared the caller's interrupt flag");
            assertStopped(marker);
        } finally {
            runner.interrupt();
            runner.join(5000);
        }
    }

    private ProcessBuilder child(String mode, Path marker) {
        childMarkers.add(marker);
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), Child.class.getName(), mode, marker.toString());
    }

    private static void assertStopped(Path marker) throws IOException {
        assertTrue(Files.exists(marker), "child must have started before the assertion");
        assertTrue(ownedChild(marker).isEmpty(), "fixture child remains alive");
    }

    @AfterEach void stopAnyChildLeftByAFailedAssertion() throws Exception {
        for (Path marker : childMarkers) {
            if (Files.exists(marker)) {
                var handle = ownedChild(marker);
                if (handle.isPresent() && handle.get().isAlive()) {
                    handle.get().destroyForcibly();
                    handle.get().onExit().get(3, TimeUnit.SECONDS);
                }
            }
        }
    }

    private static Optional<ProcessHandle> ownedChild(Path marker) throws IOException {
        var identity = Files.readAllLines(marker);
        if (identity.size() != 2) {
            throw new IOException("fixture child marker lacks its birth identity");
        }
        long pid = Long.parseLong(identity.get(0));
        Instant birth = Instant.parse(identity.get(1));
        var candidate = ProcessHandle.of(pid);
        if (candidate.isEmpty() || !candidate.get().isAlive()) {
            return Optional.empty();
        }
        var observedBirth = candidate.get().info().startInstant();
        if (observedBirth.isEmpty()) {
            if (!candidate.get().isAlive()) {
                return Optional.empty();
            }
            throw new IOException("cannot verify fixture child birth identity; refusing to signal pid " + pid);
        }
        // PID reuse identifies a different process, never another cleanup target.
        return observedBirth.get().equals(birth) ? candidate : Optional.empty();
    }

    public static final class Child {
        public static void main(String[] arguments) throws Exception {
            Path marker = Path.of(arguments[1]);
            Path pending = marker.resolveSibling(marker.getFileName() + ".pending");
            var current = ProcessHandle.current();
            Instant birth = current.info().startInstant()
                    .orElseThrow(() -> new IOException("fixture child birth identity unavailable"));
            Files.writeString(pending, current.pid() + "\n" + birth, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE);
            Files.move(pending, marker, StandardCopyOption.ATOMIC_MOVE);
            switch (arguments[0]) {
                case "hang" -> Thread.sleep(60_000);
                case "large" -> write(256 * 1024);
                case "overflow" -> {
                    write(2 * 1024 * 1024);
                    Thread.sleep(60_000);
                }
                default -> throw new IllegalArgumentException(arguments[0]);
            }
        }

        private static void write(int size) throws IOException {
            byte[] block = new byte[8192];
            Arrays.fill(block, (byte) 'x');
            for (int count = 0; count < size; count += block.length) {
                System.out.write(block);
            }
            System.out.flush();
        }
    }
}
