package io.github.ohyusu.longo.code.workspace;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WorkspaceIgnorePhysicalPathTest {
    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(ints = {0x0b, 0x0c, 0x0d, 0x85, 0x2028, 0x2029})
    void preservesNonLfCharactersWithinOneLiteralPattern(int character) throws Exception {
        String name = "prefix" + (char) character + "suffix.txt";
        Files.writeString(root.resolve(".gitignore"), name + "\n");
        Files.writeString(root.resolve(name), "ignored\n");
        Files.writeString(root.resolve("prefix"), "visible\n");

        WorkspaceIgnoreSnapshot view = WorkspaceIgnoreSnapshot.open(root, root);

        assertThat(view.ignores(root.resolve(name), false)).isTrue();
        assertThat(view.ignores(root.resolve("prefix"), false)).isFalse();
        assertThat(view.ignores(root.resolve("suffix.txt"), false)).isFalse();
        assertThat(view.facts()).containsEntry("coverage", "COMPLETE").containsEntry("rulesLoaded", 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"line*break.txt", "line?break.txt"})
    void wildcardsMatchLineFeedInsideAFileName(String pattern) throws Exception {
        Files.writeString(root.resolve(".gitignore"), pattern + "\n");
        Path file = root.resolve("line\nbreak.txt");
        Files.writeString(file, "ignored\n");

        WorkspaceIgnoreSnapshot view = WorkspaceIgnoreSnapshot.open(root, root);

        assertThat(view.ignores(file, false)).isTrue();
        assertThat(view.facts()).containsEntry("coverage", "COMPLETE");
    }

    @Test
    void retainsPhysicalLineEndingsAndAnUnterminatedFinalPattern() throws Exception {
        for (String ending : List.of("\n", "\r\n", "", "\r")) {
            Files.writeString(root.resolve(".gitignore"), "\ufeff*.log" + ending);
            WorkspaceIgnoreSnapshot view = WorkspaceIgnoreSnapshot.open(root, root);

            assertThat(view.ignores(root.resolve("output.log"), false)).as(ending).isTrue();
            assertThat(view.ignores(root.resolve("output.txt"), false)).as(ending).isFalse();
            assertThat(view.facts()).containsEntry("coverage", "COMPLETE").containsEntry("rulesLoaded", 1);
        }
    }

    @Test
    void searchHidesTheIgnoredOriginalPathAndKeepsTheUnrelatedPrefix() throws Exception {
        String ignored = "prefix\u2028suffix.txt";
        Files.writeString(root.resolve(".gitignore"), ignored + "\n");
        Files.writeString(root.resolve(ignored), "ignored\n");
        Files.writeString(root.resolve("prefix"), "visible\n");

        WorkspaceReferenceService.SearchResult result = WorkspaceReferenceService.open(root)
            .search(new WorkspaceReferenceService.SearchRequest("prefix",
                    Set.of(WorkspaceReferenceService.ReferenceKind.FILE), 10));

        assertThat(result.coverage()).isEqualTo(WorkspaceReferenceService.Coverage.COMPLETE);
        assertThat(result.candidates()).extracting(WorkspaceReferenceService.Candidate::path)
            .containsExactly("prefix");
    }
}
