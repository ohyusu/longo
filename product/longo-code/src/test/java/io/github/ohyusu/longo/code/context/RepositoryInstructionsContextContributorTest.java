package io.github.ohyusu.longo.code.context;

import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.code.workspace.WorkspacePaths;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.assertThat;

class RepositoryInstructionsContextContributorTest {
    @TempDir
    Path root;

    @Test
    void boundsEnumerationBeforeMaterializingOrSortingAHugeDirectory() {
        AtomicInteger enumerated = new AtomicInteger();
        Iterable<Path> enormousDirectory =
                () -> new Iterator<>() {
            @Override
            public boolean hasNext() {
                return true;
            }

            @Override
            public Path next() {
                int index = enumerated.incrementAndGet();
                assertThat(index).as("only the bounded sample plus overflow witness may be read").isLessThanOrEqualTo(4);
                return Path.of("file-" + index);
            }
        };

        assertThat(RepositoryInstructionsContextContributor.boundedEntries(enormousDirectory, 3)).hasSize(4);
        assertThat(enumerated.get()).isEqualTo(4);
    }

    @Test
    void traversalLimitIsPartialAndDoesNotDiscardAlreadyBufferedRootGuidance() throws Exception {
        Files.writeString(root.resolve("AGENTS.md"), "root-guidance\n");
        Path large = Files.createDirectory(root.resolve("000-large"));
        for (int index = 0; index < 8; index++) {
            Files.writeString(large.resolve("file-" + index), "");
        }

        RepositoryInstructionsContextContributor source = RepositoryInstructionsContextContributor.capture(WorkspacePaths.open(
                        root), root.resolve(".longo-artifacts"), 4);
        List<ContextItem> items = load(source);

        assertThat(items.get(0).metadata()).containsEntry("snapshot.complete", "false");
        assertThat(items.get(0).content()).contains("TRAVERSAL_ENTRY_LIMIT=1").doesNotContain("do not search for them");
        assertThat(items)
            .filteredOn(item -> item.metadata().containsKey("path"))
            .extracting(item -> item.metadata().get("path"))
            .containsExactly("AGENTS.md");
    }

    @Test
    void exhaustedEnumerationBudgetStillDistinguishesAnEmptyDirectory() {
        assertThat(RepositoryInstructionsContextContributor.boundedEntries(List.of(), 0)).isEmpty();
        assertThat(RepositoryInstructionsContextContributor.boundedEntries(List.of(Path.of("remaining")), 0))
            .containsExactly(Path.of("remaining"));
    }

    @Test
    void suppliesAConciseAuthoritativeManifestWhenNoInstructionFilesExist() throws Exception {
        Files.createDirectories(root.resolve("src/deep"));
        Files.writeString(root.resolve("src/deep/App.java"), "class App {}\n");

        try (CodeWorkspace workspace = CodeWorkspace.open(root)) {
            List<ContextItem> items =
                    load((RepositoryInstructionsContextContributor) workspace.repositoryInstructionsContextSource());

            assertThat(items)
                .singleElement()
                .satisfies(manifest -> {
                    assertThat(manifest.metadata())
                        .containsEntry("snapshot.complete", "true")
                        .containsEntry("files.discovered", "0")
                        .containsEntry("files.catalogued", "0");
                    assertThat(manifest.content()).contains("complete=true; discoveredFiles=0").contains(
                            "do not search for them");
                });
        }
    }

    @Test
    void injectsOnlyRootInstructionsInitiallyAndScopesNestedInstructionsToTouchedPaths() throws Exception {
        Files.writeString(root.resolve("AGENTS.md"), "root-guidance\n");
        Files.createDirectories(root.resolve("src/deep"));
        Files.createDirectories(root.resolve("lib"));
        Files.writeString(root.resolve("src/AGENTS.md"), "source-guidance\n");
        Files.writeString(root.resolve("src/deep/AGENTS.md"), "deep-guidance\n");
        Files.writeString(root.resolve("lib/AGENTS.md"), "library-guidance\n");

        try (CodeWorkspace workspace = CodeWorkspace.open(root)) {
            RepositoryInstructionsContextContributor source =
                    (RepositoryInstructionsContextContributor) workspace.repositoryInstructionsContextSource();
            List<ContextItem> items = load(source);
            List<ContextItem> files = items
                .stream()
                .filter(item -> item.metadata().containsKey("path"))
                .toList();

            assertThat(source.identity().id()).isEqualTo("repository-instructions");
            assertThat(source.identity().revision()).matches("2-[0-9a-f]{16}");
            assertThat(items.get(0).metadata())
                .containsEntry("snapshot.complete", "true")
                .containsEntry("files.catalogued", "4")
                .containsEntry("files.injected", "1");
            assertThat(files)
                .extracting(item -> item.metadata().get("path"))
                .containsExactly("AGENTS.md");
            assertThat(files)
                .extracting(item -> item.metadata().get("scope"))
                .containsExactly("**");
            assertThat(items).allSatisfy(item -> assertThat(item.metadata()).containsKey("snapshot.sha256"));

            List<ContextItem> scoped = source.scopedItems(List.of("src/deep/index.java"));
            assertThat(scoped)
                .extracting(item -> item.metadata().get("path"))
                .containsExactly("src/AGENTS.md", "src/deep/AGENTS.md");
            assertThat(scoped)
                .extracting(ContextItem::content)
                .allSatisfy(content -> assertThat(content).doesNotContain("library-guidance"));
        }
    }

    @Test
    void usesMainstreamOverrideAgentsAndClaudeFallbackPriorityPerDirectory() throws Exception {
        Files.writeString(root.resolve("CLAUDE.md"), "claude-root\n");
        Files.writeString(root.resolve("AGENTS.md"), "agents-root\n");
        Files.writeString(root.resolve("AGENTS.override.md"), "override-root\n");
        Files.createDirectories(root.resolve("module"));
        Files.writeString(root.resolve("module/CLAUDE.md"), "claude-module\n");

        try (CodeWorkspace workspace = CodeWorkspace.open(root)) {
            RepositoryInstructionsContextContributor source =
                    (RepositoryInstructionsContextContributor) workspace.repositoryInstructionsContextSource();
            List<ContextItem> initial = load(source);

            assertThat(initial)
                .extracting(ContextItem::content)
                .anySatisfy(content -> assertThat(content)
                    .contains("override-root")
                    .doesNotContain("agents-root", "claude-root"));
            assertThat(initial.get(0).content()).contains("shadowedFiles=2");
            assertThat(source.scopedItems(List.of("module/file.txt")))
                .singleElement()
                .satisfies(item -> assertThat(item.content()).contains("claude-module"));
        }
    }

    @Test
    void ignoresSymlinkedInstructionsWithoutReadingOutsideContent() throws Exception {
        Path outsideDirectory = Files.createTempDirectory(root.getParent(), "longos-outside-");
        Path outside = outsideDirectory.resolve("outside.md");
        Files.writeString(outside, "OUTSIDE-SECRET-MARKER\n");
        try {
            try {
                Files.createSymbolicLink(root.resolve("AGENTS.md"), outside);
            } catch (UnsupportedOperationException | IOException denied) {
                Assumptions.abort("Symbolic links are unavailable");
            }

            try (CodeWorkspace workspace = CodeWorkspace.open(root)) {
                List<ContextItem> items =
                        load(
                                (RepositoryInstructionsContextContributor) workspace.repositoryInstructionsContextSource());

                assertThat(items)
                    .singleElement()
                    .satisfies(manifest -> {
                        assertThat(manifest.metadata())
                            .containsEntry("snapshot.complete", "false")
                            .containsEntry("files.catalogued", "0")
                            .containsEntry("files.injected", "0");
                        assertThat(manifest.content())
                            .contains("SYMLINK=1")
                            .contains("AGENTS.md [SYMLINK]")
                            .doesNotContain("OUTSIDE-SECRET-MARKER");
                    });
            }
        } finally {
            Files.deleteIfExists(outside);
            Files.deleteIfExists(outsideDirectory);
        }
    }

    @Test
    void reportsUnsafeAndOversizedFilesWithoutLeakingTheirBodies() throws Exception {
        Files.writeString(root.resolve("AGENTS.md"), "OVERSIZED-SECRET-MARKER" + "x".repeat(64 * 1_024));
        Files.createDirectories(root.resolve("invalid"));
        Files.write(root.resolve("invalid/AGENTS.md"), new byte[] {(byte) 0xc3, 0x28});
        Files.createDirectories(root.resolve("control"));
        Files.writeString(root.resolve("control/AGENTS.md"), "CONTROL-SECRET-MARKER\u0000\n");

        try (CodeWorkspace workspace = CodeWorkspace.open(root)) {
            List<ContextItem> items =
                    load((RepositoryInstructionsContextContributor) workspace.repositoryInstructionsContextSource());

            assertThat(items)
                .singleElement()
                .satisfies(manifest -> {
                    assertThat(manifest.metadata())
                        .containsEntry("snapshot.complete", "false")
                        .containsEntry("files.discovered", "3")
                        .containsEntry("files.catalogued", "0");
                    assertThat(manifest.content())
                        .contains("OVERSIZED_FILE=1")
                        .contains("INVALID_UTF8=1")
                        .contains("UNSAFE_CONTROL_CHARACTER=1")
                        .doesNotContain("OVERSIZED-SECRET-MARKER")
                        .doesNotContain("CONTROL-SECRET-MARKER");
                });
        }
    }

    @Test
    void keepsTheTaskSnapshotStableWhenInstructionsChangeLater() throws Exception {
        Path instructions = root.resolve("AGENTS.md");
        Files.writeString(instructions, "original-task-guidance\n");

        try (CodeWorkspace workspace = CodeWorkspace.open(root)) {
            RepositoryInstructionsContextContributor source =
                    (RepositoryInstructionsContextContributor) workspace.repositoryInstructionsContextSource();
            List<ContextItem> first = load(source);
            Files.writeString(instructions, "changed-after-open\n");
            List<ContextItem> second = load(source);

            assertThat(second).isEqualTo(first);
            assertThat(second)
                .extracting(ContextItem::content)
                .anySatisfy(content -> assertThat(content)
                    .contains("original-task-guidance")
                    .doesNotContain("changed-after-open"));
        }
    }

    @Test
    void boundsProjectedInstructionsWithoutLettingSiblingScopesConsumeTheBudget() throws Exception {
        Path target = Files.createDirectories(root.resolve("target/deep"));
        Files.writeString(root.resolve("target/AGENTS.md"), "target-marker\n" + "x".repeat(60 * 1_024));
        Files.writeString(target.resolve("AGENTS.md"), "deep-marker\n");
        for (int index = 0; index < 5; index++) {
            Path sibling = Files.createDirectories(root.resolve("sibling-%d".formatted(index)));
            Files.writeString(sibling.resolve("AGENTS.md"),
                    "sibling-%d-marker\n".formatted(index) + "y".repeat(60 * 1_024));
        }

        try (CodeWorkspace workspace = CodeWorkspace.open(root)) {
            RepositoryInstructionsContextContributor source =
                    (RepositoryInstructionsContextContributor) workspace.repositoryInstructionsContextSource();
            List<ContextItem> scoped = source.scopedItems(List.of("target/deep/file.txt"));

            assertThat(scoped)
                .extracting(item -> item.metadata().get("path"))
                .containsExactly("target/deep/AGENTS.md", "target/AGENTS.md");
            int projectedBytes =
                    scoped
                .stream()
                .mapToInt(item -> Integer.parseInt(item.metadata().get("projected.bytes")))
                .sum();
            assertThat(projectedBytes).isLessThanOrEqualTo(RepositoryInstructionsContextContributor.MAX_PROJECTED_BYTES);
            assertThat(scoped.get(1).metadata()).containsEntry("projected.truncated", "true");
            assertThat(scoped.get(0).content()).contains("deep-marker").doesNotContain("sibling-");
            assertThat(scoped.get(1).content()).contains("target-marker").doesNotContain("sibling-");
        }
    }

    @Test
    void disclosesMissingScopedInstructionsEvenWhenTheRootConsumesTheBudget() throws Exception {
        Files.writeString(root.resolve("AGENTS.md"), "x".repeat(32_768));
        Files.writeString(Files.createDirectory(root.resolve("src")).resolve("AGENTS.md"), "nearest");
        try (CodeWorkspace workspace = CodeWorkspace.open(root)) {
            var source = (RepositoryInstructionsContextContributor) workspace.repositoryInstructionsContextSource();
            assertThat(source.scopedItems(List.of("src/Main.java"))).singleElement()
                .satisfies(item -> assertThat(item.content()).contains("omitted", "src/AGENTS.md"));
        }
    }

    private static List<ContextItem> load(RepositoryInstructionsContextContributor source) {
        return source
            .contribute(HarnessStepContext
                .builder(AgentId.of("repository-instructions-test-agent"), RunId.of("repository-instructions-test-run"),
                        TurnId.of("repository-instructions-test-turn"), Instant.now().plusSeconds(30))
                .build())
            .toCompletableFuture()
            .join();
    }
}
