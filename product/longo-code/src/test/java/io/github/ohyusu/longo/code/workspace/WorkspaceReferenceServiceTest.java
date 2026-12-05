package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.code.evidence.CodeDigests;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.LinkedHashSet;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkspaceReferenceServiceTest {
    @TempDir
    Path workspace;

    @Test
    void directoryEnumerationHonorsTheSearchDeadlineBeforeCollectingTheWholeDirectory() throws Exception {
        for (int index = 0; index < 8; index++) {
            Files.writeString(workspace.resolve("file-" + index), "");
        }
        Set<String> reasons = new LinkedHashSet<>();
        AtomicInteger checks = new AtomicInteger();

        var children = WorkspaceReferenceService.boundedChildren(workspace, reasons, () -> {
            if (checks.incrementAndGet() < 2) {
                return true;
            }
            reasons.add("TIME_LIMIT");
            return false;
        });

        assertThat(children).hasSize(1);
        assertThat(checks.get()).isEqualTo(2);
        assertThat(reasons).containsExactly("TIME_LIMIT");
    }

    @Test
    void directoryEnumerationKeepsLexicalOrderingWhenCoverageIsComplete() throws Exception {
        for (String name : new String[] {"c.txt", "a.txt", "b.txt"}) {
            Files.writeString(workspace.resolve(name), "");
        }
        Set<String> reasons = new LinkedHashSet<>();
        assertThat(WorkspaceReferenceService.boundedChildren(workspace, reasons, () -> true))
            .extracting(path -> path.getFileName().toString())
            .containsExactly("a.txt", "b.txt", "c.txt");
        assertThat(reasons).isEmpty();
    }

    @Test
    void sharesIgnorePolicyAndReturnsIntegrityBoundPreview() throws Exception {
        Files.writeString(workspace.resolve(".gitignore"), "generated/\n");
        Path source = workspace.resolve("src/OrderService.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "one\ntwo\nthree\n");
        Path ignored = workspace.resolve("generated/OrderService.java");
        Files.createDirectories(ignored.getParent());
        Files.writeString(ignored, "ignored\n");
        Path target = workspace.resolve("target/OrderService.class");
        Files.createDirectories(target.getParent());
        Files.writeString(target, "generated\n");

        WorkspaceReferenceService service = WorkspaceReferenceService.open(workspace);
        WorkspaceReferenceService.SearchResult result = service.search(
                new WorkspaceReferenceService.SearchRequest("OrderService",
                        Set.of(WorkspaceReferenceService.ReferenceKind.FILE,
                                WorkspaceReferenceService.ReferenceKind.DIRECTORY), 20));

        assertThat(result.coverage()).isEqualTo(WorkspaceReferenceService.Coverage.COMPLETE);
        assertThat(result.candidates())
            .singleElement()
            .satisfies(candidate -> {
                assertThat(candidate.path()).isEqualTo("src/OrderService.java");
                assertThat(candidate.id()).matches("workspace-ref:[a-f0-9]{64}");
            });

        WorkspaceReferenceService.Candidate candidate = result.candidates().get(0);
        WorkspaceReferenceService.FilePreview preview = service.previewFile(candidate.path(), candidate.id(), 2, 1, 64);
        assertThat(preview.content()).isEqualTo("two");
        assertThat(preview.startLine()).isEqualTo(2);
        assertThat(preview.endLine()).isEqualTo(2);
        assertThat(preview.totalLines()).isEqualTo(4);
        assertThat(preview.truncated()).isTrue();
        assertThat(preview.sha256()).matches("[a-f0-9]{64}");
    }

    @Test
    void previewDoesNotCountAnUnreadLineAtAnExactByteBoundary() throws Exception {
        Path source = workspace.resolve("boundary.txt");
        Files.writeString(source, "first\nsecond\n");
        WorkspaceReferenceService service = WorkspaceReferenceService.open(workspace);
        WorkspaceReferenceService.Candidate candidate = service
            .search(
                    new WorkspaceReferenceService.SearchRequest("boundary",
                            Set.of(WorkspaceReferenceService.ReferenceKind.FILE), 10))
            .candidates()
            .get(0);

        WorkspaceReferenceService.FilePreview preview = service.previewFile(candidate.path(), candidate.id(), 1, 20, 6);

        assertThat(preview.content()).isEqualTo("first\n");
        assertThat(preview.endLine()).isEqualTo(1);
        assertThat(preview.truncated()).isTrue();
    }

    @Test
    void previewTreatsUtf8BomAsEncodingMetadataButHashesTheOriginalBytes() throws Exception {
        Path source = workspace.resolve("bom.txt");
        byte[] original = "\uFEFFfirst\nsecond\n".getBytes(StandardCharsets.UTF_8);
        Files.write(source, original);
        WorkspaceReferenceService service = WorkspaceReferenceService.open(workspace);
        WorkspaceReferenceService.Candidate candidate = service
            .search(
                    new WorkspaceReferenceService.SearchRequest("bom",
                            Set.of(WorkspaceReferenceService.ReferenceKind.FILE), 10))
            .candidates()
            .get(0);

        WorkspaceReferenceService.FilePreview preview =
                service.previewFile(candidate.path(), candidate.id(), 1, 20, 1024);

        assertThat(preview.content()).isEqualTo("first\nsecond\n");
        assertThat(preview.totalBytes()).isEqualTo(original.length);
        assertThat(preview.sha256()).isEqualTo(CodeDigests.sha256(original));
    }

    @Test
    void rejectsForgedIdentityBinaryAndSymlinkPreview() throws Exception {
        Path source = workspace.resolve("src/value.txt");
        Files.createDirectories(source.getParent());
        Files.write(source, new byte[] {'a', 0, 'b'});
        WorkspaceReferenceService service = WorkspaceReferenceService.open(workspace);

        assertThatThrownBy(() -> service.previewFile("src/value.txt", "workspace-ref:" + "0".repeat(64), 1, 20, 1024))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("identity");

        String identity = service
            .search(
                    new WorkspaceReferenceService.SearchRequest("value.txt",
                            Set.of(WorkspaceReferenceService.ReferenceKind.FILE), 10))
            .candidates()
            .get(0)
            .id();
        assertThatThrownBy(() -> service.previewFile("src/value.txt", identity, 1, 20, 1024))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Binary");

        Path outside = Files.createTempFile("compileflow-ref-", ".txt");
        Path link = workspace.resolve("src/link.txt");
        try {
            Files.createSymbolicLink(link, outside);
            assertThatThrownBy(() -> service.resolvePath(WorkspaceReferenceService.ReferenceKind.FILE, "src/link.txt"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Symbolic links");
        } finally {
            Files.deleteIfExists(outside);
        }
    }

    @Test
    void distinguishesResultTruncationFromPartialWorkspaceCoverage() throws Exception {
        Files.writeString(workspace.resolve("match-one.txt"), "one");
        Files.writeString(workspace.resolve("match-two.txt"), "two");
        WorkspaceReferenceService service = WorkspaceReferenceService.open(workspace);

        WorkspaceReferenceService.SearchResult limited = service.search(
                new WorkspaceReferenceService.SearchRequest("match",
                        Set.of(WorkspaceReferenceService.ReferenceKind.FILE), 1));
        assertThat(limited.coverage()).isEqualTo(WorkspaceReferenceService.Coverage.COMPLETE);
        assertThat(limited.truncated()).isTrue();
        assertThat(limited.truncationReasons()).containsExactly("RESULT_LIMIT");
        assertThat(limited.knownMatches()).isEqualTo(2);

        WorkspaceReferenceService timed = WorkspaceReferenceService.open(workspace, Duration.ofNanos(1));
        WorkspaceReferenceService.SearchResult partial = timed.search(
                new WorkspaceReferenceService.SearchRequest("match",
                        Set.of(WorkspaceReferenceService.ReferenceKind.FILE), 10));
        assertThat(partial.coverage()).isEqualTo(WorkspaceReferenceService.Coverage.PARTIAL);
        assertThat(partial.truncationReasons()).contains("TIME_LIMIT");
    }

    @Test
    void reusesOneFrozenObservationAcrossQueriesAndRefreshesOnlyWithANewSession() throws Exception {
        Files.writeString(workspace.resolve("OrderService.java"), "final class OrderService {}\n");
        WorkspaceReferenceService service = WorkspaceReferenceService.open(workspace);
        WorkspaceReferenceService.SearchSession first = service.openSearchSession();

        assertThat(first
            .search(
                    new WorkspaceReferenceService.SearchRequest("Order",
                            Set.of(WorkspaceReferenceService.ReferenceKind.FILE), 10))
            .candidates())
            .extracting(WorkspaceReferenceService.Candidate::path)
            .containsExactly("OrderService.java");

        Files.writeString(workspace.resolve("PaymentService.java"), "final class PaymentService {}\n");
        assertThat(first
            .search(
                    new WorkspaceReferenceService.SearchRequest("Payment",
                            Set.of(WorkspaceReferenceService.ReferenceKind.FILE), 10))
            .candidates())
            .isEmpty();

        first.close();
        assertThatThrownBy(() -> first.search(
                new WorkspaceReferenceService.SearchRequest("Order",
                        Set.of(WorkspaceReferenceService.ReferenceKind.FILE), 10)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("closed");

        try (WorkspaceReferenceService.SearchSession refreshed = service.openSearchSession()) {
            assertThat(refreshed
                .search(
                        new WorkspaceReferenceService.SearchRequest("Payment",
                                Set.of(WorkspaceReferenceService.ReferenceKind.FILE), 10))
                .candidates())
                .extracting(WorkspaceReferenceService.Candidate::path)
                .containsExactly("PaymentService.java");
        }
    }
}
