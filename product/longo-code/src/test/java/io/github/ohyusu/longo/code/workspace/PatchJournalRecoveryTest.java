package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactKind;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactProvenance;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.FileArtifactStore;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PatchJournalRecoveryTest {
    @TempDir
    Path temporary;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoversStagingAndDirectoryMarkersWithoutReplayingThePatch(boolean replacedStaging) throws Exception {
        String prefix = ".longo-patch-";
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        Path nested = Files.createDirectory(root.resolve("nested"));
        Path delivered = Files.writeString(nested.resolve("new.txt"), "delivered\n");
        String id = "a".repeat(32);
        String markerPath = "nested/" + prefix + id + "-directory.marker";
        String markerContent = "longo-patch-directory\n" + id + "\nnested\n";
        Path marker = Files.writeString(root.resolve(markerPath), markerContent);
        Path staged = Files.writeString(root.resolve(prefix + "fixture.tmp"), "delivered\n");
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts"));
        Path journalDirectory = Files.createDirectory(artifacts.resolve("patch-journal"));
        Path original = journalDirectory.resolve(id + ".json");
        Files.writeString(original, """
                {
                  "schemaVersion": 1,
                  "kind": "IMMEDIATE",
                  "id": "%s",
                  "state": "FILE_COMMITTED",
                  "lastKnownStep": "FILE_1_COMMITTED",
                  "createdAt": "2026-08-01T00:00:00Z",
                  "files": [{
                    "path": "nested/new.txt",
                    "stagedPath": "%s",
                    "oldSha256": "absent",
                    "newSha256": "%s",
                    "backup": null,
                    "oldPermissions": [],
                    "newPermissions": [],
                    "committed": true
                  }],
                  "directories": [{
                    "path": "nested",
                    "markerPath": "%s",
                    "markerSha256": "%s",
                    "committed": true
                  }],
                  "reason": ""
                }
                """.formatted(id, staged.getFileName(), CodeDigests.sha256(delivered), markerPath,
                        CodeDigests.sha256(markerContent.getBytes(StandardCharsets.UTF_8))));
        FileArtifactStore store = new FileArtifactStore(artifacts, Clock.systemUTC(), Duration.ofHours(1));
        PatchJournal journal = new PatchJournal(WorkspacePaths.open(root), store, artifacts, FaultInjector.NONE);

        if (replacedStaging) {
            Files.writeString(staged, "unrelated bytes");
        }
        List<PatchJournal.RecoveryReport> reports = journal.recover();

        assertThat(reports).singleElement().satisfies(report -> {
            assertThat(report.state()).isEqualTo("COMPLETED");
            assertThat(report.affectedFiles()).containsExactly("nested/new.txt");
        });
        assertThat(delivered).hasContent("delivered\n");
        if (replacedStaging) {
            assertThat(staged).hasContent("unrelated bytes");
        } else {
            assertThat(staged).doesNotExist();
        }
        assertThat(marker).doesNotExist();
        assertThat(CodeJson.object(Files.readString(original)).get("state").stringValue()).isEqualTo("COMPLETED");
        assertThat(journal.recover()).isEmpty();
    }

    @org.junit.jupiter.api.Test
    void neverRestoresADeletionBeyondThePossibleCommitPrefix() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path original = Files.writeString(workspace.resolve("first.txt"), "original");
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts"));
        var store = new FileArtifactStore(artifacts, Clock.systemUTC(), Duration.ofHours(1));
        var journal = new PatchJournal(WorkspacePaths.open(workspace), store, artifacts, FaultInjector.NONE);
        String id = "e".repeat(32);
        String hash = CodeDigests.sha256(original);
        var backup = store.put(ArtifactKind.PATCH_BACKUP,
                new ArtifactProvenance("apply_patch.backup", "run", "turn", "call", id, hash),
                Files.readAllBytes(original));
        var ref = Map.of("id", backup.id(), "kind", backup.kind().name(), "sizeBytes", backup.sizeBytes(),
                "digest", backup.digest(), "createdAt", backup.createdAt().toString());
        var records = java.util.stream.Stream.of("first.txt", "second.txt").map(path -> Map.of(
                "path", path, "oldSha256", hash, "newSha256", "absent", "backup", ref, "oldPermissions", List.of(),
                "newPermissions", List.of(), "committed", false)).toList();
        String payload = CodeJson.write(Map.of("schemaVersion", 1, "kind", "IMMEDIATE", "id", id,
                "state", "STAGING_READY", "lastKnownStep", "STAGING_READY", "createdAt", "2026-08-01T00:00:00Z",
                "files", records, "directories", List.of(), "reason", ""));
        Files.writeString(artifacts.resolve("patch-journal").resolve(id + ".json"),
                payload.replace("\"oldSha256\":", "\"stagedPath\":null,\"oldSha256\":"));
        assertThat(journal.recover()).singleElement().satisfies(report -> {
            assertThat(report.state()).isEqualTo("UNKNOWN");
            assertThat(report.reason()).contains("commit prefix");
        });
        assertThat(original).hasContent("original");
        assertThat(workspace.resolve("second.txt")).doesNotExist();
    }

    @ParameterizedTest
    @CsvSource({"PATCH_BACKUP, original, ROLLED_BACK", "PATCH_BACKUP, unrelated, UNKNOWN",
            "COMMAND_OUTPUT, original, UNKNOWN"})
    void restoresOnlyAMatchingPatchBackup(ArtifactKind kind, String backupContent, String expectedState)
            throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path changed = Files.writeString(workspace.resolve("changed.txt"), "delivered");
        Path artifacts = Files.createDirectory(temporary.resolve("artifacts"));
        FileArtifactStore store = new FileArtifactStore(artifacts, Clock.systemUTC(), Duration.ofHours(1));
        PatchJournal journal = new PatchJournal(WorkspacePaths.open(workspace), store, artifacts, FaultInjector.NONE);
        String id = "b".repeat(32);
        byte[] backupBytes = backupContent.getBytes(StandardCharsets.UTF_8);
        var backup = store.put(kind, new ArtifactProvenance("apply_patch.backup", "run", "turn", "call", id,
                CodeDigests.sha256(backupBytes)), backupBytes);
        String backupJson = CodeJson.write(Map.of("id", backup.id(), "kind", backup.kind().name(),
                "sizeBytes", backup.sizeBytes(), "digest", backup.digest(), "createdAt", backup.createdAt().toString()));
        String originalHash = CodeDigests.sha256("original".getBytes(StandardCharsets.UTF_8));
        String changedHash = CodeDigests.sha256(changed);
        Path record = artifacts.resolve("patch-journal").resolve(id + ".json");
        String retained = """
                {
                  "schemaVersion": 1, "kind": "IMMEDIATE", "id": "%s", "state": "FILE_COMMITTED",
                  "lastKnownStep": "FILE_1_COMMITTED", "createdAt": "2026-08-01T00:00:00Z",
                  "files": [
                    {"path":"changed.txt","stagedPath":".longo-patch-one.tmp","oldSha256":"%s","newSha256":"%s",
                     "backup":%s,"oldPermissions":[],"newPermissions":[],"committed":true},
                    {"path":"next.txt","stagedPath":".longo-patch-two.tmp","oldSha256":"absent","newSha256":"%s",
                     "backup":null,"oldPermissions":[],"newPermissions":[],"committed":false}
                  ],
                  "directories":[], "reason":""
                }
                """.formatted(id, originalHash, changedHash, backupJson, changedHash);
        Files.writeString(record, retained);

        assertThat(journal.recover()).singleElement().satisfies(report -> {
            assertThat(report.state()).isEqualTo(expectedState);
            if (expectedState.equals("UNKNOWN")) {
                assertThat(report.lastKnownStep()).isEqualTo("JOURNAL_INVALID");
            }
        });
        assertThat(workspace.resolve("next.txt")).doesNotExist();
        if (expectedState.equals("UNKNOWN")) {
            assertThat(changed).hasContent("delivered");
            assertThat(Files.readString(record)).isEqualTo(retained);
        } else {
            assertThat(changed).hasContent("original");
        }
    }

    @org.junit.jupiter.api.Test
    void reservesThePrivateNamespaceAtBothFileEntryPoints() throws Exception {
        String prefix = ".longo-";
        Path root = Files.createDirectory(temporary.resolve("workspace"));
        WorkspacePaths paths = WorkspacePaths.open(root);
        String privatePath = prefix + "bind-proof-" + "a".repeat(32) + ".in";

        assertThatThrownBy(() -> paths.resolve(privatePath)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PreparedFilePatch.Change(privatePath, PreparedFilePatch.Image.absent(),
                PreparedFilePatch.Image.regular(new byte[] { 1 }, Set.of(PosixFilePermission.OWNER_READ))))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
