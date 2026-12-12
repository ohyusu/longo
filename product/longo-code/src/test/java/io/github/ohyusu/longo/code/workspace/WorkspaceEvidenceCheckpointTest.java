package io.github.ohyusu.longo.code.workspace;

import java.io.IOException;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.node.ObjectNode;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkspaceEvidenceCheckpointTest {
    @TempDir
    Path temporary;

    @Test
    void restoresOriginalBaselineChangedPathsCommandsAndVerificationWithoutRecapturing() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts"));
        Files.writeString(root.resolve("source.txt"), "before\n");
        WorkspacePaths paths = WorkspacePaths.open(root);
        WorkspaceEvidence original = WorkspaceEvidenceCheckpoint.open(paths, artifacts, FaultInjector.NONE);
        Files.writeString(root.resolve("source.txt"), "after\n");
        original.changed("source.txt", CodeDigests.sha256("after\n"));
        original.command(Map.of("commandDigest", "a".repeat(64), "exitCode", 0),
                WorkspaceEvidence.captureTree(paths, artifacts, FaultInjector.NONE), true, "a".repeat(64), "BUILD",
                List.of("source.txt"));

        WorkspaceEvidence restored = WorkspaceEvidenceCheckpoint.open(paths, artifacts, FaultInjector.NONE);
        assertThat(restored.openingText("source.txt")).contains("before\n");
        assertThat(restored.openingFileStates(List.of("source.txt")))
            .containsEntry("source.txt", CodeDigests.sha256("before\n"));
        WorkspaceEvidence.ProductSnapshot snapshot = restored.productSnapshot(paths);
        assertThat(snapshot.changedFiles()).containsEntry("source.txt", CodeDigests.sha256("after\n"));
        assertThat(snapshot.commands()).hasSize(1);
        assertThat(snapshot.verifiedCommandDigest()).isEqualTo("a".repeat(64));
        assertThat(snapshot.verificationRelation()).isEqualTo("CURRENT");
        Files.writeString(root.resolve("source.txt"), "another revision\n");
        assertThat(restored.productSnapshot(paths).verificationRelation()).isEqualTo("STALE");
    }

    @Test
    void legacyCheckpointsNeverAcquireCreationProofOnRead() throws Exception {
        Fixture fixture = fixture();
        Path file = fixture.artifacts().resolve("workspace-evidence.checkpoint");
        String saved = Files.readString(file);
        var legacy = (ObjectNode) CodeJson.object(saved.substring(saved.indexOf('\n') + 1));
        legacy.put("formatVersion", 2);
        legacy.remove("creations");
        ((ObjectNode) legacy.get("baselineTree")).remove("excluded");
        rewrite(file, legacy.toString());
        Files.writeString(fixture.root().resolve("appeared.txt"), "preexisting");
        WorkspaceEvidence restored = WorkspaceEvidenceCheckpoint.open(fixture.paths(), fixture.artifacts(), FaultInjector.NONE);
        var snapshot = restored.productSnapshot(fixture.paths());
        assertThat(snapshot.changedFiles()).doesNotContainKey("appeared.txt");
        assertThat(snapshot.changedFilesTruncated()).isTrue();
    }

    @Test
    void newlyVisibleFilesAreNeverAdditionsEvenAcrossRestart() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts"));
        Path notes = Files.createDirectories(root.resolve("local")).resolve("notes.txt");
        Files.writeString(notes, "pre-existing notes");
        Files.writeString(root.resolve(".gitignore"), "local/\n");
        WorkspacePaths paths = WorkspacePaths.open(root);
        WorkspaceEvidenceCheckpoint.open(paths, artifacts, FaultInjector.NONE);
        Files.writeString(root.resolve(".gitignore"), "build/\n");
        var restored = WorkspaceEvidenceCheckpoint.open(paths, artifacts, FaultInjector.NONE);
        var snapshot = restored.productSnapshot(paths);
        assertThat(snapshot.changedFiles()).containsOnlyKeys(".gitignore");
        assertThat(snapshot.changedFilesTruncated()).isTrue();
        assertThat(snapshot.unlistedChangeObserved()).isTrue();
        assertThat(notes).hasContent("pre-existing notes");
    }

    @Test
    void missingCheckpointAfterInitializationNeverCreatesANewBaseline() throws Exception {
        Fixture fixture = fixture();
        Files.delete(fixture.artifacts().resolve("workspace-evidence.checkpoint"));
        Files.writeString(fixture.root().resolve("source.txt"), "after");
        assertThatThrownBy(() -> WorkspaceEvidenceCheckpoint.open(fixture.paths(), fixture.artifacts(),
                FaultInjector.NONE))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("recapturing a baseline is forbidden");
    }

    @Test
    void preparedRecoveryRejectsAnEntirelyMissingArtifactHistory() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path artifacts = Files.createDirectory(temporary.resolve("replacement-artifacts"));
        Files.writeString(root.resolve("source.txt"), "already changed");
        assertThatThrownBy(() -> WorkspaceEvidenceCheckpoint.open(WorkspacePaths.open(root), artifacts,
                FaultInjector.NONE, true))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("Prepared workspace evidence is missing");
        assertThat(artifacts.resolve("workspace-evidence.checkpoint")).doesNotExist();
    }

    @Test
    void corruptedCheckpointCannotBeAcceptedAsTheCurrentWorkspace() throws Exception {
        Fixture fixture = fixture();
        Path file = fixture.artifacts().resolve("workspace-evidence.checkpoint");
        byte[] bytes = Files.readAllBytes(file);
        bytes[bytes.length - 3] ^= 1;
        Files.write(file, bytes);
        assertThatThrownBy(() -> WorkspaceEvidenceCheckpoint.open(fixture.paths(), fixture.artifacts(),
                FaultInjector.NONE))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("checksum");
    }

    @Test
    void checkpointSchemaRejectsUnknownFieldsAndFractionalVersions() throws Exception {
        Fixture fixture = fixture();
        Path file = fixture.artifacts().resolve("workspace-evidence.checkpoint");
        String saved = Files.readString(file);
        String payload = saved.substring(saved.indexOf('\n') + 1);
        rewrite(file, "{\"unexpected\":true," + payload.substring(1));
        assertThatThrownBy(() -> WorkspaceEvidenceCheckpoint.open(fixture.paths(), fixture.artifacts(),
                FaultInjector.NONE))
            .isInstanceOf(IOException.class);
        rewrite(file, payload.replace("\"formatVersion\":3", "\"formatVersion\":3.5"));
        assertThatThrownBy(() -> WorkspaceEvidenceCheckpoint.open(fixture.paths(), fixture.artifacts(),
                FaultInjector.NONE))
            .isInstanceOf(IOException.class);
        rewrite(file, payload.replace("\"verifiedKind\":null", "\"verifiedKind\":7"));
        assertThatThrownBy(() -> WorkspaceEvidenceCheckpoint.open(fixture.paths(), fixture.artifacts(),
                FaultInjector.NONE))
            .isInstanceOf(IOException.class);
    }

    @Test
    void exactChecksumDoesNotPermitMissingFactsOrTrailingDocuments() throws Exception {
        Fixture fixture = fixture();
        Path file = fixture.artifacts().resolve("workspace-evidence.checkpoint");
        String saved = Files.readString(file);
        String original = saved.substring(saved.indexOf('\n') + 1);
        for (String field : List.of("commandsTruncated", "observedFilesTruncated", "verifiedKind")) {
            ObjectNode damaged = (ObjectNode) CodeJson.object(original);
            assertThat(damaged.remove(field)).isNotNull();
            rewrite(file, damaged.toString());
            String invalid = Files.readString(file);
            assertThatThrownBy(() -> WorkspaceEvidenceCheckpoint.open(fixture.paths(), fixture.artifacts(), FaultInjector.NONE))
                .isInstanceOf(IOException.class);
            assertThat(Files.readString(file)).isEqualTo(invalid);
        }
        rewrite(file, original + " {}");
        assertThatThrownBy(() -> WorkspaceEvidenceCheckpoint.open(fixture.paths(), fixture.artifacts(), FaultInjector.NONE))
            .isInstanceOf(IOException.class);
        Files.writeString(file, saved);
        assertThat(WorkspaceEvidenceCheckpoint.open(fixture.paths(), fixture.artifacts(), FaultInjector.NONE)
            .openingText("source.txt")).contains("before");
    }

    @Test
    void alteredInitializationMarkerCannotAuthorizeCheckpointRecovery() throws Exception {
        Fixture fixture = fixture();
        Path marker = fixture.artifacts().resolve("workspace-evidence.initialized");
        Path checkpoint = fixture.artifacts().resolve("workspace-evidence.checkpoint");
        byte[] originalCheckpoint = Files.readAllBytes(checkpoint);
        Files.writeString(marker, "unrelated-workspace");
        Files.writeString(fixture.root().resolve("source.txt"), "changed");
        assertThatThrownBy(() -> WorkspaceEvidenceCheckpoint.open(fixture.paths(), fixture.artifacts(), FaultInjector.NONE))
            .isInstanceOf(IOException.class).hasMessageContaining("marker");
        assertThat(Files.readString(marker)).isEqualTo("unrelated-workspace");
        assertThat(Files.readAllBytes(checkpoint)).isEqualTo(originalCheckpoint);
        assertThat(Files.readString(fixture.root().resolve("source.txt"))).isEqualTo("changed");
    }

    @Test
    void checkpointCannotBeReboundToAnotherWorkspace() throws Exception {
        Fixture fixture = fixture();
        WorkspacePaths other = WorkspacePaths.open(Files.createDirectory(temporary.resolve("other")));
        assertThatThrownBy(() -> WorkspaceEvidenceCheckpoint.open(other, fixture.artifacts(), FaultInjector.NONE))
            .isInstanceOf(IOException.class)
            .hasMessageContaining("recapturing a baseline is forbidden");
    }


    @Test
    void oldFormatCannotRecaptureTheChangedWorkspace() throws Exception {
        Fixture fixture = fixture();
        Path file = fixture.artifacts().resolve("workspace-evidence.checkpoint");
        String saved = Files.readString(file);
        assertThat(saved).startsWith("compileflow-workspace-evidence-v2 ");
        String payload = saved.substring(saved.indexOf('\n') + 1);
        assertThat(payload).contains("\"formatVersion\":3");
        String oldPayload = payload.replace("\"formatVersion\":3", "\"formatVersion\":1");
        String oldCheckpoint = "compileflow-workspace-evidence-v1 "
                + CodeDigests.sha256(oldPayload.getBytes(StandardCharsets.UTF_8)) + "\n" + oldPayload;
        Files.writeString(file, oldCheckpoint);
        Files.writeString(fixture.root().resolve("source.txt"), "already changed");

        assertThatThrownBy(() -> WorkspaceEvidenceCheckpoint.open(fixture.paths(), fixture.artifacts(),
                FaultInjector.NONE)).isInstanceOf(IOException.class);
        assertThat(Files.readString(file)).isEqualTo(oldCheckpoint);
    }

    @Test
    void checkpointRejectsMissingAndMalformedMetadataWithAValidChecksum() throws Exception {
        Fixture fixture = fixture();
        Path file = fixture.artifacts().resolve("workspace-evidence.checkpoint");
        String saved = Files.readString(file);
        String original = saved.substring(saved.indexOf('\n') + 1);
        var payload = CodeJson.object(original);
        var baseline = (ObjectNode) payload.get("baselineTree");
        var metadata = (ObjectNode) baseline.get("fileMetadata");
        assertThat(metadata.has("source.txt")).isTrue();
        metadata.remove("source.txt");
        rewrite(file, payload.toString());
        assertThatThrownBy(() -> WorkspaceEvidenceCheckpoint.open(fixture.paths(), fixture.artifacts(),
                FaultInjector.NONE)).isInstanceOf(IOException.class);

        payload = CodeJson.object(original);
        baseline = (ObjectNode) payload.get("baselineTree");
        metadata = (ObjectNode) baseline.get("fileMetadata");
        ((ObjectNode) metadata.get("source.txt"))
                .put("posixPermissions", "rwx------invalid");
        rewrite(file, payload.toString());
        assertThatThrownBy(() -> WorkspaceEvidenceCheckpoint.open(fixture.paths(), fixture.artifacts(),
                FaultInjector.NONE)).isInstanceOf(IOException.class);
    }

    private Fixture fixture() throws Exception {
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts"));
        Files.writeString(root.resolve("source.txt"), "before");
        WorkspacePaths paths = WorkspacePaths.open(root);
        WorkspaceEvidenceCheckpoint.open(paths, artifacts, FaultInjector.NONE);
        return new Fixture(root, paths, artifacts);
    }

    private static void rewrite(Path file, String payload) throws Exception {
        Files.writeString(file,
                "compileflow-workspace-evidence-v2 " + CodeDigests.sha256(payload.getBytes(StandardCharsets.UTF_8)) + "\n" + payload);
    }

    private record Fixture(Path root, WorkspacePaths paths, Path artifacts) {}
}
