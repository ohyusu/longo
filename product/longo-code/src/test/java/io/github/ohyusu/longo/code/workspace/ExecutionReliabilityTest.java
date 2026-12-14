package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.api.tool.ToolInput;
import java.time.ZoneId;
import java.util.function.Consumer;
import io.github.ohyusu.longo.code.workspace.CodeWorkspaceTest;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.workspace.ProjectBaseline;
import io.github.ohyusu.longo.code.workspace.ArtifactStore;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.code.evidence.CodeArtifactPage;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolProgress;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactKind;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactProvenance;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactRange;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactRef;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactStoreException;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.FileArtifactStore;
import io.github.ohyusu.longo.code.execution.FaultInjector.FaultPoint;
import io.github.ohyusu.longo.code.execution.FaultInjector.SimulatedCrash;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ExecutionReliabilityTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @TempDir
    Path root;

    @Test
    void commandReportsBoundedLiveOutputWithoutReplacingFinalEvidence() throws Exception {
        try (CodeWorkspace workspace = CodeWorkspace.builder(root).build()) {
            List<ToolProgress> progress = new CopyOnWriteArrayList<>();

            ToolResult result = invoke(tool(workspace, "run_command"),
                    Map.of("argv", javaCommand("fail"), "timeoutSeconds", 10), progress::add);

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(progress)
                .isNotEmpty()
                .allSatisfy(update -> {
                    assertThat(update.kind()).isEqualTo("command.output");
                    assertThat(update.attributes())
                        .containsKeys("phase", "elapsedMillis", "stdoutBytes", "stderrBytes", "stdoutTail", "stderrTail",
                                "stdoutTruncated", "stderrTruncated");
                    assertThat(update.attributes().get("stdoutTail")).hasSizeLessThanOrEqualTo(1_400);
                    assertThat(update.attributes().get("stderrTail")).hasSizeLessThanOrEqualTo(1_400);
                });
            assertThat(progress.get(progress.size() - 1).attributes())
                .containsEntry("phase", "settling")
                .containsEntry("stdoutTail", "stdout-only")
                .hasEntrySatisfying("stderrTail", value -> assertThat(value).endsWith("stderr-only"));
            assertThat(result.requireTextOnly()).contains("\"artifact\":\"artifact://");

            progress.clear();
            assertThat(invoke(tool(workspace, "run_command"), Map.of("argv", javaCommand("live-utf8-output")),
                    progress::add)
                .outcome())
                .isEqualTo(ToolResult.Outcome.SUCCEEDED);
            String utf8Tail = progress.get(progress.size() - 1).attributes().get("stdoutTail");
            assertThat(utf8Tail).endsWith("结尾");
            assertThat(Character.isLowSurrogate(utf8Tail.charAt(0))).isFalse();
        }
    }

    @Test
    void liveOutputRemovesDisplayControlsWhileRetainingExactArtifactBytes() throws Exception {
        String output = "plain \u001b[31mred\u001b[0m \u009b2J \u0085\u007f "
                + "\u202euntrusted\u202c \u2066text\u2069 \u2028\u2029 😀\n\tend";
        try (CodeWorkspace workspace = CodeWorkspace.builder(root).build()) {
            List<ToolProgress> progress = new CopyOnWriteArrayList<>();
            ToolResult result = invoke(tool(workspace, "run_command"),
                    Map.of("argv", javaCommand("echo-stdin"), "stdin", output), progress::add);

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(progress).isNotEmpty().allSatisfy(update -> {
                for (String field : List.of("stdoutTail", "stderrTail")) {
                    assertThat(update.attributes().get(field).codePoints().anyMatch(codePoint ->
                            codePoint != '\n' && codePoint != '\t' && (Character.isISOControl(codePoint)
                            || Character.getType(codePoint) == Character.FORMAT
                            || Character.getType(codePoint) == Character.LINE_SEPARATOR
                            || Character.getType(codePoint) == Character.PARAGRAPH_SEPARATOR))).isFalse();
                }
            });
            assertThat(progress.get(progress.size() - 1).attributes().get("stdoutTail"))
                .contains("plain red", "untrusted", "text", "😀\n\tend");
            JsonNode stdout = JSON.readTree(result.structuredJson().orElseThrow()).get("stdout");
            assertThat(workspace.readArtifact(stdout.get("artifact").stringValue(), 0, 65_536).bytes())
                .containsExactly(output.getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void liveOutputDoesNotExposeLongTerminalControlStringsOrDuplicateLineEndings() throws Exception {
        String output = "before\r\n\u001b]0;" + "non-display-parameter".repeat(150)
                + "\u001b\\after\r\n\u009b2J\u001bP" + "private-control-data".repeat(150)
                + "\u001b\\中文😀\r\nend";
        try (CodeWorkspace workspace = CodeWorkspace.builder(root).build()) {
            List<ToolProgress> progress = new CopyOnWriteArrayList<>();
            ToolResult result = invoke(tool(workspace, "run_command"),
                    Map.of("argv", javaCommand("echo-stdin"), "stdin", output), progress::add);
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(progress).isNotEmpty().allSatisfy(update -> assertThat(update.attributes().get("stdoutTail"))
                    .doesNotContain("non-display-parameter", "private-control-data"));
            Map<String, String> last = progress.get(progress.size() - 1).attributes();
            assertThat(last.get("stdoutTail")).isEqualTo("before\nafter\n中文😀\nend");
            assertThat(last.get("stdoutBytes")).isEqualTo(Integer.toString(output.getBytes(StandardCharsets.UTF_8).length));
            JsonNode stdout = JSON.readTree(result.structuredJson().orElseThrow()).get("stdout");
            assertThat(workspace.readArtifact(stdout.get("artifact").stringValue(), 0, 65_536).bytes())
                    .containsExactly(output.getBytes(StandardCharsets.UTF_8));
        }
    }

    @Test
    void liveOutputMarksCharacterBudgetTruncationEvenWithinByteBudget() throws Exception {
        String output = "head" + "x".repeat(1450);
        try (CodeWorkspace workspace = CodeWorkspace.builder(root).build()) {
            List<ToolProgress> progress = new CopyOnWriteArrayList<>();
            ToolResult result = invoke(tool(workspace, "run_command"),
                    Map.of("argv", javaCommand("echo-stdin"), "stdin", output), progress::add);
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            Map<String, String> last = progress.get(progress.size() - 1).attributes();
            assertThat(last.get("stdoutTail")).isEqualTo("x".repeat(1400));
            assertThat(last.get("stdoutTruncated")).isEqualTo("true");
            assertThat(last.get("stdoutBytes")).isEqualTo(Integer.toString(output.length()));
        }
    }

    @Test
    void finalLiveOutputAccountsForIncompleteUtf8AtActualEndOfBothStreams() throws Exception {
        try (CodeWorkspace workspace = CodeWorkspace.builder(root).build()) {
            List<ToolProgress> progress = new CopyOnWriteArrayList<>();
            ToolResult result = invoke(tool(workspace, "run_command"),
                    Map.of("argv", javaCommand("incomplete-utf8-at-eof")), progress::add);
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            Map<String, String> last = progress.get(progress.size() - 1).attributes();
            assertThat(last).containsEntry("phase", "settling")
                    .containsEntry("stdoutTail", "a�").containsEntry("stdoutBytes", "3");
            assertThat(last.get("stderrTail")).endsWith("b�");
            JsonNode output = JSON.readTree(result.structuredJson().orElseThrow());
            assertThat(output.get("stdout").get("content").stringValue()).isEqualTo("a�");
            assertThat(output.get("stderr").get("content").stringValue()).endsWith("b�");
            assertThat(workspace.readArtifact(output.get("stdout").get("artifact").stringValue(), 0, 100).bytes())
                    .containsExactly(new byte[] {'a', (byte) 0xe7, (byte) 0x95});
            byte[] stderr = workspace.readArtifact(output.get("stderr").get("artifact").stringValue(), 0, 65_536).bytes();
            assertThat(stderr).endsWith(new byte[] {'b', (byte) 0xf0, (byte) 0x9f});
            assertThat(last.get("stderrBytes")).isEqualTo(Integer.toString(stderr.length));
        }
    }

    @Test
    void artifactReferencesAreOpaqueRangedAndDigestChecked() throws Exception {
        Path directory = Files.createDirectory(root.resolve("artifacts"));
        Clock clock = Clock.fixed(Instant.parse("2026-08-09T00:00:00Z"), ZoneOffset.UTC);
        FileArtifactStore store = new FileArtifactStore(directory, clock, Duration.ofHours(1));
        ArtifactProvenance provenance = provenance("test-report", "operation", digest("source"));
        ArtifactRef ref = store.put(ArtifactKind.TEST_REPORT, provenance, "abcdef".getBytes(StandardCharsets.UTF_8));

        assertThat(ref.uri()).startsWith("artifact://").doesNotContain(directory.toString());
        assertThat(store.read(ref, new ArtifactRange(2, 3)).utf8()).isEqualTo("cde");
        assertThat(store.metadata(ref).digest()).isEqualTo(ref.digest());
        assertThat(store.metadata(ref).provenance()).contains(provenance);
        assertThatThrownBy(() -> store.read(ref, new ArtifactRange(7, 1)))
            .isInstanceOf(ArtifactStoreException.class)
            .hasMessageContaining("range");

        Files.writeString(store.dataPath(ref), "corrupt");
        assertThatThrownBy(() -> store.read(ref, new ArtifactRange(0, 1)))
            .isInstanceOf(ArtifactStoreException.class)
            .hasMessageContaining("digest");
    }

    @Test
    void publicArtifactPagesRemainReadableAfterWorkspaceCloseAndFailOnCorruption() throws Exception {
        Path directory = Files.createDirectory(root.resolve("public-artifacts"));
        CodeWorkspace workspace = CodeWorkspace.builder(root).artifactDirectory(directory).build();
        ToolResult command = invoke(tool(workspace, "run_command"), Map.of("argv", javaCommand("environment")));
        JsonNode stdout = JSON.readTree(command.structuredJson().orElseThrow()).get("stdout");
        String uri = stdout.get("artifact").stringValue();

        CodeArtifactPage first = workspace.readArtifact(uri, 0, 7);
        assertThat(first.uri()).isEqualTo(uri);
        assertThat(first.bytes()).hasSize(7);
        assertThat(first.endOfArtifact()).isFalse();
        assertThat(first.digest()).hasSize(64);
        byte originalFirstByte = first.bytes()[0];
        byte[] exposed = first.bytes();
        exposed[0] ^= 1;
        assertThat(workspace.readArtifact(uri, 0, 7).bytes()[0]).isEqualTo(originalFirstByte);

        workspace.close();
        CodeArtifactPage remaining = workspace.readArtifact(uri, first.bytes().length, 1_048_576);
        assertThat(remaining.endOfArtifact()).isTrue();
        assertThat(remaining.offset()).isEqualTo(7);

        String id = uri.substring("artifact://".length());
        Files.writeString(directory.resolve(id + ".data"), "corrupt");
        assertThatThrownBy(() -> workspace.readArtifact(uri, 0, 1))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("digest");
        assertThatThrownBy(() -> workspace.readArtifact("artifact://" + "f".repeat(32), 0, 1))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void artifactMetadataReadsAreBoundedAndRejectLinks() throws Exception {
        Path directory = Files.createDirectory(root.resolve("artifacts"));
        Clock clock = Clock.fixed(Instant.parse("2026-08-09T00:00:00Z"), ZoneOffset.UTC);
        FileArtifactStore store = new FileArtifactStore(directory, clock, Duration.ofHours(1));
        ArtifactRef ref = store.put(ArtifactKind.TEST_REPORT, provenance("test-report", "operation", digest("source")),
                "evidence".getBytes(StandardCharsets.UTF_8));
        Path metadata = directory.resolve(ref.id() + ".json");

        Files.writeString(metadata, "x".repeat(16 * 1_024 + 1));
        assertThatThrownBy(() -> store.metadata(ref))
            .isInstanceOf(ArtifactStoreException.class)
            .hasMessageContaining("byte limit");

        Path external = root.resolve("external-metadata.json");
        Files.writeString(external, "{}");
        Files.delete(metadata);
        try {
            Files.createSymbolicLink(metadata, external);
        } catch (UnsupportedOperationException | IOException unsupported) {
            Assumptions.abort("Symbolic links are unavailable");
        }
        assertThatThrownBy(() -> store.metadata(ref))
            .isInstanceOf(ArtifactStoreException.class)
            .hasMessageContaining("missing");
    }

    @Test
    void artifactMetadataRejectsFractionalPersistedSizes() throws Exception {
        Path directory = Files.createDirectory(root.resolve("numeric-artifacts"));
        Clock clock = Clock.fixed(Instant.parse("2026-08-09T00:00:00Z"), ZoneOffset.UTC);
        FileArtifactStore store = new FileArtifactStore(directory, clock, Duration.ofHours(1));
        ArtifactRef ref = store.put(ArtifactKind.TEST_REPORT, provenance("test-report", "operation", digest("source")),
                "evidence".getBytes(StandardCharsets.UTF_8));
        Path metadata = directory.resolve(ref.id() + ".json");
        String fractional = Files.readString(metadata).replace("\"sizeBytes\":8", "\"sizeBytes\":8.5");
        Files.writeString(metadata, fractional);

        assertThatThrownBy(() -> store.metadata(ref)).isInstanceOf(ArtifactStoreException.class);
    }

    @Test
    void corruptArtifactMetadataCannotAuthorizeExpiryDeletion() throws Exception {
        Path directory = Files.createDirectory(root.resolve("corrupt-expired-artifacts"));
        MutableClock clock = new MutableClock(Instant.parse("2026-08-09T00:00:00Z"));
        FileArtifactStore writer = new FileArtifactStore(directory, clock, Duration.ofSeconds(1));
        byte[] content = "evidence".getBytes(StandardCharsets.UTF_8);
        ArtifactRef ref = writer.put(ArtifactKind.TEST_REPORT, provenance("test-report", "operation", digest("source")), content);
        Path metadata = directory.resolve(ref.id() + ".json");
        String original = Files.readString(metadata);
        clock.advance(Duration.ofSeconds(2));
        var missing = (tools.jackson.databind.node.ObjectNode) io.github.ohyusu.longo.code.evidence.CodeJson.object(original);
        missing.remove("provenance");
        for (String invalid : List.of(missing.toString(),
                original.replace("\"sizeBytes\":8", "\"sizeBytes\":8.5"),
                original.replace("\"kind\":\"TEST_REPORT\"", "\"kind\":\"UNKNOWN\""),
                original.replace("\"expiresAt\":\"2026-08-09T00:00:01Z\"", "\"expiresAt\":\"not-an-instant\""),
                original.replace("\"expiresAt\":\"2026-08-09T00:00:01Z\"", "\"expiresAt\":\"2026-08-09T00:00:00Z\""),
                original.replace("\"sourceDigest\":", "\"unknown\":"),
                original.substring(0, original.length() - 1) + ",\"unknown\":true}",
                original + " {}")) {
            assertThat(invalid).isNotEqualTo(original);
            Files.writeString(metadata, invalid);
            assertThatThrownBy(() -> writer.metadata(ref)).isInstanceOf(ArtifactStoreException.class);
            new FileArtifactStore(directory, clock, Duration.ofSeconds(1));
            assertThat(Files.readString(metadata)).isEqualTo(invalid);
            assertThat(Files.readAllBytes(writer.dataPath(ref))).isEqualTo(content);
        }
        Files.writeString(metadata, original);
        new FileArtifactStore(directory, clock, Duration.ofSeconds(1));
        assertThat(metadata).doesNotExist();
        assertThat(writer.dataPath(ref)).doesNotExist();
    }

    @Test
    void artifactMissingAndExpiryFailClosed() throws Exception {
        Path directory = Files.createDirectory(root.resolve("artifacts"));
        Instant created = Instant.parse("2026-08-09T00:00:00Z");
        MutableClock clock = new MutableClock(created);
        FileArtifactStore writer = new FileArtifactStore(directory, clock, Duration.ofSeconds(1));
        ArtifactRef ref = writer.put(ArtifactKind.DIAGNOSTIC_LOG, provenance("diagnostic", "operation", digest("state")),
                new byte[] {1, 2, 3});
        clock.advance(Duration.ofSeconds(2));

        assertThatThrownBy(() -> writer.metadata(ref))
            .isInstanceOf(ArtifactStoreException.class)
            .hasMessageContaining("expired");

        FileArtifactStore reopened = new FileArtifactStore(directory, clock, Duration.ofSeconds(1));

        assertThatThrownBy(() -> reopened.metadata(ref))
            .isInstanceOf(ArtifactStoreException.class)
            .hasMessageContaining("missing");
        assertThat(writer.dataPath(ref)).doesNotExist();
        assertThat(directory.resolve(ref.id() + ".json")).doesNotExist();
        assertThatThrownBy(() -> writer.read(ref, new ArtifactRange(0, 1)))
            .isInstanceOf(ArtifactStoreException.class)
            .hasMessageContaining("missing");
    }

    @Test
    void readerFailureAfterDispatchProducesUnknownSettlement() throws Exception {
        Path artifacts = Files.createDirectory(root.resolve("artifacts"));
        try (CodeWorkspace workspace =
                CodeWorkspace
            .builder(root)
            .artifactDirectory(artifacts)
            .faultInjector((point, index) -> {
                if (point == FaultPoint.STDOUT_READ) {
                    throw new IOException("injected reader failure");
                }
            })
            .build()) {
            ToolResult result = invoke(tool(workspace, "run_command"), Map.of("argv", javaCommand("environment")));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
            assertThat(result.disposition()).isEqualTo(ToolResult.Disposition.STOP);
            assertThat(result.errorCode()).isEqualTo("code.command-settlement-outcome-unknown");
            assertThat(result.requireTextOnly()).contains("CAPTURE_FAILED", "artifact://").doesNotContain(artifacts.toString());
        }
    }

    @Test
    void stderrReaderAndArtifactWriteFailuresAreUnknownAfterDispatch() throws Exception {
        for (FaultPoint failurePoint : List.of(FaultPoint.STDERR_READ, FaultPoint.ARTIFACT_WRITE)) {
            Path artifacts = Files.createDirectory(root.resolve("artifacts-" + failurePoint.name().toLowerCase()));
            try (CodeWorkspace workspace =
                    CodeWorkspace
                .builder(root)
                .artifactDirectory(artifacts)
                .faultInjector((point, index) -> {
                    if (point == failurePoint) {
                        throw new IOException("injected " + point);
                    }
                })
                .build()) {
                ToolResult result = invoke(tool(workspace, "run_command"), Map.of("argv", javaCommand("fail")));

                assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
                assertThat(result.disposition()).isEqualTo(ToolResult.Disposition.STOP);
                assertThat(result.requireTextOnly()).contains("CAPTURE_FAILED");
            }
        }
    }

    @Test
    void workspaceCaptureFailureAfterDispatchIsUnknown() throws Exception {
        AtomicInteger captures = new AtomicInteger();
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve("artifacts"))
            .faultInjector((point, index) -> {
                if (point == FaultPoint.WORKSPACE_CAPTURE && captures.incrementAndGet() == 2) {
                    throw new IOException("injected workspace capture failure");
                }
            })
            .build()) {
            ToolResult result = invoke(tool(workspace, "run_command"), Map.of("argv", javaCommand("environment")));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
            assertThat(result.requireTextOnly()).contains("WORKSPACE_CAPTURE_FAILED", "CAPTURE_FAILED");
        }
    }

    @Test
    void launchFailuresRemainKnownBeforeDispatch() throws Exception {
        Path noExecute = root.resolve("not-executable");
        Files.writeString(noExecute, "not executable\n");
        try {
            Files.setPosixFilePermissions(noExecute,
                    Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        } catch (UnsupportedOperationException unsupported) {
            Assumptions.abort("POSIX permissions are unavailable");
        }
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve("artifacts"))
            .build()) {
            Tool command = tool(workspace, "run_command");
            ToolResult missingExecutable =
                    invoke(command, Map.of("argv", List.of(root.resolve("does-not-exist").toString())));
            ToolResult missingCwd = invoke(command, Map.of("argv", javaCommand("environment"), "cwd", "does-not-exist"));
            ToolResult denied = invoke(command, Map.of("argv", List.of(noExecute.toString())));

            assertThat(missingExecutable.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(missingExecutable.errorCode()).isEqualTo("code.command-start-failed");
            assertThat(missingCwd.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(missingCwd.errorCode()).isEqualTo("code.command-rejected");
            assertThat(denied.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(denied.errorCode()).isEqualTo("code.command-start-failed");
            assertThat(workspace.evidenceJson()).contains("FAILED_BEFORE_DISPATCH", "NOT_DISPATCHED");
        }
    }

    @Test
    void failureAfterDispatchProducesUnknownOccurrenceEvidence() throws Exception {
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve("artifacts"))
            .faultInjector((point, index) -> {
                if (point == FaultPoint.COMMAND_AFTER_DISPATCH) {
                    throw new IOException("injected failure after process dispatch");
                }
            })
            .build()) {
            ToolResult result = invoke(tool(workspace, "run_command"), Map.of("argv", javaCommand("environment")));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
            assertThat(result.disposition()).isEqualTo(ToolResult.Disposition.STOP);
            assertThat(result.errorCode()).isEqualTo("code.command-settlement-outcome-unknown");
            assertThat(result.requireTextOnly())
                .contains("UNKNOWN_AFTER_DISPATCH", "\"dispatchStatus\":\"DISPATCHED\"")
                .doesNotContain(root.toString());
            String evidenceJson = workspace.evidenceJson();
            assertThat(evidenceJson).contains("UNKNOWN_AFTER_DISPATCH");
            assertThat(evidenceJson).contains("\"dispatchStatus\":\"DISPATCHED\"");
        }
    }

    @Test
    void observedLiveChildMakesSettlementUnknownAndIsTerminated() throws Exception {
        Path marker = root.resolve("child-marker");
        Path rootRelease = root.resolve("root-release");
        Path childRelease = root.resolve("child-release");
        Path childPid = root.resolve("child-pid");
        Path rootPid = root.resolve("root-pid");
        AtomicReference<ProcessHandle> child = new AtomicReference<>();
        AtomicReference<ProcessHandle> commandRoot = new AtomicReference<>();
        AtomicInteger reports = new AtomicInteger();
        AtomicReference<Thread> settlementThread = new AtomicReference<>();
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve("artifacts"))
            .build()) {
            ToolResult result = invoke(tool(workspace, "run_command"),
                    Map.of("argv", javaCommand("spawn-controlled-child", marker.toString(), rootRelease.toString(),
                            childRelease.toString(), childPid.toString(), rootPid.toString())), progress -> {
                        if (!progress.attributes().get("phase").equals("running")) return;
                        settlementThread.compareAndSet(null, Thread.currentThread());
                        // Reader-thread output (including JVM startup notices) cannot release
                        // the root before a complete descendant-sampling iteration.
                        if (Thread.currentThread() != settlementThread.get()) return;
                        int report = reports.incrementAndGet();
                        if (report == 1) {
                            child.set(awaitFixtureProcess(childPid));
                            commandRoot.set(awaitFixtureProcess(rootPid));
                        } else if (report == 3) {
                            // A complete prior polling iteration observed the live child
                            // before this subsequent heartbeat releases the root.
                            releaseFixture(rootRelease);
                        }
                    });

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
            assertThat(result.requireTextOnly())
                .contains("LIVE_DESCENDANT_OBSERVED", "\"descendantsConfined\":\"FALSE\"",
                        "\"observedTreeSettled\":true", "\"backendCleanupVerified\":false", "\"cleanupProven\":false");
            assertThat(child.get().isAlive()).as("known child must be dead before command settlement returns").isFalse();
            if (child.get().supportsNormalTermination()) {
                assertThat(childPid.resolveSibling(childPid.getFileName() + ".stopping")).exists();
            }
            releaseFixture(childRelease);
            assertThat(marker).doesNotExist();
        } finally {
            stopFixture(child.get());
            stopFixture(commandRoot.get());
        }
    }

    @Test
    void hostNeverClaimsContainmentForPotentialDetachedEffects() throws Exception {
        Path marker = root.resolve("detached-marker");
        Path rootRelease = root.resolve("detached-root-release");
        Path childRelease = root.resolve("detached-release");
        Path childPid = root.resolve("detached-child-pid");
        Path rootPid = root.resolve("detached-root-pid");
        AtomicReference<ProcessHandle> child = new AtomicReference<>();
        AtomicReference<ProcessHandle> commandRoot = new AtomicReference<>();
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve("artifacts"))
            .faultInjector((point, index) -> {
                if (point == FaultPoint.COMMAND_AFTER_DISPATCH) {
                    commandRoot.set(awaitFixtureProcess(rootPid));
                    child.set(awaitFixtureProcess(childPid));
                    releaseFixture(rootRelease);
                    awaitFixtureExit(commandRoot.get());
                }
            })
            .build()) {
            ToolResult result = invoke(tool(workspace, "run_command"),
                    Map.of("argv", javaCommand("spawn-controlled-child", marker.toString(), rootRelease.toString(),
                            childRelease.toString(), childPid.toString(), rootPid.toString())));

            // Root exit and output capture are known. The deliberately reparented child
            // proves why these facts cannot establish execution-domain containment.
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(result.structuredJson().orElseThrow())
                .contains("\"descendantsConfined\":\"FALSE\"", "\"backendCleanupVerified\":false",
                        "\"cleanupProven\":false", "\"observedDescendants\":0", "\"observedTreeSettled\":true");
            assertThatThrownBy(() -> workspace.commandRunner().requireRecoverableExecutionDomain())
                .isInstanceOf(IOException.class)
                .hasMessageContaining("no recoverable execution domain");
            assertThat(child.get().isAlive()).isTrue();
            assertThat(marker).doesNotExist();
            releaseFixture(childRelease);
            awaitFixtureExit(child.get());
            assertThat(Files.readString(marker)).isEqualTo("late");
        } finally {
            stopFixture(child.get());
            stopFixture(commandRoot.get());
        }
    }

    @Test
    void validUtf8IsNotCorruptedAtHeadOrTailBoundaries() throws Exception {
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve("artifacts"))
            .build()) {
            ToolResult result = invoke(tool(workspace, "run_command"), Map.of("argv", javaCommand("large-utf8-output")));
            JsonNode stdout = JSON.readTree(result.structuredJson().orElseThrow()).get("stdout");

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(stdout.get("content").stringValue())
                .contains("开头", "结尾", "bytes omitted", "artifact://")
                .doesNotContain("\uFFFD");
            assertThat(stdout.get("truncationReason").stringValue()).isEqualTo("MODEL_CONTEXT_LIMIT");
        }
    }

    @Test
    void interruptAfterDispatchProducesUnknownEvidence() throws Exception {
        AtomicReference<ToolResult> result = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Path childPid = root.resolve("sleeping-child.pid");
        CountDownLatch dispatched = new CountDownLatch(1);
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve("artifacts"))
            .faultInjector((point, index) -> {
                if (point == FaultPoint.COMMAND_AFTER_DISPATCH) {
                    dispatched.countDown();
                }
            })
            .build()) {
            Thread caller = new Thread(() -> {
                try {
                    result.set(invoke(tool(workspace, "run_command"), Map.of("argv", javaCommand("sleep", childPid.toString()))));
                } catch (Throwable thrown) {
                    failure.set(thrown);
                }
            }, "command-interruption-test");
            caller.start();
            try {
                assertThat(dispatched.await(5, TimeUnit.SECONDS)).isTrue();
                ProcessHandle child = awaitFixtureProcess(childPid);
                assertThat(child.isAlive()).isTrue();
                caller.interrupt();
                caller.join(5_000);
                assertThat(child.isAlive()).isFalse();

                assertThat(caller.isAlive()).isFalse();
                assertThat(failure.get()).isNull();
                assertThat(result.get().outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
                assertThat(result.get().errorCode()).isEqualTo("code.command-interrupted-outcome-unknown");
                var command = JSON.readTree(workspace.evidenceJson()).get("commands").get(0);
                assertThat(command.get("settlement").get("dispatchStatus").stringValue()).isEqualTo("DISPATCHED");
                assertThat(command.get("interrupted").booleanValue()).isTrue();
                boolean complete = command.get("stdout").get("captureComplete").booleanValue()
                        && command.get("stderr").get("captureComplete").booleanValue();
                assertThat(command.get("settlement").get("reason").stringValue())
                    .isEqualTo(complete ? "INTERRUPTED_AFTER_DISPATCH" : "CAPTURE_FAILED");
            } finally {
                caller.interrupt();
                caller.join(5_000);
            }
        }
    }

    @Test
    void interruptAfterBothStreamsSettleRetainsBothOutputArtifacts() throws Exception {
        assertInterruptedSettlement(false);
    }

    @Test
    void interruptWithAnIncompleteStderrCapturePreservesTheCaptureFailure() throws Exception {
        assertInterruptedSettlement(true);
    }

    private void assertInterruptedSettlement(boolean failStderr) throws Exception {
        var result = new AtomicReference<ToolResult>();
        var failure = new AtomicReference<Throwable>();
        var commandThread = new AtomicReference<Thread>();
        var stdoutRead = new CountDownLatch(1);
        var publications = new AtomicInteger();
        try (CodeWorkspace workspace = CodeWorkspace.builder(root).artifactDirectory(root.resolve("artifacts"))
            .faultInjector((point, index) -> {
                if (point == FaultPoint.STDOUT_READ && index == 1) {
                    stdoutRead.countDown();
                }
                if (failStderr && point == FaultPoint.STDERR_READ && index == 0) {
                    // The fixture writes stderr first. Its stdout proves the unread stderr bytes were emitted.
                    try {
                        if (!stdoutRead.await(5, TimeUnit.SECONDS)) throw new IOException("Fixture stdout was not read");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IOException(interrupted);
                    }
                    throw new IOException("Fixture stderr capture failed");
                }
                if (point == FaultPoint.ARTIFACT_BEFORE_FORCE && publications.incrementAndGet() == 2) {
                    // stdout and stderr capture have both settled before the second output artifact is published.
                    commandThread.get().interrupt();
                }
            }).build()) {
            Thread caller = new Thread(() -> {
                commandThread.set(Thread.currentThread());
                try {
                    result.set(invoke(tool(workspace, "run_command"), Map.of("argv", javaCommand("settlement-output"))));
                } catch (Throwable thrown) {
                    failure.set(thrown);
                }
            }, "command-interruption-test");
            caller.start();
            try {
                caller.join(10_000);
                assertThat(caller.isAlive()).isFalse();
                assertThat(failure.get()).isNull();
                assertThat(result.get().outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
                assertThat(result.get().errorCode()).isEqualTo("code.command-interrupted-outcome-unknown");
                var command = JSON.readTree(workspace.evidenceJson()).get("commands").get(0);
                assertThat(command.get("interrupted").booleanValue()).isTrue();
                assertThat(command.get("settlement").get("reason").stringValue())
                    .isEqualTo(failStderr ? "CAPTURE_FAILED" : "INTERRUPTED_AFTER_DISPATCH");
                assertThat(command.get("stdout").get("captureComplete").booleanValue()).isTrue();
                String stdout = command.get("stdout").get("artifact").stringValue();
                assertThat(new String(workspace.readArtifact(stdout, 0, 65_536).bytes(), StandardCharsets.UTF_8))
                    .endsWith("fixture-stdout");
                assertThat(command.get("stderr").get("captureComplete").booleanValue()).isEqualTo(!failStderr);
                String stderr = command.get("stderr").get("artifact").stringValue();
                String retained = new String(workspace.readArtifact(stderr, 0, 65_536).bytes(), StandardCharsets.UTF_8);
                if (failStderr) {
                    assertThat(retained).isEmpty();
                } else {
                    assertThat(retained).endsWith("fixture-stderr");
                }
            } finally {
                caller.interrupt();
                caller.join(5_000);
            }
        }
    }

    @Test
    void successfulCommandBindsVerificationToTheSettledTree() throws Exception {
        Path file = root.resolve("state.txt");
        Files.writeString(file, "before\n");
        Path source = root.resolve("Verify.java");
        Files.writeString(source, "final class Verify {}\n");
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve("artifacts"))
            .build()) {
            ToolResult command = invoke(tool(workspace, "run_command"),
                    Map.of("argv",
                            List.of(Path.of(System.getProperty("java.home"), "bin", "javac").toString(),
                                    source.toString())));
            JsonNode settlement = JSON.readTree(command.structuredJson().orElseThrow()).get("settlement");
            JsonNode output = JSON.readTree(command.structuredJson().orElseThrow());

            assertThat(command.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(output.get("verification").get("accepted").booleanValue()).isTrue();
            assertThat(output.get("verification").get("kind").stringValue()).isEqualTo("JAVA_COMPILE");
            assertThat(settlement.get("workspaceBeforeDigest").stringValue())
                .isNotEqualTo(settlement.get("workspaceAfterDigest").stringValue());
            String artifactId = output.get("stdout").get("artifact").stringValue().substring("artifact://".length());
            JsonNode provenance = JSON
                .readTree(Files.readString(workspace.artifactDirectory().resolve(artifactId + ".json")))
                .get("provenance");
            assertThat(provenance.get("producer").stringValue()).isEqualTo("run_command.stdout");
            assertThat(provenance.get("runId").stringValue()).isEqualTo("run");
            assertThat(provenance.get("turnId").stringValue()).isEqualTo("turn");
            assertThat(provenance.get("toolCallId").stringValue()).isEqualTo("call");
            assertThat(provenance.get("operationId").stringValue()).isEqualTo(output
                .get("commandDigest")
                .stringValue());
            assertThat(provenance.get("sourceDigest").stringValue())
                .isEqualTo(settlement.get("workspaceBeforeDigest").stringValue());
            assertThat(workspace.evidenceJson()).contains("\"relation\":\"CURRENT\"");

            ToolResult patch = invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(
                                    update("state.txt", CodeDigests.sha256(Files.readAllBytes(file)), "before",
                                            "changed again"))));
            assertThat(patch.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(workspace.evidenceJson()).contains("\"relation\":\"STALE\"");
        }
    }

    @Test
    void irrelevantSuccessfulCommandDoesNotBecomeVerification() throws Exception {
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve("artifacts"))
            .build()) {
            ToolResult command = invoke(tool(workspace, "run_command"), Map.of("argv", javaCommand("environment")));

            assertThat(command.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            JsonNode evidence = JSON.readTree(workspace.evidenceJson());
            JsonNode result = JSON.readTree(command.structuredJson().orElseThrow());
            assertThat(result.get("verification").get("accepted").booleanValue()).isFalse();
            assertThat(result.get("verification").get("reasonCode").stringValue()).isEqualTo("COMMAND_NOT_VALIDATION");
            assertThat(evidence.get("verification").get("relation").stringValue()).isEqualTo("NONE");
            JsonNode verification = evidence.get("commands").get(0).get("verification");
            assertThat(verification.get("candidate").booleanValue()).isFalse();
            assertThat(verification.get("accepted").booleanValue()).isFalse();
            assertThat(verification.get("reasonCode").stringValue()).isEqualTo("COMMAND_NOT_VALIDATION");
        }
    }

    @Test
    void directMavenPluginGoalsCannotCertifyCurrentSourceOrInventLifecycleExecution() {
        for (String goal :
                List.of("surefire:test", "failsafe:verify", "compiler:compile", "compiler:testCompile", "jar:package",
                        "install:install", "org.apache.maven.plugins:maven-surefire-plugin:3.5.6:test")) {
            ProjectBaseline.VerificationCandidate candidate =
                    ProjectBaseline.classifyVerification("maven", root, root, List.of("mvn", goal), "argv");
            assertThat(candidate.qualified()).as(goal).isFalse();
        }
        ProjectBaseline.VerificationCandidate directSequence = ProjectBaseline.classifyVerification("maven", root, root,
                List.of("mvn", "compiler:compile", "surefire:test"), "argv");
        assertThat(directSequence.qualified()).isFalse();
        ProjectBaseline.VerificationCandidate compileThenPlugin = ProjectBaseline.classifyVerification("maven", root,
                root, List.of("mvn", "compile", "surefire:test"), "argv");
        assertThat(compileThenPlugin.kind()).isEqualTo("MAVEN_COMPILE");
        ProjectBaseline.VerificationCandidate lifecycle =
                ProjectBaseline.classifyVerification("maven", root, root, List.of("mvn", "test"), "argv");
        assertThat(lifecycle.qualified()).isTrue();
        assertThat(lifecycle.kind()).isEqualTo("MAVEN");
    }

    @Test
    void buildVerificationClassificationAcceptsExactMavenModuleAndRejectsAmbiguousScope() throws Exception {
        Path module = Files.createDirectory(root.resolve("module"));
        Files.writeString(module.resolve("pom.xml"), "<project/>");
        ProjectBaseline.VerificationCandidate maven =
                ProjectBaseline.classifyVerification("maven", root, root, List.of("mvn", "-q", "test"), "argv");
        ProjectBaseline.VerificationCandidate skippedMaven =
                ProjectBaseline.classifyVerification("maven", root, root, List.of("mvn", "test", "-DskipTests"), "argv");
        ProjectBaseline.VerificationCandidate skippedPackage = ProjectBaseline.classifyVerification("maven", root, root,
                List.of("mvn", "-q", "-pl", "module", "-DskipTests", "package"), "argv");
        ProjectBaseline.VerificationCandidate compile =
                ProjectBaseline.classifyVerification("maven", root, root, List.of("mvn", "compile"), "argv");
        ProjectBaseline.VerificationCandidate skippedDirectPlugin = ProjectBaseline.classifyVerification("maven", root,
                root, List.of("mvn", "surefire:test", "-DskipTests"), "argv");
        ProjectBaseline.VerificationCandidate skippedMainCompilation = ProjectBaseline.classifyVerification("maven",
                root, root, List.of("mvn", "package", "-DskipTests", "-Dmaven.main.skip=true"), "argv");
        ProjectBaseline.VerificationCandidate offlineWrapper = ProjectBaseline.classifyVerification("maven", root, root,
                List.of("./mvnw", "-q", "-o", "-Dmaven.repo.local=/private/repository", "test-compile"), "argv");
        ProjectBaseline.VerificationCandidate scopedMaven =
                ProjectBaseline.classifyVerification("maven", root, root, List.of("mvn", "-pl", "module", "test"),
                        "argv");
        ProjectBaseline.VerificationCandidate compactScopedMaven =
                ProjectBaseline.classifyVerification("maven", root, root, List.of("mvn", "-plmodule", "test"), "argv");
        ProjectBaseline.VerificationCandidate repeatedScopedMaven = ProjectBaseline.classifyVerification("maven", root,
                root, List.of("mvn", "-pl", "module", "--projects", "module", "test"), "argv");
        ProjectBaseline.VerificationCandidate selectedMavenTest = ProjectBaseline.classifyVerification("maven", root,
                root, List.of("mvn", "test", "-Dtest=OnlyOneTest"), "argv");
        ProjectBaseline.VerificationCandidate helpMaven =
                ProjectBaseline.classifyVerification("maven", root, root, List.of("mvn", "test", "--help"), "argv");
        ProjectBaseline.VerificationCandidate showVersionMaven =
                ProjectBaseline.classifyVerification("maven", root, root, List.of("mvn", "-V", "test"), "argv");
        ProjectBaseline.VerificationCandidate failNeverMaven =
                ProjectBaseline.classifyVerification("maven", root, root, List.of("mvn", "test", "--fail-never"), "argv");
        ProjectBaseline.VerificationCandidate nonRecursiveMaven =
                ProjectBaseline.classifyVerification("maven", root, root, List.of("mvn", "-N", "test"), "argv");
        ProjectBaseline.VerificationCandidate resumedMaven = ProjectBaseline.classifyVerification("maven", root, root,
                List.of("mvn", "test", "--resume-from", "module"), "argv");
        ProjectBaseline.VerificationCandidate excludedGradle =
                ProjectBaseline.classifyVerification("gradle", root, root, List.of("gradle", "test", "-x", "test"),
                        "argv");
        ProjectBaseline.VerificationCandidate compiledGradle =
                ProjectBaseline.classifyVerification("gradle", root, root, List.of("gradle", "compileJava"), "argv");
        ProjectBaseline.VerificationCandidate assembledGradle =
                ProjectBaseline.classifyVerification("gradle", root, root, List.of("gradle", "assemble"), "argv");
        ProjectBaseline.VerificationCandidate buildWithoutTests =
                ProjectBaseline.classifyVerification("gradle", root, root, List.of("gradle", "build", "-x", "test"),
                        "argv");
        ProjectBaseline.VerificationCandidate checkWithoutTests = ProjectBaseline.classifyVerification("gradle", root,
                root, List.of("gradle", "check", "--exclude-task=test"), "argv");
        ProjectBaseline.VerificationCandidate dryRunGradle =
                ProjectBaseline.classifyVerification("gradle", root, root, List.of("gradle", "test", "--dry-run"),
                        "argv");
        ProjectBaseline.VerificationCandidate taskGraphGradle = ProjectBaseline.classifyVerification("gradle", root,
                root, List.of("gradle", "test", "--task-graph"), "argv");
        ProjectBaseline.VerificationCandidate testDryRunGradle = ProjectBaseline.classifyVerification("gradle", root,
                root, List.of("gradle", "test", "--test-dry-run"), "argv");
        ProjectBaseline.VerificationCandidate selectedGradleTest = ProjectBaseline.classifyVerification("gradle", root,
                root, List.of("gradle", "test", "--tests", "OrderServiceTest"), "argv");
        ProjectBaseline.VerificationCandidate selectedGradleTestEquals = ProjectBaseline.classifyVerification("gradle",
                root, root, List.of("gradle", "test", "--tests=OrderServiceTest"), "argv");
        ProjectBaseline.VerificationCandidate noCompileGradle = ProjectBaseline.classifyVerification("gradle", root,
                root, List.of("gradle", "build", "-xcompileJava"), "argv");
        ProjectBaseline.VerificationCandidate moduleGradle =
                ProjectBaseline.classifyVerification("gradle", root, root, List.of("gradle", ":module:test"), "argv");
        ProjectBaseline.VerificationCandidate mixedMaven =
                ProjectBaseline.classifyVerification("mixed", root, root, List.of("mvn", "test"), "argv");
        ProjectBaseline.VerificationCandidate mixedGradle =
                ProjectBaseline.classifyVerification("mixed", root, root, List.of("gradle", ":module:test"), "argv");
        ProjectBaseline.VerificationCandidate fullGitDiffCheck =
                ProjectBaseline.classifyVerification("unknown", root, root, List.of("git", "diff", "--check"), "argv");
        ProjectBaseline.VerificationCandidate scopedGitDiffCheck = ProjectBaseline.classifyVerification("unknown", root,
                root, List.of("git", "diff", "--check", "--", "README.md"), "argv");

        assertThat(maven.qualified()).isTrue();
        assertThat(maven.scopePaths()).containsExactly(".");
        assertThat(offlineWrapper.qualified()).isTrue();
        assertThat(offlineWrapper.kind()).isEqualTo("MAVEN_COMPILE");
        assertThat(compile.qualified()).isTrue();
        assertThat(compile.kind()).isEqualTo("MAVEN_COMPILE");
        assertThat(offlineWrapper.scopePaths()).containsExactly(".");
        assertThat(skippedMaven.qualified()).isTrue();
        assertThat(skippedMaven.kind()).isEqualTo("MAVEN_COMPILE");
        assertThat(skippedPackage.qualified()).isTrue();
        assertThat(skippedPackage.kind()).isEqualTo("MAVEN_COMPILE");
        assertThat(skippedPackage.scopePaths()).containsExactly("module");
        assertThat(skippedDirectPlugin.qualified()).isFalse();
        assertThat(skippedMainCompilation.qualified()).isFalse();
        assertThat(scopedMaven.qualified()).isTrue();
        assertThat(scopedMaven.scopePaths()).containsExactly("module");
        assertThat(compactScopedMaven.qualified()).isFalse();
        assertThat(repeatedScopedMaven.qualified()).isFalse();
        assertThat(selectedMavenTest.qualified()).isFalse();
        assertThat(helpMaven.qualified()).isFalse();
        assertThat(helpMaven.candidate()).isTrue();
        assertThat(helpMaven.reasonCode()).isEqualTo("VALIDATION_NOT_EXECUTED");
        assertThat(showVersionMaven.qualified()).isTrue();
        assertThat(failNeverMaven.qualified()).isFalse();
        assertThat(failNeverMaven.candidate()).isTrue();
        assertThat(failNeverMaven.reasonCode()).isEqualTo("VALIDATION_FAILURE_IGNORED");
        assertThat(nonRecursiveMaven.qualified()).isFalse();
        assertThat(nonRecursiveMaven.reasonCode()).isEqualTo("AMBIGUOUS_VALIDATION_SCOPE");
        assertThat(resumedMaven.qualified()).isFalse();
        assertThat(resumedMaven.reasonCode()).isEqualTo("AMBIGUOUS_VALIDATION_SCOPE");
        assertThat(excludedGradle.qualified()).isFalse();
        assertThat(compiledGradle.qualified()).isTrue();
        assertThat(compiledGradle.kind()).isEqualTo("GRADLE_COMPILE");
        assertThat(assembledGradle.kind()).isEqualTo("GRADLE_COMPILE");
        assertThat(buildWithoutTests.kind()).isEqualTo("GRADLE_COMPILE");
        assertThat(checkWithoutTests.qualified()).isFalse();
        assertThat(dryRunGradle.qualified()).isFalse();
        assertThat(dryRunGradle.reasonCode()).isEqualTo("VALIDATION_NOT_EXECUTED");
        assertThat(taskGraphGradle.qualified()).isFalse();
        assertThat(taskGraphGradle.reasonCode()).isEqualTo("VALIDATION_NOT_EXECUTED");
        assertThat(testDryRunGradle.qualified()).isFalse();
        assertThat(testDryRunGradle.reasonCode()).isEqualTo("VALIDATION_TESTS_NOT_EXECUTED");
        assertThat(selectedGradleTest.qualified()).isFalse();
        assertThat(selectedGradleTest.candidate()).isTrue();
        assertThat(selectedGradleTest.reasonCode()).isEqualTo("VALIDATION_PARTIAL_TEST_SELECTION");
        assertThat(selectedGradleTestEquals.qualified()).isFalse();
        assertThat(noCompileGradle.qualified()).isFalse();
        assertThat(noCompileGradle.reasonCode()).isEqualTo("VALIDATION_COMPILATION_EXCLUDED");
        assertThat(moduleGradle.qualified()).isFalse();
        assertThat(moduleGradle.reasonCode()).isEqualTo("AMBIGUOUS_VALIDATION_SCOPE");
        assertThat(moduleGradle.scopePaths()).isEmpty();
        assertThat(mixedMaven.qualified()).isTrue();
        assertThat(mixedMaven.kind()).isEqualTo("MAVEN");
        assertThat(mixedGradle.qualified()).isFalse();
        assertThat(mixedGradle.reasonCode()).isEqualTo("AMBIGUOUS_VALIDATION_SCOPE");
        assertThat(mixedGradle.kind()).isEqualTo("GRADLE");
        assertThat(fullGitDiffCheck.qualified()).isTrue();
        assertThat(fullGitDiffCheck.scopePaths()).containsExactly(".");
        assertThat(scopedGitDiffCheck.qualified()).isFalse();
    }

    @Test
    void workspaceRootVerifyScriptIsAnExactProjectValidationBoundary() throws Exception {
        Files.writeString(root.resolve("verify.sh"), "#!/bin/sh\nexit 0\n");
        Path nested = Files.createDirectories(root.resolve("nested"));
        Files.writeString(nested.resolve("verify.sh"), "#!/bin/sh\nexit 0\n");
        Path canonicalRoot = root.toRealPath();
        Path canonicalNested = nested.toRealPath();

        ProjectBaseline.VerificationCandidate direct = ProjectBaseline.classifyVerification("unknown", canonicalRoot,
                canonicalRoot, List.of("./verify.sh"), "argv");
        ProjectBaseline.VerificationCandidate interpreter = ProjectBaseline.classifyVerification("unknown",
                canonicalRoot, canonicalRoot, List.of("sh", "verify.sh"), "argv");
        ProjectBaseline.VerificationCandidate withArguments = ProjectBaseline.classifyVerification("unknown",
                canonicalRoot, canonicalRoot, List.of("./verify.sh", "--skip"), "argv");
        ProjectBaseline.VerificationCandidate nestedScript = ProjectBaseline.classifyVerification("unknown",
                canonicalRoot, canonicalNested, List.of("./verify.sh"), "argv");
        ProjectBaseline.VerificationCandidate shell = ProjectBaseline.classifyVerification("unknown", canonicalRoot,
                canonicalRoot, List.of("./verify.sh"), "shell");

        assertThat(direct.qualified()).isTrue();
        assertThat(direct.kind()).isEqualTo("PROJECT_VERIFY_SCRIPT");
        assertThat(direct.scopePaths()).containsExactly(".");
        assertThat(interpreter.qualified()).isTrue();
        assertThat(withArguments.qualified()).isFalse();
        assertThat(nestedScript.qualified()).isFalse();
        assertThat(shell.qualified()).isFalse();
    }

    @Test
    void workspaceRootNodeTestIsAnExactProjectValidationBoundary() throws Exception {
        Files.writeString(root.resolve("test.js"), "process.exit(0);\n");
        Files.writeString(root.resolve("test-ludo.js"), "process.exit(0);\n");
        Files.writeString(root.resolve("engine.test.mjs"), "process.exit(0);\n");
        Files.writeString(root.resolve("helper.js"), "process.exit(0);\n");
        Path nested = Files.createDirectories(root.resolve("nested"));
        Files.writeString(nested.resolve("test.js"), "process.exit(0);\n");
        Path canonicalRoot = root.toRealPath();
        Path canonicalNested = nested.toRealPath();

        ProjectBaseline.VerificationCandidate conventional = ProjectBaseline.classifyVerification("unknown",
                canonicalRoot, canonicalRoot, List.of("node", "test.js"), "argv");
        ProjectBaseline.VerificationCandidate namedTest = ProjectBaseline.classifyVerification("unknown", canonicalRoot,
                canonicalRoot, List.of("node", "test-ludo.js"), "argv");
        ProjectBaseline.VerificationCandidate suffixTest = ProjectBaseline.classifyVerification("unknown", canonicalRoot,
                canonicalRoot, List.of("node", "engine.test.mjs"), "argv");
        ProjectBaseline.VerificationCandidate absolute = ProjectBaseline.classifyVerification("unknown", canonicalRoot,
                canonicalRoot, List.of("/usr/local/bin/node", root.resolve("test.js").toString()), "argv");
        ProjectBaseline.VerificationCandidate withArguments = ProjectBaseline.classifyVerification("unknown",
                canonicalRoot, canonicalRoot, List.of("node", "test.js", "--skip"), "argv");
        ProjectBaseline.VerificationCandidate arbitraryScript = ProjectBaseline.classifyVerification("unknown",
                canonicalRoot, canonicalRoot, List.of("node", "helper.js"), "argv");
        ProjectBaseline.VerificationCandidate nestedScript = ProjectBaseline.classifyVerification("unknown",
                canonicalRoot, canonicalNested, List.of("node", "test.js"), "argv");
        ProjectBaseline.VerificationCandidate shell = ProjectBaseline.classifyVerification("unknown", canonicalRoot,
                canonicalRoot, List.of("node", "test.js"), "shell");

        assertThat(conventional.qualified()).isTrue();
        assertThat(conventional.kind()).isEqualTo("NODE_TEST");
        assertThat(conventional.scopePaths()).containsExactly(".");
        assertThat(namedTest.qualified()).isTrue();
        assertThat(namedTest.kind()).isEqualTo("NODE_TEST");
        assertThat(suffixTest.qualified()).isTrue();
        assertThat(absolute.qualified()).isTrue();
        assertThat(withArguments.qualified()).isFalse();
        assertThat(arbitraryScript.qualified()).isFalse();
        assertThat(nestedScript.qualified()).isFalse();
        assertThat(shell.qualified()).isFalse();
    }

    @Test
    void nodeCheckIsScopedJavaScriptSyntaxEvidenceNotAProjectTest() throws Exception {
        Files.writeString(root.resolve("app.js"), "const ready = true;\n");
        Path canonicalRoot = root.toRealPath();

        ProjectBaseline.VerificationCandidate syntax = ProjectBaseline.classifyVerification("unknown", canonicalRoot,
                canonicalRoot, List.of("node", "--check", "app.js"), "argv");
        ProjectBaseline.VerificationCandidate missing = ProjectBaseline.classifyVerification("unknown", canonicalRoot,
                canonicalRoot, List.of("node", "--check", "missing.js"), "argv");

        assertThat(syntax.qualified()).isTrue();
        assertThat(syntax.kind()).isEqualTo("JAVASCRIPT_SYNTAX");
        assertThat(syntax.scopePaths()).containsExactly("app.js");
        assertThat(missing.qualified()).isFalse();
        assertThat(missing.reasonCode()).isEqualTo("VALIDATION_SCOPE_OUTSIDE_WORKSPACE");
    }

    @Test
    void patchCrashAfterFirstCommitIsRolledBackOnReopen() throws Exception {
        Path artifacts = Files.createDirectory(root.resolve("artifacts"));
        Path first = root.resolve("first.txt");
        Path second = root.resolve("second.txt");
        Files.writeString(first, "first before\n");
        Files.writeString(second, "second before\n");

        assertThatThrownBy(() -> crashPatch(artifacts, first, second, 0)).isInstanceOf(SimulatedCrash.class);
        assertThat(Files.readString(first)).isEqualTo("first after\n");
        assertThat(Files.readString(second)).isEqualTo("second before\n");

        try (CodeWorkspace recovered = CodeWorkspace.builder(root).artifactDirectory(artifacts).build()) {
            assertThat(Files.readString(first)).isEqualTo("first before\n");
            assertThat(Files.readString(second)).isEqualTo("second before\n");
            assertThat(recovered.evidenceJson()).contains("ROLLED_BACK", "first.txt", "second.txt");
        }
    }

    @Test
    void binaryDeleteCrashIsRolledBackFromExactJournalBackup() throws Exception {
        Path artifacts = Files.createDirectory(root.resolve("artifacts"));
        Path binary = root.resolve("Generated.class");
        Path source = root.resolve("Source.java");
        byte[] content = new byte[] {(byte) 0xca, (byte) 0xfe, (byte) 0xba, (byte) 0xbe, 0, 1};
        Files.write(binary, content);
        Files.writeString(source, "class Source { int value = 1; }\n");

        assertThatThrownBy(() -> crashBinaryDelete(artifacts, binary, source)).isInstanceOf(SimulatedCrash.class);
        assertThat(binary).doesNotExist();
        assertThat(source).hasContent("class Source { int value = 1; }\n");

        try (CodeWorkspace recovered = CodeWorkspace.builder(root).artifactDirectory(artifacts).build()) {
            assertThat(Files.readAllBytes(binary)).isEqualTo(content);
            assertThat(source).hasContent("class Source { int value = 1; }\n");
            assertThat(recovered.evidenceJson()).contains("ROLLED_BACK", "Generated.class", "Source.java");
        }
    }

    @Test
    void retiredPatchJournalSchemaFailsClosed() throws Exception {
        Path artifacts = Files.createDirectory(root.resolve("artifacts"));
        Path first = root.resolve("first.txt");
        Path second = root.resolve("second.txt");
        Files.writeString(first, "first before\n");
        Files.writeString(second, "second before\n");
        assertThatThrownBy(() -> crashPatch(artifacts, first, second, 0)).isInstanceOf(SimulatedCrash.class);
        Path journal;
        try (var journals = Files.list(artifacts.resolve("patch-journal"))) {
            journal = journals
                .filter(path -> path.toString().endsWith(".json"))
                .findFirst()
                .orElseThrow();
        }
        rewriteAsSchemaOne(journal);

        try (CodeWorkspace recovered = CodeWorkspace.builder(root).artifactDirectory(artifacts).build()) {
            assertThat(recovered.evidenceJson()).contains("UNKNOWN", "JOURNAL_INVALID");
            ToolResult blocked = invoke(tool(recovered, "apply_patch"),
                    Map.of("files",
                            List.of(Map.of("path", "blocked.txt", "expectedSha256", "absent", "content",
                                    "must not apply\n"))));
            assertThat(blocked.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
            assertThat(root.resolve("blocked.txt")).doesNotExist();
        }
    }

    @Test
    void journalFailureBeforeCommitIsKnownAndReconciledInProcess() throws Exception {
        Path file = root.resolve("file.txt");
        Files.writeString(file, "before\n");
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve("artifacts"))
            .faultInjector((point, index) -> {
                if (point == FaultPoint.PATCH_JOURNAL_WRITE && index == 1) {
                    throw new IOException("injected journal write failure");
                }
            })
            .build()) {
            ToolResult patch = invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(update("file.txt", CodeDigests.sha256(Files.readAllBytes(file)), "before", "after"))));

            assertThat(patch.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(patch.errorCode()).isEqualTo("code.patch-journal-unavailable");
            assertThat(Files.readString(file)).isEqualTo("before\n");

            ToolResult command = invoke(tool(workspace, "run_command"), Map.of("argv", javaCommand("environment")));
            assertThat(command.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(workspace.evidenceJson()).contains("ROLLED_BACK", "file.txt");
        }
    }

    @Test
    void patchCrashAfterLastCommitIsRecognizedAsCompleted() throws Exception {
        Path artifacts = Files.createDirectory(root.resolve("artifacts"));
        Path first = root.resolve("first.txt");
        Path second = root.resolve("second.txt");
        Files.writeString(first, "first before\n");
        Files.writeString(second, "second before\n");

        assertThatThrownBy(() -> crashPatch(artifacts, first, second, 1)).isInstanceOf(SimulatedCrash.class);

        try (CodeWorkspace recovered = CodeWorkspace.builder(root).artifactDirectory(artifacts).build()) {
            assertThat(Files.readString(first)).isEqualTo("first after\n");
            assertThat(Files.readString(second)).isEqualTo("second after\n");
            assertThat(recovered.evidenceJson()).contains("COMPLETED", "first.txt", "second.txt");
        }
    }

    @Test
    void patchCrashAfterOwnedParentCreationRemovesOnlyItsOwnDirectories() throws Exception {
        Path artifacts = Files.createDirectory(root.resolve("artifacts"));
        assertThatThrownBy(() -> createNestedWithDirectoryCrash(artifacts, "generated/nested/File.java"))
            .isInstanceOf(SimulatedCrash.class);
        assertThat(root.resolve("generated")).isDirectory();

        try (CodeWorkspace recovered = CodeWorkspace.builder(root).artifactDirectory(artifacts).build()) {
            assertThat(root.resolve("generated")).doesNotExist();
            assertThat(recovered.evidenceJson()).contains("ROLLED_BACK", "generated/nested");
        }
    }

    @Test
    void recoveryKeepsAnUnownedReplacementDirectoryAndReportsUnknown() throws Exception {
        Path artifacts = Files.createDirectory(root.resolve("artifacts"));
        assertThatThrownBy(() -> createNestedWithDirectoryCrash(artifacts, "generated/nested/File.java"))
            .isInstanceOf(SimulatedCrash.class);
        Path generated = root.resolve("generated");
        try (var paths = Files.list(generated)) {
            Path marker =
                    paths
                .filter(path -> path.getFileName().toString().endsWith("-directory.marker"))
                .findFirst()
                .orElseThrow();
            Files.delete(marker);
        }

        try (CodeWorkspace recovered = CodeWorkspace.builder(root).artifactDirectory(artifacts).build()) {
            assertThat(generated).isDirectory();
            assertThat(recovered.evidenceJson()).contains("UNKNOWN", "generated");
            ToolResult blocked = invoke(tool(recovered, "apply_patch"),
                    Map.of("files",
                            List.of(Map.of("path", "safe.txt", "expectedSha256", "absent", "content",
                                    "must not " + "apply\\n"))));
            assertThat(blocked.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
            assertThat(root.resolve("safe.txt")).doesNotExist();
        }
    }

    @Test
    void moveCrashAfterDestinationCommitRestoresSourceAndParents() throws Exception {
        Path artifacts = Files.createDirectory(root.resolve("artifacts"));
        Path source = root.resolve("Source.java");
        Files.writeString(source, "class Source {}\n");
        assertThatThrownBy(() -> crashMove(artifacts, source, 0)).isInstanceOf(SimulatedCrash.class);
        assertThat(source).exists();
        assertThat(root.resolve("new/location/Source.java")).exists();

        try (CodeWorkspace recovered = CodeWorkspace.builder(root).artifactDirectory(artifacts).build()) {
            assertThat(source).hasContent("class Source {}\n");
            assertThat(root.resolve("new")).doesNotExist();
            assertThat(recovered.evidenceJson()).contains("ROLLED_BACK", "Source.java");
        }
    }

    @Test
    void moveCrashAfterSourceDeleteIsRecognizedAsCompleted() throws Exception {
        Path artifacts = Files.createDirectory(root.resolve("artifacts"));
        Path source = root.resolve("Source.java");
        Files.writeString(source, "class Source {}\n");
        assertThatThrownBy(() -> crashMove(artifacts, source, 1)).isInstanceOf(SimulatedCrash.class);

        try (CodeWorkspace recovered = CodeWorkspace.builder(root).artifactDirectory(artifacts).build()) {
            assertThat(source).doesNotExist();
            assertThat(root.resolve("new/location/Source.java")).hasContent("class Source {}\n");
            assertThat(recovered.evidenceJson()).contains("COMPLETED", "Source.java");
        }
    }

    @Test
    void recoveryNeverOverwritesAnExternalChange() throws Exception {
        Path artifacts = Files.createDirectory(root.resolve("artifacts"));
        Path first = root.resolve("first.txt");
        Path second = root.resolve("second.txt");
        Files.writeString(first, "first before\n");
        Files.writeString(second, "second before\n");
        assertThatThrownBy(() -> crashPatch(artifacts, first, second, 0)).isInstanceOf(SimulatedCrash.class);
        Files.writeString(first, "external\n");

        try (CodeWorkspace recovered = CodeWorkspace.builder(root).artifactDirectory(artifacts).build()) {
            assertThat(Files.readString(first)).isEqualTo("external\n");
            assertThat(recovered.evidenceJson()).contains("UNKNOWN", "actualHashes", "first.txt");
            ToolResult blocked = invoke(tool(recovered, "apply_patch"),
                    Map.of("files",
                            List.of(
                                    update("second.txt", CodeDigests.sha256(Files.readAllBytes(second)), "second before",
                                            "must not apply"))));
            assertThat(blocked.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
            assertThat(Files.readString(second)).isEqualTo("second before\n");
        }

        try (CodeWorkspace reopened = CodeWorkspace.builder(root).artifactDirectory(artifacts).build()) {
            assertThat(reopened.evidenceJson()).contains("UNKNOWN", "actualHashes", "first.txt");
            ToolResult blocked = invoke(tool(reopened, "run_command"), Map.of("argv", javaCommand("environment")));
            assertThat(blocked.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
            assertThat(blocked.errorCode()).isEqualTo("code.command-recovery-unresolved");
            assertThat(Files.readString(first)).isEqualTo("external\n");
        }
    }

    @Test
    void recoveryRejectsAParentReplacedByASymbolicLink() throws Exception {
        Path artifacts = Files.createDirectory(root.resolve("artifacts"));
        Path directory = Files.createDirectory(root.resolve("source"));
        Path first = directory.resolve("first.txt");
        Path second = directory.resolve("second.txt");
        Files.writeString(first, "first before\n");
        Files.writeString(second, "second before\n");
        assertThatThrownBy(() -> crashPatch(artifacts, first, second, 0)).isInstanceOf(SimulatedCrash.class);

        Files.move(directory, root.resolve("original-source"));
        Path external = Files.createDirectory(root.resolve("external"));
        Path externalFirst = external.resolve("first.txt");
        Files.writeString(externalFirst, "first after\n");
        Files.writeString(external.resolve("second.txt"), "second before\n");
        try {
            Files.createSymbolicLink(directory, external);
        } catch (IOException | UnsupportedOperationException unsupported) {
            Assumptions.abort("Symbolic links are unavailable");
        }

        try (CodeWorkspace recovered = CodeWorkspace.builder(root).artifactDirectory(artifacts).build()) {
            assertThat(recovered.evidenceJson()).contains("UNKNOWN", "JOURNAL_INVALID");
            assertThat(Files.readString(externalFirst)).isEqualTo("first after\n");
            ToolResult blocked = invoke(tool(recovered, "apply_patch"),
                    Map.of("files",
                            List.of(
                                    update("external/first.txt", CodeDigests.sha256(Files.readAllBytes(externalFirst)),
                                            "first after", "must not apply"))));
            assertThat(blocked.outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
        }
    }

    @Test
    void planProfileKeepsAllToolsButRejectsMutationAndExecution() throws Exception {
        Files.writeString(root.resolve("file.txt"), "before\n");
        try (CodeWorkspace workspace =
                CodeWorkspace.builder(root).artifactDirectory(root.resolve("artifacts")).readOnly().build()) {
            assertThat(workspace.tools()).hasSize(8);
            assertThat(invoke(tool(workspace, "read_file"), Map.of("path", "file.txt")).outcome())
                .isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(invoke(tool(workspace, "list_files"), Map.of()).outcome()).isEqualTo(
                    ToolResult.Outcome.SUCCEEDED);
            assertThat(invoke(tool(workspace, "run_command"), Map.of("argv", javaCommand("environment"))).errorCode())
                .isEqualTo("code.workspace-authority-denied");
            assertThat(invoke(tool(workspace, "write_file"),
                    Map.of("path", "new.txt", "expectedSha256", "absent", "content", "new\n"))
                .errorCode())
                .isEqualTo("code.execution-profile-denied");
            assertThat(invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(
                                    update("file.txt", CodeDigests.sha256(Files.readAllBytes(root.resolve("file.txt"))),
                                            "before", "after"))))
                .errorCode())
                .isEqualTo("code.execution-profile-denied");
        }
    }

    @Test
    void trustedHostSettlesNaturalExitWithoutClaimingContainment() throws Exception {
        try (CodeWorkspace workspace = CodeWorkspace
            .builder(root)
            .artifactDirectory(root.resolve("artifacts"))
            .build()) {
            ToolResult result = invoke(tool(workspace, "run_command"), Map.of("argv", javaCommand("environment")));

            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(result.structuredJson().orElseThrow())
                .contains("\"mechanism\":\"HOST_PROCESS\"", "\"boundary\":\"UNCONFINED\"",
                        "\"filesystemEnforcement\":\"NONE\"", "\"networkEnforcement\":\"NONE\"",
                        "\"observedTreeSettled\":true", "\"cleanupProven\":false", "\"stage\":\"SETTLED\"")
                .doesNotContain("UNATTENDED", "sandboxed");
        }
    }

    private void crashPatch(Path artifacts, Path first, Path second, int crashIndex) throws Exception {
        try (CodeWorkspace workspace =
                CodeWorkspace
            .builder(root)
            .artifactDirectory(artifacts)
            .faultInjector((point, index) -> {
                if (point == FaultPoint.PATCH_AFTER_MOVE && index == crashIndex) {
                    throw new SimulatedCrash("patch crash " + index);
                }
            })
            .build()) {
            invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(update(root.relativize(first).toString().replace('\\', '/'),
                                            CodeDigests.sha256(Files.readAllBytes(first)), "first before", "first after"),
                                    update(root.relativize(second).toString().replace('\\', '/'),
                                            CodeDigests.sha256(Files.readAllBytes(second)), "second before",
                                            "second after"))));
        }
    }

    private void crashBinaryDelete(Path artifacts, Path binary, Path source) throws Exception {
        try (CodeWorkspace workspace =
                CodeWorkspace
            .builder(root)
            .artifactDirectory(artifacts)
            .faultInjector((point, index) -> {
                if (point == FaultPoint.PATCH_AFTER_MOVE && index == 0) {
                    throw new SimulatedCrash("binary delete crash");
                }
            })
            .build()) {
            invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(Map.of("operation", "delete", "path",
                                            root.relativize(binary).toString().replace('\\', '/'), "expectedSha256",
                                            CodeDigests.sha256(Files.readAllBytes(binary))),
                                    update(root.relativize(source).toString().replace('\\', '/'),
                                            CodeDigests.sha256(Files.readAllBytes(source)), "value = 1", "value = 2"))));
        }
    }

    private void createNestedWithDirectoryCrash(Path artifacts, String path) throws Exception {
        try (CodeWorkspace workspace =
                CodeWorkspace
            .builder(root)
            .artifactDirectory(artifacts)
            .faultInjector((point, index) -> {
                if (point == FaultPoint.PATCH_AFTER_DIRECTORY && index == 0) {
                    throw new SimulatedCrash("directory crash");
                }
            })
            .build()) {
            invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(Map.of("path", path, "expectedSha256", "absent", "content", "class File {}\n"))));
        }
    }

    private void crashMove(Path artifacts, Path source, int crashIndex) throws Exception {
        try (CodeWorkspace workspace =
                CodeWorkspace
            .builder(root)
            .artifactDirectory(artifacts)
            .faultInjector((point, index) -> {
                if (point == FaultPoint.PATCH_AFTER_MOVE && index == crashIndex) {
                    throw new SimulatedCrash("move crash " + index);
                }
            })
            .build()) {
            invoke(tool(workspace, "apply_patch"),
                    Map.of("files",
                            List.of(Map.of("operation", "move", "path", root.relativize(source).toString(),
                                    "destination", "new/location/Source.java", "expectedSha256",
                                    CodeDigests.sha256(Files.readAllBytes(source))))));
        }
    }

    private static Tool tool(CodeWorkspace workspace, String name) {
        return workspace
            .tools()
            .stream()
            .filter(candidate -> candidate.spec().name().equals(name))
            .findFirst()
            .orElseThrow();
    }

    private static ArtifactProvenance provenance(String producer, String operation, String sourceDigest) {
        return new ArtifactProvenance(producer, "run", "turn", "call", operation, sourceDigest);
    }

    private static String digest(String value) {
        return CodeDigests.sha256(value);
    }

    private static final class MutableClock extends Clock {
        private Instant current;

        private MutableClock(Instant current) {
            this.current = current;
        }

        private void advance(Duration duration) {
            current = current.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            if (!ZoneOffset.UTC.equals(zone)) {
                throw new IllegalArgumentException("Only UTC is supported");
            }
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    @SuppressWarnings("unchecked")
    private static void rewriteAsSchemaOne(Path journal) throws IOException {
        Map<String, Object> document = JSON.readValue(Files.readString(journal), Map.class);
        document.put("schemaVersion", 1);
        document.remove("directories");
        for (Object value : (List<Object>) document.get("files")) {
            Map<String, Object> file = (Map<String, Object>) value;
            boolean existed = !"absent".equals(file.get("oldSha256"));
            file.put("existed", existed);
            file.put("permissions", existed ? file.get("oldPermissions") : List.of());
            file.remove("oldPermissions");
            file.remove("newPermissions");
        }
        Files.writeString(journal, JSON.writeValueAsString(document));
    }

    private static ProcessHandle awaitFixtureProcess(Path pid) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        try {
            while (!Files.isRegularFile(pid)) {
                if (System.nanoTime() >= deadline) throw new AssertionError("Fixture PID was not published: " + pid);
                Thread.sleep(10);
            }
            long value = Long.parseLong(Files.readString(pid));
            return ProcessHandle.of(value).orElseThrow(() -> new AssertionError("Fixture exited before handshake"));
        } catch (IOException | InterruptedException failure) {
            throw new AssertionError("Fixture handshake failed", failure);
        }
    }

    private static void releaseFixture(Path path) {
        try {
            Files.writeString(path, "release");
        } catch (IOException failure) {
            throw new AssertionError("Fixture release failed", failure);
        }
    }

    private static void awaitFixtureExit(ProcessHandle process) {
        try {
            process.onExit().get(20, TimeUnit.SECONDS);
        } catch (Exception failure) {
            throw new AssertionError("Fixture did not exit", failure);
        }
    }

    private static void stopFixture(ProcessHandle process) {
        if (process != null && process.isAlive()) {
            process.destroyForcibly();
            awaitFixtureExit(process);
        }
    }

    private static ToolResult invoke(Tool tool, Map<String, ?> arguments) {
        return invoke(tool, arguments, ignored -> {});
    }

    private static ToolResult invoke(Tool tool, Map<String, ?> arguments,
            Consumer<ToolProgress> progress) {
        return tool
            .handler()
            .execute(new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call"), tool.spec().name(),
                            ToolInput.json(CodeJson.write(arguments)), Map.of()),
                    new ToolExecutionContext(Instant.now().plusSeconds(30), () -> false, progress))
            .toCompletableFuture()
            .join();
    }

    private static Map<String, Object> update(String path, String expectedHash, String oldText, String newText) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("path", path);
        result.put("expectedSha256", expectedHash);
        result.put("replacements", List.of(Map.of("oldText", oldText, "newText", newText)));
        return result;
    }

    private static List<String> javaCommand(String... arguments) {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-cp");
        command.add(System.getProperty("java.class.path"));
        command.add(CodeWorkspaceTest.CommandFixture.class.getName());
        command.addAll(List.of(arguments));
        return command;
    }
}
