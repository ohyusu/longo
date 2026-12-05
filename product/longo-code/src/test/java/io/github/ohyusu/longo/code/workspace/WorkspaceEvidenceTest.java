package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.code.evidence.CodeDigests;
import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.code.execution.FaultInjector;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WorkspaceEvidenceTest {
    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFileMissingFromOneIncompleteInventoryIsNotReportedAsCreatedOrDeleted(boolean initiallyOversized)
            throws Exception {
        Path source = Files.writeString(root.resolve("Z.java"), "class Z {}\n");
        try (var cache = new java.io.RandomAccessFile(root.resolve("000-cache.bin").toFile(), "rw")) {
            long oversized = 257L * 1024 * 1024;
            cache.setLength(initiallyOversized ? oversized : 0);
            try (CodeWorkspace workspace = CodeWorkspace.open(root)) {
                cache.setLength(initiallyOversized ? 0 : oversized);
                var snapshot = workspace.productSnapshot();
                assertThat(snapshot.currentTree().complete()).isEqualTo(initiallyOversized);
                assertThat(snapshot.changedFilesTruncated()).isTrue();
                assertThat(snapshot.changedFiles()).doesNotContainKey("Z.java");
                assertThat(Files.readString(source)).isEqualTo("class Z {}\n");
            }
        }
    }

    @Test
    void authoritativeTreeExcludesWorkspaceIgnoredBuildOutputs() throws Exception {
        Files.writeString(root.resolve(".gitignore"), "generated-cache/\n");
        Files.writeString(root.resolve("source.txt"), "source\n");
        Path cache = Files.createDirectories(root.resolve("generated-cache"));
        try (SeekableByteChannel output =
                Files.newByteChannel(cache.resolve("large.bin"), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            output.position(257L * 1_024 * 1_024 - 1);
            output.write(ByteBuffer.wrap(new byte[] {0}));
        }

        WorkspaceEvidence.TreeSnapshot snapshot =
                WorkspaceEvidence.captureTree(WorkspacePaths.open(root), null, FaultInjector.NONE);

        assertThat(snapshot.complete()).isTrue();
        assertThat(snapshot.fileDigests()).containsKeys(".gitignore", "source.txt");
        assertThat(snapshot.fileDigests()).doesNotContainKey("generated-cache/large.bin");
    }

    @Test
    void authoritativeTreeDoesNotHideRepositoryFilesByConventionalBuildDirectoryName() throws Exception {
        Path trackedByProductTruth = Files.createDirectories(root.resolve("target/schema"));
        Files.writeString(trackedByProductTruth.resolve("contract.json"), "{\"version\":1}\n");
        Path source = Files.createDirectories(root.resolve("build/source"));
        Files.writeString(source.resolve("GeneratedApi.java"), "final class GeneratedApi {}\n");
        Path vendored = Files.createDirectories(root.resolve("node_modules/vendor"));
        Files.writeString(vendored.resolve("index.js"), "export const retained = true;\n");
        Path ideOwned = Files.createDirectories(root.resolve(".idea/codeStyles"));
        Files.writeString(ideOwned.resolve("Project.xml"), "<component />\n");
        git("init");
        git("add", "target/schema/contract.json", "build/source/GeneratedApi.java", "node_modules/vendor/index.js",
                ".idea/codeStyles/Project.xml");

        WorkspaceEvidence.TreeSnapshot snapshot =
                WorkspaceEvidence.captureTree(WorkspacePaths.open(root), null, FaultInjector.NONE);

        assertThat(snapshot.complete()).isTrue();
        assertThat(snapshot.fileDigests())
            .containsKeys("target/schema/contract.json", "build/source/GeneratedApi.java",
                    "node_modules/vendor/index.js", ".idea/codeStyles/Project.xml");
    }

    @Test
    void explicitlyPatchedFileRemainsAuthoritativeInsideAnOtherwiseSkippedBuildDirectory() throws Exception {
        WorkspacePaths paths = WorkspacePaths.open(root);
        WorkspaceEvidence evidence = WorkspaceEvidence.capture(paths, null, FaultInjector.NONE);
        Path generatedSource = Files.createDirectories(root.resolve("target/generated"));
        Path file = generatedSource.resolve("Contract.java");
        Files.writeString(file, "final class Contract {}\n");
        evidence.changed("target/generated/Contract.java",
                CodeDigests.sha256(Files.readAllBytes(file)));

        WorkspaceEvidence.ProductSnapshot snapshot = evidence.productSnapshot(paths);

        assertThat(snapshot.currentTree().complete()).isTrue();
        assertThat(snapshot.changedFiles()).containsKey("target/generated/Contract.java");
    }

    @Test
    void authoritativeTreeStillExcludesBuildOutputsWhenTheRepositoryIgnoresThem() throws Exception {
        Files.writeString(root.resolve(".gitignore"), "target/\nbuild/\nnode_modules/\n.idea/\n");
        Files.createDirectories(root.resolve("target/classes"));
        Files.writeString(root.resolve("target/classes/App.class"), "generated\n");
        Files.createDirectories(root.resolve("build/reports"));
        Files.writeString(root.resolve("build/reports/tests.xml"), "generated\n");
        Files.createDirectories(root.resolve("node_modules/package"));
        Files.writeString(root.resolve("node_modules/package/index.js"), "generated\n");
        Files.createDirectories(root.resolve(".idea"));
        Files.writeString(root.resolve(".idea/workspace.xml"), "generated\n");

        WorkspaceEvidence.TreeSnapshot snapshot =
                WorkspaceEvidence.captureTree(WorkspacePaths.open(root), null, FaultInjector.NONE);

        assertThat(snapshot.complete()).isTrue();
        assertThat(snapshot.fileDigests()).containsOnlyKeys(".gitignore");
    }

    @Test
    void marksGitEvidenceUnavailableWhenTheRepositoryConfiguresExecutableFilters() throws Exception {
        git("init", "--quiet");
        git("config", "filter.hostile.process", "run-hostile-filter");

        WorkspaceEvidence evidence = WorkspaceEvidence.capture(WorkspacePaths.open(root), null, FaultInjector.NONE);

        assertThat(evidence.baselineJson())
            .contains("\"dirtyKnown\":false")
            .contains("repository Git filters are not supported by automatic evidence capture");
    }

    @Test
    void failedParentRepositoryDiscoveryPreservesTrackedFilesAndUnknownGitState() throws Exception {
        Path module = Files.createDirectories(root.resolve("module"));
        Path tracked = Files.createDirectories(module.resolve("target/schema")).resolve("contract.json");
        Files.writeString(tracked, "{\"version\":1}\n");
        Files.writeString(module.resolve(".gitignore"), "target/\n");
        git("init", "--quiet");
        git("add", "-f", "module/target/schema/contract.json", "module/.gitignore");
        Files.writeString(root.resolve(".git/config"), "[invalid\n");

        WorkspacePaths paths = WorkspacePaths.open(module);
        WorkspaceEvidence evidence = WorkspaceEvidence.capture(paths, null, FaultInjector.NONE);

        assertThat(evidence.baselineJson())
            .contains("\"dirtyKnown\":false")
            .contains("repository discovery unavailable");
        WorkspaceEvidence.ProductSnapshot before = evidence.productSnapshot(paths);
        assertThat(before.currentTree().complete()).isTrue();
        assertThat(before.currentTree().fileDigests()).containsKey("target/schema/contract.json");
        assertThat(before.changedFiles()).isEmpty();

        Files.writeString(tracked, "{\"version\":2}\n");

        WorkspaceEvidence.ProductSnapshot after = evidence.productSnapshot(paths);
        assertThat(after.currentTree().complete()).isTrue();
        assertThat(after.changedFiles())
            .containsEntry("target/schema/contract.json", CodeDigests.sha256(Files.readAllBytes(tracked)));
    }

    private void git(String... arguments) throws Exception {
        String[] full = new String[arguments.length + 3];
        full[0] = "git";
        full[1] = "-C";
        full[2] = root.toString();
        System.arraycopy(arguments, 0, full, 3, arguments.length);
        Process process = new ProcessBuilder(full).start();
        assertThat(process.waitFor()).isZero();
    }
}
