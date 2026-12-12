package io.github.ohyusu.longo.producthost.evidence;

import java.nio.charset.StandardCharsets;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductDeliveryRecoveryStoreTest {
    @TempDir
    Path root;

    @Test
    void roundTripsAcrossInstancesAndRetiresStateAtomically() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path stateRoot = Files.createDirectory(root.resolve("state"));
        ownerOnly(stateRoot);
        SessionId sessionId = SessionId.of("delivery-session");
        String original = "final class Main { int value = 1; }\n";
        String originalDigest = CodeDigests.sha256(original.getBytes(StandardCharsets.UTF_8));
        CodeDeliveryRecoveryState state = new CodeDeliveryRecoveryState(Map.of("src/Main.java", originalDigest),
                Map.of("src/Main.java", "2".repeat(64)), Map.of("src/Main.java", original), "3".repeat(64));

        ProductDeliveryRecoveryStore first = new ProductDeliveryRecoveryStore(stateRoot, workspace);
        first.write(sessionId, state);

        ProductDeliveryRecoveryStore restarted = new ProductDeliveryRecoveryStore(stateRoot, workspace);
        assertThat(restarted.read(sessionId)).contains(state);
        assertThat(restarted.clear(sessionId)).isTrue();
        assertThat(restarted.clear(sessionId)).isFalse();
        assertThat(new ProductDeliveryRecoveryStore(stateRoot, workspace).read(sessionId)).isEmpty();
        try (var paths = Files.walk(stateRoot.resolve("delivery-recovery-v1"))) {
            assertThat(paths
                .filter(Files::isRegularFile)
                .map(path -> path.getFileName().toString())
                .filter(name -> name.endsWith(".json")))
                .isEmpty();
        }
    }

    @Test
    void keepsExactSessionRecoveryIndependentAcrossWritesRestartsAndClears() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-exact-identities"));
        Path stateRoot = Files.createDirectory(root.resolve("state-exact-identities"));
        ownerOnly(stateRoot);
        var sessions = java.util.List.of(
                SessionId.of("delivery-?"),
                SessionId.of("delivery-\uD800"),
                SessionId.of("delivery-\uD801"),
                SessionId.of("delivery-\uDC00"),
                SessionId.of("delivery-\u4f1a\u8bdd-\uD83D\uDE80"));
        Map<SessionId, CodeDeliveryRecoveryState> expected = new java.util.LinkedHashMap<>();
        ProductDeliveryRecoveryStore writer = new ProductDeliveryRecoveryStore(stateRoot, workspace);

        for (int index = 0; index < sessions.size(); index++) {
            SessionId session = sessions.get(index);
            CodeDeliveryRecoveryState state = new CodeDeliveryRecoveryState(
                    Map.of("Main.java", "1".repeat(64)), Map.of("Main.java", "2".repeat(64)),
                    Integer.toHexString(index + 3).repeat(64));
            writer.write(session, state);
            expected.put(session, state);
            ProductDeliveryRecoveryStore restarted = new ProductDeliveryRecoveryStore(stateRoot, workspace);
            expected.forEach((id, retained) -> assertThat(restarted.read(id)).contains(retained));
        }

        for (SessionId session : sessions) {
            ProductDeliveryRecoveryStore restarted = new ProductDeliveryRecoveryStore(stateRoot, workspace);
            assertThat(restarted.clear(session)).isTrue();
            assertThat(restarted.clear(session)).isFalse();
            expected.remove(session);
            ProductDeliveryRecoveryStore afterClear = new ProductDeliveryRecoveryStore(stateRoot, workspace);
            assertThat(afterClear.read(session)).isEmpty();
            expected.forEach((id, retained) -> assertThat(afterClear.read(id)).contains(retained));
        }
    }

    @Test
    void transfersOnlyTheExactSourceAndPreservesAnIndependentReplacementIdentity() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-exact-transfer"));
        Path stateRoot = Files.createDirectory(root.resolve("state-exact-transfer"));
        ownerOnly(stateRoot);
        SessionId source = SessionId.of("delivery-\uD800");
        SessionId target = SessionId.of("delivery-\uD801");
        SessionId independent = SessionId.of("delivery-?");
        CodeDeliveryRecoveryState original = new CodeDeliveryRecoveryState(
                Map.of("Main.java", "1".repeat(64)), Map.of("Main.java", "2".repeat(64)), "3".repeat(64));
        CodeDeliveryRecoveryState other = new CodeDeliveryRecoveryState(
                original.originalFiles(), original.expectedFiles(), "4".repeat(64));
        CodeDeliveryRecoveryState newer = new CodeDeliveryRecoveryState(
                original.originalFiles(), original.expectedFiles(), "5".repeat(64));
        ProductDeliveryRecoveryStore store = new ProductDeliveryRecoveryStore(stateRoot, workspace);
        store.write(independent, other);
        store.write(source, original);

        assertThat(store.transfer(source, target)).contains(original);
        ProductDeliveryRecoveryStore restarted = new ProductDeliveryRecoveryStore(stateRoot, workspace);
        assertThat(restarted.read(source)).isEmpty();
        assertThat(restarted.read(target)).contains(original);
        assertThat(restarted.read(independent)).contains(other);
        assertThat(restarted.transfer(source, target)).contains(original);

        restarted.write(source, original);
        restarted.write(target, newer);
        assertThat(restarted.transfer(source, target)).contains(newer);
        ProductDeliveryRecoveryStore afterReplay = new ProductDeliveryRecoveryStore(stateRoot, workspace);
        assertThat(afterReplay.read(source)).isEmpty();
        assertThat(afterReplay.read(target)).contains(newer);
        assertThat(afterReplay.read(independent)).contains(other);
        assertThat(afterReplay.clear(target)).isTrue();
        assertThat(new ProductDeliveryRecoveryStore(stateRoot, workspace).read(independent)).contains(other);
    }

    @Test
    void conditionalRetirementPreservesATransferredReplacement() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-conditional"));
        Path stateRoot = Files.createDirectory(root.resolve("state-conditional"));
        ownerOnly(stateRoot);
        SessionId sessionId = SessionId.of("delivery-conditional-session");
        SessionId source = SessionId.of("delivery-conditional-source");
        CodeDeliveryRecoveryState original = new CodeDeliveryRecoveryState(Map.of("Main.java", "1".repeat(64)),
                Map.of("Main.java", "2".repeat(64)), "3".repeat(64));
        CodeDeliveryRecoveryState replacement = new CodeDeliveryRecoveryState(original.originalFiles(),
                original.expectedFiles(), "4".repeat(64));
        ProductDeliveryRecoveryStore store = new ProductDeliveryRecoveryStore(stateRoot, workspace);
        store.write(sessionId, original);
        CodeDeliveryRecoveryState observed = store.read(sessionId).orElseThrow();
        assertThat(store.clear(sessionId)).isTrue();
        store.write(source, replacement);
        assertThat(store.transfer(source, sessionId)).contains(replacement);
        Path stateFile;
        try (var paths = Files.walk(stateRoot.resolve("delivery-recovery-v1"))) {
            stateFile = paths.filter(path -> path.getFileName().toString().endsWith(".json")).findFirst().orElseThrow();
        }
        byte[] retained = Files.readAllBytes(stateFile);

        assertThat(store.clearIfMatches(sessionId, observed)).isFalse();
        assertThat(Files.readAllBytes(stateFile)).isEqualTo(retained);
        assertThat(new ProductDeliveryRecoveryStore(stateRoot, workspace).read(sessionId)).contains(replacement);
        assertThat(store.clearIfMatches(sessionId, replacement)).isTrue();
        assertThat(store.clearIfMatches(sessionId, replacement)).isFalse();
        assertThat(new ProductDeliveryRecoveryStore(stateRoot, workspace).read(sessionId)).isEmpty();
    }

    @Test
    void roundTripsSourceTextLargerThanAUiFragmentAcrossInstances() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-large-source"));
        Path stateRoot = Files.createDirectory(root.resolve("state-large-source"));
        ownerOnly(stateRoot);
        SessionId sessionId = SessionId.of("delivery-large-source-session");
        String original = "final class LargeSource {\n    // " + "source".repeat(9_000) + "\n}\n";
        String originalDigest = CodeDigests.sha256(original.getBytes(StandardCharsets.UTF_8));
        CodeDeliveryRecoveryState state = new CodeDeliveryRecoveryState(Map.of("src/LargeSource.java", originalDigest),
                Map.of("src/LargeSource.java", "2".repeat(64)), Map.of("src/LargeSource.java", original), "3"
                    .repeat(64));

        ProductDeliveryRecoveryStore writer = new ProductDeliveryRecoveryStore(stateRoot, workspace);
        writer.write(sessionId, state);

        assertThat(original).hasSizeGreaterThan(4_096);
        assertThat(new ProductDeliveryRecoveryStore(stateRoot, workspace).read(sessionId)).contains(state);
    }

    @Test
    void admittedTextSurvivesUnicodeAndJsonEscapingAcrossRestarts() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-utf8"));
        Path dir = Files.createDirectory(root.resolve("state-utf8"));
        ownerOnly(dir);
        SessionId id = SessionId.of("unicode");
        for (String text : java.util.List.of("中".repeat(1_390_000), "\t".repeat(4_194_304))) {
            var state = new CodeDeliveryRecoveryState(Map.of("file", CodeDigests.sha256(text)),
                    Map.of("file", "absent"), Map.of("file", text), "f".repeat(64));
            new ProductDeliveryRecoveryStore(dir, workspace).write(id, state);
            assertThat(new ProductDeliveryRecoveryStore(dir, workspace).read(id)).contains(state);
        }
    }

    @Test
    void eachLongPathIsStoredOnceEvenAtFullFileCapacity() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-long-paths"));
        Path dir = Files.createDirectory(root.resolve("state-long-paths"));
        ownerOnly(dir);
        SessionId id = SessionId.of("long-paths");
        String prefix = ("a".repeat(254) + "/").repeat(8);
        var originals = new java.util.LinkedHashMap<String, String>();
        var expected = new java.util.LinkedHashMap<String, String>();
        var modes = new java.util.LinkedHashMap<String, String>();
        for (int i = 0; i < CodeDeliveryRecoveryState.MAX_FILES; i++) {
            String path = prefix + "file-" + i + ".txt";
            originals.put(path, "a".repeat(64));
            expected.put(path, "b".repeat(64));
            modes.put(path, "rw-------");
        }
        var state = new CodeDeliveryRecoveryState(originals, expected, Map.of(), "c".repeat(64), modes, modes);
        new ProductDeliveryRecoveryStore(dir, workspace).write(id, state);
        assertThat(new ProductDeliveryRecoveryStore(dir, workspace).read(id)).contains(state);
        try (var files = Files.walk(dir)) {
            Path stored = files.filter(file -> file.toString().endsWith(".json")).findFirst().orElseThrow();
            assertThat(Files.size(stored)).isLessThan(10L * 1024 * 1024);
        }
    }

    @Test
    void transfersEvidenceToRecoverySessionIdempotently() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-transfer"));
        Path stateRoot = Files.createDirectory(root.resolve("state-transfer"));
        ownerOnly(stateRoot);
        SessionId source = SessionId.of("delivery-transfer-source");
        SessionId target = SessionId.of("delivery-transfer-target");
        CodeDeliveryRecoveryState state = new CodeDeliveryRecoveryState(Map.of("src/Interrupted.java", "1".repeat(64)),
                Map.of("src/Interrupted.java", "2".repeat(64)), "3".repeat(64));
        ProductDeliveryRecoveryStore store = new ProductDeliveryRecoveryStore(stateRoot, workspace);
        store.write(source, state);

        assertThat(store.transfer(source, target)).contains(state);
        assertThat(store.read(source)).isEmpty();
        assertThat(store.read(target)).contains(state);
        assertThat(store.transfer(source, target)).contains(state);

        CodeDeliveryRecoveryState newer = new CodeDeliveryRecoveryState(Map.of("src/Interrupted.java", "1".repeat(64)),
                Map.of("src/Interrupted.java", "4".repeat(64)), "5".repeat(64));
        store.write(source, state);
        store.write(target, newer);
        assertThat(store.transfer(source, target)).contains(newer);
        assertThat(store.read(source)).isEmpty();
        assertThat(store.read(target)).contains(newer);
    }

    @Test
    void refusesRepositoryControlledState() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-controlled"));

        assertThatThrownBy(() -> new ProductDeliveryRecoveryStore(workspace.resolve(".compileflow"), workspace))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("outside the workspace");
        assertThat(workspace.resolve(".compileflow")).doesNotExist();
    }

    @Test
    void failsClosedOnMalformedOrLocallyReadableEvidence() throws Exception {
        Assumptions.assumeTrue(root.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path workspace = Files.createDirectory(root.resolve("workspace-corrupt"));
        Path stateRoot = Files.createDirectory(root.resolve("state-corrupt"));
        ownerOnly(stateRoot);
        SessionId sessionId = SessionId.of("corrupt-session");
        ProductDeliveryRecoveryStore store = new ProductDeliveryRecoveryStore(stateRoot, workspace);
        store.write(sessionId,
                new CodeDeliveryRecoveryState(Map.of("Main.java", "4".repeat(64)), Map.of("Main.java", "5".repeat(64)),
                        "6".repeat(64)));
        Path stateFile;
        try (var paths = Files.walk(stateRoot.resolve("delivery-recovery-v1"))) {
            stateFile = paths
                .filter(Files::isRegularFile)
                .filter(path -> path.getFileName().toString().endsWith(".json"))
                .findFirst()
                .orElseThrow();
        }

        Files.setPosixFilePermissions(stateFile, PosixFilePermissions.fromString("rw-r-----"));
        assertThatThrownBy(() -> store.read(sessionId))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("owner-only");

        Files.setPosixFilePermissions(stateFile, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        Files.writeString(stateFile, "{}\n");
        assertThatThrownBy(() -> store.read(sessionId))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("failed schema or ownership binding");
    }

    private static void ownerOnly(Path directory) throws Exception {
        if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        }
    }
}
