package io.github.ohyusu.longo.code.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

class WorkspaceIgnoreSnapshotTest {
    @TempDir
    Path root;

    @Test
    void appliesRootNestedAnchoredNegatedAndDoubleStarRules() throws Exception {
        Files.writeString(root.resolve(".gitignore"),
                "\ufeff*.log\n/build/\n/anchored.txt\ndocs/**/draft?.md\n[ab].tmp\n\\#literal\n");
        Files.createDirectories(root.resolve("src"));
        Files.writeString(root.resolve("src/.gitignore"), "generated.java\n!keep.log\n");

        WorkspaceIgnoreSnapshot rootView = WorkspaceIgnoreSnapshot.open(root, root);
        WorkspaceIgnoreSnapshot sourceView = rootView.descend(root.resolve("src"));

        assertThat(rootView.ignores(root.resolve("other.log"), false)).isTrue();
        assertThat(rootView.ignores(root.resolve("build"), true)).isTrue();
        assertThat(rootView.ignores(root.resolve("anchored.txt"), false)).isTrue();
        assertThat(rootView.ignores(root.resolve("nested/anchored.txt"), false)).isFalse();
        assertThat(rootView.ignores(root.resolve("docs/draft1.md"), false)).isTrue();
        assertThat(rootView.ignores(root.resolve("docs/a/b/draft2.md"), false)).isTrue();
        assertThat(rootView.ignores(root.resolve("a.tmp"), false)).isTrue();
        assertThat(rootView.ignores(root.resolve("#literal"), false)).isTrue();
        assertThat(sourceView.ignores(root.resolve("src/generated.java"), false)).isTrue();
        assertThat(sourceView.ignores(root.resolve("src/drop.log"), false)).isTrue();
        assertThat(sourceView.ignores(root.resolve("src/keep.log"), false)).isFalse();
        assertThat(rootView.facts())
            .containsEntry("policy", "WORKSPACE_GITIGNORE_ONLY")
            .containsEntry("coverage", "COMPLETE")
            .containsEntry("filesLoaded", 2)
            .containsEntry("rulesLoaded", 8);
    }

    @Test
    void standaloneConsecutiveAsterisksMatchBasenamesAndRetainNegation() throws Exception {
        Path nested = Files.createDirectories(root.resolve("nested"));
        for (String pattern : List.of("*", "**", "***")) {
            Files.writeString(root.resolve(".gitignore"), pattern + "\n!keep.txt\n!nested/\n");
            WorkspaceIgnoreSnapshot view = WorkspaceIgnoreSnapshot.open(root, root);
            WorkspaceIgnoreSnapshot child = view.descend(nested);

            assertThat(view.ignores(root.resolve("drop.txt"), false)).as(pattern).isTrue();
            assertThat(view.ignores(root.resolve("keep.txt"), false)).as(pattern).isFalse();
            assertThat(view.ignores(nested, true)).as(pattern).isFalse();
            assertThat(child.ignores(nested.resolve("drop.txt"), false)).as(pattern).isTrue();
            assertThat(child.ignores(nested.resolve("keep.txt"), false)).as(pattern).isFalse();
            assertThat(view.facts()).containsEntry("coverage", "COMPLETE");
        }

        Files.writeString(root.resolve(".gitignore"), "**/\n");
        WorkspaceIgnoreSnapshot directories = WorkspaceIgnoreSnapshot.open(root, root);
        assertThat(directories.ignores(nested, true)).isTrue();
        assertThat(directories.ignores(root.resolve("visible.txt"), false)).isFalse();
    }

    @Test
    void explicitIgnoredRootDisablesWorkspaceIgnoreFilteringForThatSubtree() throws Exception {
        Files.writeString(root.resolve(".gitignore"), "generated-cache/\n");
        Path explicit = Files.createDirectories(root.resolve("generated-cache/nested"));
        Files.writeString(root.resolve("generated-cache/.gitignore"), "*.txt\n");

        WorkspaceIgnoreSnapshot view = WorkspaceIgnoreSnapshot.open(root, explicit);

        assertThat(view.ignores(explicit.resolve("secret.txt"), false)).isFalse();
        assertThat(view.facts())
            .containsEntry("coverage", "COMPLETE")
            .containsEntry("disabledForExplicitRoot", true)
            .containsEntry("filesLoaded", 1)
            .containsEntry("rulesLoaded", 1);
    }

    @Test
    void invalidUtf8IsFailOpenAndExplicitlyPartial() throws Exception {
        Files.write(root.resolve(".gitignore"), new byte[] {(byte) 0xc3, 0x28});

        WorkspaceIgnoreSnapshot view = WorkspaceIgnoreSnapshot.open(root, root);

        assertThat(view.ignores(root.resolve("anything.txt"), false)).isFalse();
        assertThat(view.facts())
            .containsEntry("coverage", "PARTIAL")
            .containsEntry("filesLoaded", 0)
            .satisfies(facts -> assertThat(reasons(facts)).containsExactly("IGNORE_FILE_INVALID_UTF8"));
    }

    @Test
    void oversizedIgnoreFileIsBoundedFailOpenAndReportsItsLimit() throws Exception {
        Files.write(root.resolve(".gitignore"), new byte[WorkspaceIgnoreSnapshot.MAX_FILE_BYTES + 1]);

        WorkspaceIgnoreSnapshot view = WorkspaceIgnoreSnapshot.open(root, root);

        assertThat(view.ignores(root.resolve("visible.txt"), false)).isFalse();
        assertThat(view.facts())
            .containsEntry("coverage", "PARTIAL")
            .containsEntry("filesLoaded", 0)
            .satisfies(facts -> {
                assertThat(reasons(facts)).containsExactly("IGNORE_FILE_OVERSIZED");
                assertThat(limits(facts).get("fileBytes")).isEqualTo(WorkspaceIgnoreSnapshot.MAX_FILE_BYTES);
            });
    }

    @Test
    void invalidFilesStillConsumeTheHardFileBudget() throws Exception {
        WorkspaceIgnoreSnapshot rootView = WorkspaceIgnoreSnapshot.open(root, root);
        for (int index = 0; index <= WorkspaceIgnoreSnapshot.MAX_FILES; index++) {
            Path directory = Files.createDirectory(root.resolve("d%03d".formatted(index)));
            Files.write(directory.resolve(".gitignore"), new byte[] {(byte) 0xc3, 0x28});
            rootView.descend(directory);
        }

        assertThat(rootView.facts())
            .containsEntry("coverage", "PARTIAL")
            .containsEntry("filesLoaded", 0)
            .satisfies(facts -> assertThat(reasons(facts))
                .containsExactly("IGNORE_FILE_INVALID_UTF8", "IGNORE_FILE_LIMIT"));
    }

    @Test
    void detectsLoadedFileAndObservedAbsenceRacesAtTheEndOfTheInvocation() throws Exception {
        Files.writeString(root.resolve(".gitignore"), "*.tmp\n");
        Path nested = Files.createDirectories(root.resolve("nested"));
        WorkspaceIgnoreSnapshot view = WorkspaceIgnoreSnapshot.open(root, root).descend(nested);

        Files.writeString(root.resolve(".gitignore"), "*.log\n");
        Files.writeString(nested.resolve(".gitignore"), "*.generated\n");

        assertThat(view.facts())
            .containsEntry("coverage", "PARTIAL")
            .satisfies(facts -> assertThat(reasons(facts)).containsExactly("IGNORE_FILE_CHANGED"));
    }

    @Test
    void symlinkedIgnoreFileIsNeverFollowed() throws Exception {
        Path outside = Files.createTempFile("compileflow-ignore-", ".txt");
        Files.writeString(outside, "*.txt\n");
        try {
            try {
                Files.createSymbolicLink(root.resolve(".gitignore"), outside);
            } catch (UnsupportedOperationException | IOException unavailable) {
                Assumptions.abort("Symbolic links are unavailable");
            }
            WorkspaceIgnoreSnapshot view = WorkspaceIgnoreSnapshot.open(root, root);

            assertThat(view.ignores(root.resolve("visible.txt"), false)).isFalse();
            assertThat(view.facts())
                .containsEntry("coverage", "PARTIAL")
                .satisfies(facts -> assertThat(reasons(facts)).containsExactly("IGNORE_FILE_UNSAFE"));
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> reasons(Map<String, Object> facts) {
        return (List<String>) facts.get("reasons");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> limits(Map<String, Object> facts) {
        return (Map<String, Object>) facts.get("limits");
    }
}
