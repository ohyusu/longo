package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.code.evidence.CodeJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Real control subprocesses; diagnostics do not establish an external effect outcome. */
class OciControlDiagnosticTest {
    private static final String MARKER = "original-create-control-marker";
    @TempDir Path temporary;

    @Test void retainsNonzeroCreateOutputWithoutAuthorizingAnotherCreate() throws Exception {
        assertCreateDiagnostic("nonzero", false, false);
    }

    @Test void retainsTimedOutCreateOutputWithoutAuthorizingAnotherCreate() throws Exception {
        assertCreateDiagnostic("timeout", true, false);
    }

    @Test void boundsCreateOutputAndRecordsTruncation() throws Exception {
        assertCreateDiagnostic("truncated", false, true);
    }

    @Test void diagnosticWriteFailureDoesNotReplaceTheOriginalCreateFailure() throws Exception {
        var configuration = configuration("blocked-diagnostic");
        var context = new AtomicReference<byte[]>();
        var failure = assertThrows(CommandRunner.DispatchOutcomeUnknownException.class,
                () -> CommandRunner.prepareOci(configuration, bytes -> context.set(bytes.clone())));
        assertEquals("Container creation did not produce a verifiable identifier", failure.getCause().getMessage());
        assertTrue(java.util.Arrays.stream(failure.getCause().getSuppressed())
                .anyMatch(error -> error.getMessage().equals("Original OCI create diagnostic already exists")));
        try (var files = Files.list(configuration.executionControlDirectory())) {
            assertEquals(1, files.filter(p -> p.getFileName().toString().endsWith(".create-diagnostic.json"))
                    .filter(Files::isDirectory).count());
        }
        assertTrue(OciContainerCommandRunner.hasPendingDomains(configuration.executionControlDirectory()));
        assertThrows(IOException.class, () -> CommandRunner.recoverPreparedOci(configuration, context.get()));
        var log = Files.readAllLines(configuration.runtimeExecutable().resolveSibling("docker.log"));
        assertEquals(1, log.stream().filter("arg=create"::equals).count());
        assertFalse(log.contains("arg=start"));
    }

    @Test void anExitedControlProcessCannotClaimAnUnsettledReaderIsComplete() throws Exception {
        Process child = new ProcessBuilder("/bin/sh", "-c",
                "printf 'original-create-control-marker'; exit 37").start();
        var releaseEof = new java.util.concurrent.CountDownLatch(1);
        var eofObserved = new java.util.concurrent.CountDownLatch(1);
        var input = new java.io.InputStream() {
            @Override public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }
            @Override public int read(byte[] bytes, int offset, int length) throws IOException {
                int read = child.getInputStream().read(bytes, offset, length);
                if (read < 0) {
                    eofObserved.countDown();
                    try {
                        if (!releaseEof.await(10, java.util.concurrent.TimeUnit.SECONDS))
                            throw new IOException("test reader release expired");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException(interrupted);
                    }
                }
                return read;
            }
            @Override public void close() throws IOException { child.getInputStream().close(); }
        };
        Process delayedReader = new Process() {
            @Override public java.io.OutputStream getOutputStream() { return child.getOutputStream(); }
            @Override public java.io.InputStream getInputStream() { return input; }
            @Override public java.io.InputStream getErrorStream() { return child.getErrorStream(); }
            @Override public int waitFor() throws InterruptedException { return child.waitFor(); }
            @Override public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit)
                    throws InterruptedException { return child.waitFor(timeout, unit); }
            @Override public int exitValue() { return child.exitValue(); }
            @Override public void destroy() { child.destroy(); }
            @Override public Process destroyForcibly() { child.destroyForcibly(); return this; }
        };
        try {
            var collect = OciContainerCommandRunner.class.getDeclaredMethod("collectControl",
                    Process.class, java.time.Duration.class);
            collect.setAccessible(true);
            var invocation = assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> collect.invoke(null, delayedReader, java.time.Duration.ofSeconds(2)));
            assertEquals("OCI runtime control output did not settle", invocation.getCause().getMessage());
            assertEquals(0, eofObserved.getCount());
            var field = invocation.getCause().getClass().getDeclaredField("observation");
            field.setAccessible(true);
            Object observation = field.get(invocation.getCause());
            assertEquals(false, observed(observation, "outputSettled"));
            assertEquals(false, observed(observation, "timedOut"));
            assertEquals(false, observed(observation, "truncated"));
            assertEquals(37, observed(observation, "exitCode"));
            assertEquals(MARKER, observed(observation, "output"));
        } finally {
            releaseEof.countDown();
            child.destroyForcibly();
            assertTrue(child.waitFor(5, java.util.concurrent.TimeUnit.SECONDS));
        }
    }

    private static Object observed(Object observation, String name) throws Exception {
        var accessor = observation.getClass().getDeclaredMethod(name);
        accessor.setAccessible(true);
        return accessor.invoke(observation);
    }

    private void assertCreateDiagnostic(String mode, boolean timedOut, boolean truncated) throws Exception {
        var configuration = configuration(mode);
        Path runtime = configuration.runtimeExecutable();
        var context = new AtomicReference<byte[]>();
        var failure = assertThrows(CommandRunner.DispatchOutcomeUnknownException.class,
                () -> CommandRunner.prepareOci(configuration, bytes -> context.set(bytes.clone())));
        assertNotNull(context.get(), "the original owner must retain its fixed mechanism before create");
        assertFalse(failure.getMessage().contains(MARKER), "private command output must not become a public message");
        if (timedOut) {
            long pid = Long.parseLong(Files.readString(runtime.resolveSibling("docker.control-pid")).trim());
            assertTrue(ProcessHandle.of(pid).isEmpty() || !ProcessHandle.of(pid).orElseThrow().isAlive(),
                    "the owned timed-out control subprocess must be terminated");
        }
        Path domain;
        try (var paths = Files.list(configuration.executionControlDirectory())) {
            var domains = paths.filter(p -> p.getFileName().toString().endsWith(".domain")).toList();
            assertEquals(1, domains.size());
            domain = domains.get(0);
        }
        List<String> originalDomain = Files.readAllLines(domain);
        assertEquals("", originalDomain.get(3), "no immutable container ID was confirmed");
        assertEquals("ALLOCATED", originalDomain.get(5));
        Path diagnostic = domain.resolveSibling(originalDomain.get(1) + ".create-diagnostic.json");
        assertTrue(Files.isRegularFile(diagnostic), "original create diagnostics must survive the failure");
        byte[] retained = Files.readAllBytes(diagnostic);
        var observed = CodeJson.object(new String(retained, StandardCharsets.UTF_8));
        assertEquals("OCI_CREATE_CONTROL", observed.get("kind").stringValue());
        assertEquals(originalDomain.get(1), observed.get("domainName").stringValue());
        assertEquals(originalDomain.get(2), observed.get("bindingDigest").stringValue());
        assertEquals(timedOut, observed.get("timedOut").booleanValue());
        assertEquals(truncated, observed.get("truncated").booleanValue());
        assertTrue(observed.get("outputSettled").booleanValue());
        assertTrue(observed.get("output").stringValue().startsWith(MARKER));
        assertTrue(observed.get("output").stringValue().getBytes(StandardCharsets.UTF_8).length <= 8 * 1024);
        if (!timedOut) assertEquals(37, observed.get("exitCode").intValue());
        assertEquals(Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(diagnostic));
        assertFalse(observed.has("argv"));
        assertFalse(observed.has("environment"));
        assertTrue(OciContainerCommandRunner.hasPendingDomains(configuration.executionControlDirectory()));
        assertThrows(IOException.class, () -> CommandRunner.recoverPreparedOci(configuration, context.get()));
        assertEquals(originalDomain, Files.readAllLines(domain), "diagnostics cannot settle the original domain");
        assertArrayEquals(retained, Files.readAllBytes(diagnostic), "recovery must retain original failure evidence");
        var log = Files.readAllLines(runtime.resolveSibling("docker.log"));
        assertEquals(1, log.stream().filter("arg=create"::equals).count());
        assertFalse(log.contains("arg=start"));
        assertFalse(log.contains("arg=rm"));
    }

    private CommandRunner.OciConfiguration configuration(String mode) throws Exception {
        var support = new OciContainerCommandRunnerTest();
        support.temporary = temporary;
        Path runtime = support.fakeDocker();
        String original = Files.readString(runtime);
        String anchor = "if [ \"${1-}\" = \"rm\" ]; then";
        assertEquals(1, original.split(java.util.regex.Pattern.quote(anchor), -1).length - 1);
        Files.writeString(runtime, original.replace(anchor, """
                if [ "${1-}" = "create" ] && [ -f "$0.create-failure" ]; then
                    printf 'original-create-control-marker\\n' >&2
                    case "$(cat "$0.create-failure")" in
                        timeout)
                            printf '%s\\n' "$$" > "$0.control-pid"
                            exec /bin/sleep 60
                            ;;
                        truncated) printf '%09000d' 0 >&2 ;;
                        blocked-diagnostic)
                            name=
                            control=
                            for argument in "$@"; do
                                case "$argument" in
                                    --name=*) name=${argument#--name=} ;;
                                    --cidfile=*) control=${argument#--cidfile=} ;;
                                esac
                            done
                            mkdir "$(dirname "$control")/$name.create-diagnostic.json"
                            ;;
                    esac
                    exit 37
                fi
                """ + anchor));
        Files.writeString(runtime.resolveSibling("docker.create-failure"), mode);
        return new CommandRunner.OciConfiguration(runtime,
                "registry.example/java-evaluator@sha256:" + "a".repeat(64), "linux/amd64", "/workspace",
                Files.createDirectory(temporary.resolve("workspace")),
                Files.createDirectory(temporary.resolve("home")),
                Files.createDirectory(temporary.resolve("tmp")),
                Files.createDirectory(temporary.resolve("control")), new OciResourceLimits("1", "256m", 64));
    }
}
