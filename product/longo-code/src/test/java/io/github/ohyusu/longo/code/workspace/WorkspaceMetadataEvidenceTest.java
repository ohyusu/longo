package io.github.ohyusu.longo.code.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.code.CodeAgentService;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.AgentRunners;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
class WorkspaceMetadataEvidenceTest {
    @TempDir
    Path temporary;

    @BeforeEach
    void requirePosixFilesystem() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
    }

    @Test
    void actualModeOnlyCommandCannotBeReportedAsAnUnchangedAnswer() throws Exception {
        Fixture fixture = fixture();
        byte[] original = Files.readAllBytes(fixture.note());
        ScriptedModel model = new ScriptedModel("mode-only")
                .enqueue(command("chmod", "/bin/chmod", "u+x", "note.txt"))
                .enqueue(finalResponse());

        CodeRunOutcome outcome = run(fixture, model);

        assertThat(Files.readAllBytes(fixture.note())).isEqualTo(original);
        assertThat(Files.getPosixFilePermissions(fixture.note())).contains(PosixFilePermission.OWNER_EXECUTE);
        assertThat(outcome.status()).isEqualTo(CodeRunOutcome.Status.PARTIAL);
        assertThat(outcome.reasonCode()).isEqualTo("code.verification-required");
        assertThat(outcome.changes().files()).isEmpty();
        assertThat(outcome.changes().truncated()).isTrue();
        assertThat(outcome.verification().evidenceComplete()).isFalse();
    }

    @Test
    void chmodAfterRealAcceptedVerificationMakesThatVerificationStale() throws Exception {
        Fixture fixture = fixture();
        ScriptedModel model = new ScriptedModel("mode-after-verification")
                .enqueue(edit())
                .enqueue(command("verify", "./verify.sh"))
                .enqueue(command("chmod", "/bin/chmod", "u+x", "note.txt"))
                .enqueue(finalResponse());

        CodeRunOutcome outcome = run(fixture, model);

        assertThat(outcome.verification().attempts()).anySatisfy(attempt ->
                assertThat(attempt.outcome()).isEqualTo(CodeRunOutcome.VerificationAttemptOutcome.PASSED));
        assertThat(Files.getPosixFilePermissions(fixture.note())).contains(PosixFilePermission.OWNER_EXECUTE);
        assertThat(outcome.verification().relation()).isEqualTo(CodeRunOutcome.VerificationRelation.STALE);
        assertThat(outcome.status()).isEqualTo(CodeRunOutcome.Status.PARTIAL);
        assertThat(outcome.verification().evidenceComplete()).isFalse();
    }

    @Test
    void currentVerificationCannotMakeUnrepresentedContentAndModeChangesComplete() throws Exception {
        Fixture fixture = fixture();
        ScriptedModel model = new ScriptedModel("mixed-mode-before-verification")
                .enqueue(edit())
                .enqueue(command("chmod", "/bin/chmod", "u+x", "note.txt"))
                .enqueue(command("verify", "./verify.sh"))
                .enqueue(finalResponse());

        CodeRunOutcome outcome = run(fixture, model);

        assertThat(Files.readString(fixture.note())).isEqualTo("after\n");
        assertThat(Files.getPosixFilePermissions(fixture.note())).contains(PosixFilePermission.OWNER_EXECUTE);
        assertThat(outcome.verification().relation()).isEqualTo(CodeRunOutcome.VerificationRelation.CURRENT);
        assertThat(outcome.verification().evidenceComplete()).isFalse();
        assertThat(outcome.changes().files()).containsOnlyKeys("note.txt");
        assertThat(outcome.changes().truncated()).isTrue();
        assertThat(outcome.status()).isEqualTo(CodeRunOutcome.Status.PARTIAL);
    }

    @Test
    void checkpointReopenRetainsOriginalModeInsteadOfRecapturingTheChangedBaseline() throws Exception {
        Fixture fixture = fixture();
        Path artifacts = Files.createDirectory(fixture.artifacts());
        WorkspacePaths paths = WorkspacePaths.open(fixture.root());
        WorkspaceEvidence original = WorkspaceEvidenceCheckpoint.openPreparedWriter(paths, artifacts, FaultInjector.NONE);
        String originalDigest = original.openingTreeSnapshot().digest();
        Files.setPosixFilePermissions(fixture.note(), PosixFilePermissions.fromString("rwxr--r--"));

        WorkspaceEvidence reopened = WorkspaceEvidenceCheckpoint.openPreparedWriter(paths, artifacts, FaultInjector.NONE);
        WorkspaceEvidence.ProductSnapshot current = reopened.productSnapshot(paths);

        assertThat(reopened.openingTreeSnapshot().digest()).isEqualTo(originalDigest);
        assertThat(current.currentTree().digest()).isNotEqualTo(originalDigest);
        assertThat(current.currentTree().complete()).isTrue();
        assertThat(current.changedFiles()).isEmpty();
        assertThat(current.changedFilesTruncated()).isTrue();
    }

    @Test
    void aRegularFileCannotAliasTheOriginalSymbolicLinkFingerprint() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path entry = root.resolve("entry");
        Files.createSymbolicLink(entry, Path.of("target"));
        var linkPermissions = Files.getPosixFilePermissions(entry, LinkOption.NOFOLLOW_LINKS);
        WorkspacePaths paths = WorkspacePaths.open(root);
        WorkspaceEvidence evidence = WorkspaceEvidence.capture(paths);
        WorkspaceEvidence.TreeSnapshot original = evidence.openingTreeSnapshot();
        assertThat(original.complete()).isTrue();

        Files.delete(entry);
        Files.write(entry, "symlink\0target\0".getBytes(StandardCharsets.UTF_8));
        Files.setPosixFilePermissions(entry, linkPermissions);
        WorkspaceEvidence.ProductSnapshot current = evidence.productSnapshot(paths);

        assertThat(current.currentTree().fileDigests().get("entry")).isEqualTo(original.fileDigests().get("entry"));
        assertThat(current.currentTree().digest()).isNotEqualTo(original.digest());
        assertThat(current.changedFilesTruncated()).isTrue();
    }

    @Test
    void ordinaryVerifiedContentChangeRemainsDeliverable() throws Exception {
        Fixture fixture = fixture();
        ScriptedModel model = new ScriptedModel("content-only-control")
                .enqueue(edit())
                .enqueue(command("verify", "./verify.sh"))
                .enqueue(finalResponse());

        CodeRunOutcome outcome = run(fixture, model);

        assertThat(outcome.status()).isEqualTo(CodeRunOutcome.Status.COMPLETED);
        assertThat(outcome.verification().relation()).isEqualTo(CodeRunOutcome.VerificationRelation.CURRENT);
        assertThat(outcome.verification().evidenceComplete()).isTrue();
        assertThat(outcome.changes().truncated()).isFalse();
    }

    private Fixture fixture() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path note = root.resolve("note.txt");
        Files.writeString(note, "before\n");
        Files.setPosixFilePermissions(note, PosixFilePermissions.fromString("rw-r--r--"));
        Path verifier = root.resolve("verify.sh");
        Files.writeString(verifier, "#!/bin/sh\nset -eu\n/usr/bin/grep -q '^after$' note.txt\n");
        Files.setPosixFilePermissions(verifier, PosixFilePermissions.fromString("rwxr-xr-x"));
        return new Fixture(root, note, temporary.resolve("artifacts"));
    }

    private static CodeRunOutcome run(Fixture fixture, ScriptedModel model) throws Exception {
        try (CodeWorkspace workspace = CodeWorkspace.builder(fixture.root())
                .artifactDirectory(fixture.artifacts()).build();
                AgentRunner runner = AgentRunners.create(AgentRunnerOptions.builder().build())) {
            return new CodeAgentService(runner, model, workspace).run(AgentRequest.text("Apply and verify the requested change"));
        }
    }

    private static ModelResponse edit() {
        return tool("edit", "edit_file", Map.of("path", "note.txt", "oldText", "before", "newText", "after"));
    }

    private static ModelResponse command(String id, String... argv) {
        return tool(id, "run_command", Map.of("argv", List.of(argv)));
    }

    private static ModelResponse tool(String id, String name, Map<String, ?> input) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id + "-message"), "",
                List.of(new ToolCall(ToolCallId.of(id), name, CodeJson.write(input)))));
    }

    private static ModelResponse finalResponse() {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of("final-message"), "Done", List.of()));
    }

    private record Fixture(Path root, Path note, Path artifacts) {}
}
