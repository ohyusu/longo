package io.github.ohyusu.longo.code.execution;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class PreparedOciSetupTest {
    @TempDir Path temporary;

    @Test void persistsFixedMechanismBeforeProbeAndReopensWithoutProcessOrFilesystemWrites() throws Exception {
        var c = configuration(); var context = new AtomicReference<byte[]>();
        byte[] receipt = CommandRunner.prepareOci(c, bytes -> {
            assertFalse(Files.readString(c.runtimeExecutable().resolveSibling("docker.log")).contains("arg=create"));
            assertFalse(OciContainerCommandRunner.hasPendingDomains(c.executionControlDirectory()));
            context.set(bytes.clone());
        });
        assertNotNull(context.get()); assertFalse(Arrays.equals(context.get(), receipt));
        var before = snapshot();
        var opened = CommandRunner.openPreparedOci(c, receipt);
        assertEquals("PROVEN", opened.configuredEvidence().get("workspaceBinding"));
        assertEquals("PROVEN", opened.configuredEvidence().get("imageCommandProbe"));
        assertEquals(opened.fingerprint(), CommandRunner.openPreparedOci(c, receipt).fingerprint());
        assertEquals(before, snapshot());
        assertThrows(IOException.class, () -> CommandRunner.openPreparedOci(c, context.get()));
    }

    @Test void readyProofCannotAdoptADifferentOrMalformedOriginalContext() throws Exception {
        var c = configuration(); var context = new AtomicReference<byte[]>();
        byte[] receipt = CommandRunner.prepareOci(c, bytes -> context.set(bytes.clone()));
        var before = snapshot();
        assertDoesNotThrow(() -> CommandRunner.requireMatchingOciSetup(context.get(), receipt));
        var changed = new String(context.get(), java.nio.charset.StandardCharsets.UTF_8)
                .replace("unix:///var/run/fake-docker.sock", "unix:///var/run/another.sock")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(Arrays.equals(context.get(), changed));
        assertThrows(IOException.class, () -> CommandRunner.requireMatchingOciSetup(changed, receipt));
        assertThrows(IOException.class, () -> CommandRunner.requireMatchingOciSetup(receipt, receipt));
        assertThrows(IOException.class, () -> CommandRunner.requireMatchingOciSetup(context.get(), context.get()));
        assertThrows(IOException.class, () -> CommandRunner.requireMatchingOciSetup(new byte[0], receipt));
        byte[] trailing = (new String(receipt, java.nio.charset.StandardCharsets.UTF_8) + " {}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> CommandRunner.requireMatchingOciSetup(context.get(), trailing));
        assertEquals(before, snapshot());
    }

    @Test void aFailedDurableSinkCannotStartTheProbe() throws Exception {
        var c = configuration();
        assertThrows(IOException.class, () -> CommandRunner.prepareOci(c, bytes -> { throw new IOException("durable write failed"); }));
        assertFalse(Files.readString(c.runtimeExecutable().resolveSibling("docker.log")).contains("arg=create"));
        assertFalse(OciContainerCommandRunner.hasPendingDomains(c.executionControlDirectory()));
        try (var files = Files.list(c.workspace())) { assertEquals(0, files.count()); }
    }

    @Test void priorDomainPreventsASecondPreparationBeforeAnyRuntimeDiscovery() throws Exception {
        var c = configuration(); Files.writeString(c.executionControlDirectory().resolve("prior.probe"), "original pending");
        assertThrows(IOException.class, () -> CommandRunner.prepareOci(c, bytes -> fail("must not enter another attempt")));
        assertFalse(Files.exists(c.runtimeExecutable().resolveSibling("docker.log")));
    }

    @Test void recoveryUsesTheOriginalConnectionAndNeverRepeatsAnUnconfirmedProbe() throws Exception {
        var c = configuration(); var context = new AtomicReference<byte[]>();
        assertThrows(IOException.class, () -> CommandRunner.prepareOci(c, bytes -> {
            context.set(bytes.clone()); Files.writeString(c.runtimeExecutable().resolveSibling("docker.rm-fails"), "unconfirmed cleanup");
        }));
        assertTrue(OciContainerCommandRunner.hasPendingDomains(c.executionControlDirectory()));
        String before = Files.readString(c.runtimeExecutable().resolveSibling("docker.log"));
        Files.delete(c.runtimeExecutable().resolveSibling("docker.rm-fails"));
        Files.writeString(c.runtimeExecutable().resolveSibling("docker.endpoint"), "tcp://different-context.example:2376\n");
        CommandRunner.recoverPreparedOci(c, context.get());
        String delta = Files.readString(c.runtimeExecutable().resolveSibling("docker.log")).substring(before.length());
        assertFalse(delta.contains("arg=context")); assertFalse(delta.contains("arg=create"));
        assertTrue(delta.contains("arg=--host=unix:///var/run/fake-docker.sock"));
        assertFalse(OciContainerCommandRunner.hasPendingDomains(c.executionControlDirectory()));
        assertThrows(IOException.class, () -> CommandRunner.openPreparedOci(c, context.get()));
        try (var files = Files.list(c.workspace())) { assertEquals(0, files.count()); }
    }

    @Test void configurationRuntimeAndDirectoryChangesCannotAdoptTheOriginalProof() throws Exception {
        var c = configuration(); byte[] receipt = CommandRunner.prepareOci(c, bytes -> {});
        var changed = new CommandRunner.OciConfiguration(c.runtimeExecutable(), "registry.example/other@sha256:" + "b".repeat(64),
                c.platform(), c.containerWorkspacePath(), c.workspace(), c.executionHome(), c.executionTemporaryDirectory(),
                c.executionControlDirectory(), c.resources());
        String log = Files.readString(c.runtimeExecutable().resolveSibling("docker.log"));
        assertThrows(IOException.class, () -> CommandRunner.openPreparedOci(changed, receipt));
        byte[] corrupt = receipt.clone(); corrupt[0] = '[';
        assertThrows(IOException.class, () -> CommandRunner.openPreparedOci(c, corrupt));
        Path displaced = c.executionHome().resolveSibling("old-home"); Files.move(c.executionHome(), displaced); Files.createDirectory(c.executionHome());
        assertThrows(IOException.class, () -> CommandRunner.openPreparedOci(c, receipt));
        Files.delete(c.executionHome()); Files.move(displaced, c.executionHome());
        assertDoesNotThrow(() -> CommandRunner.openPreparedOci(c, receipt));
        Files.writeString(c.runtimeExecutable(), "\n# changed executable\n", StandardOpenOption.APPEND);
        assertThrows(IOException.class, () -> CommandRunner.openPreparedOci(c, receipt));
        assertEquals(log, Files.readString(c.runtimeExecutable().resolveSibling("docker.log")));
    }

    private CommandRunner.OciConfiguration configuration() throws Exception {
        var support = new OciContainerCommandRunnerTest(); support.temporary = temporary;
        Path runtime = support.fakeDocker();
        return new CommandRunner.OciConfiguration(runtime, "registry.example/java-evaluator@sha256:" + "a".repeat(64),
                "linux/amd64", "/workspace", Files.createDirectory(temporary.resolve("workspace")),
                Files.createDirectory(temporary.resolve("home")), Files.createDirectory(temporary.resolve("tmp")),
                Files.createDirectory(temporary.resolve("control")), new OciResourceLimits("1", "256m", 64));
    }

    private Map<String, String> snapshot() throws IOException {
        var result = new TreeMap<String, String>();
        try (var files = Files.walk(temporary)) {
            for (Path path : files.toList()) result.put(temporary.relativize(path).toString(), Files.isDirectory(path) ? "directory"
                    : io.github.ohyusu.longo.code.evidence.CodeDigests.sha256(path));
        }
        return result;
    }
}
