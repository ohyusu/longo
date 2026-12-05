package io.github.ohyusu.longo.producthost.context;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.evidence.ProductReviewReferenceResolver;
import io.github.ohyusu.longo.producthost.workspace.ProductWorkspaceReferenceCatalog;
import io.github.ohyusu.longo.producthost.workspace.ProductWorkspaceReferences;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.task.CodePromptResolution;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.code.evidence.CodeArtifactPage;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.harness.session.SessionId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductPromptReferenceTest {
    @TempDir
    Path workspace;

    @Test
    void displayMetadataTruncatesStructuralTokensWithoutChangingCanonicalInput() throws Exception {
        Files.writeString(workspace.resolve("x"), "content");
        ProductWorkspaceReferenceCatalog catalog = new ProductWorkspaceReferenceCatalog(workspace);
        var candidate = catalog
            .search(
                    new AppProtocol.WorkspaceReferenceSearchParams("", "x",
                            List.of(AppProtocol.WorkspaceReferenceKind.FILE), 20))
            .candidates()
            .get(0);
        var part = new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.REFERENCE, "", "file",
                candidate.id(), "x", Map.of("path", "x"));
        var submission =
                new AppProtocol.ProductPromptSubmission(1, Collections.nCopies(84, part), List.of(), Map.of());
        var resolved = new ProductPromptResolver(catalog).resolve(submission);
        var display = ProductPromptDisplayProjection.decode(resolved.messageMetadata()).orElseThrow();
        assertThat(display.truncated()).isTrue();
        assertThat(display.references()).hasSize(83);
        assertThat(resolved.text().split("@file:x", -1)).hasSize(85);
    }

    @Test
    void rejectsTheRetiredDisplayProjectionSchema() {
        Map<String, String> metadata = Map.of(ProductPromptDisplayProjection.METADATA_KEY,
                "{\"schemaVersion\":1,\"text\":\"request\",\"references\":[{\"type\":\"file\",\"label\":\"src/Main.java\"}],"
                + "\"attachments\":[],\"truncated\":false}");

        assertThatThrownBy(() -> ProductPromptDisplayProjection.decode(metadata))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("invalid");
    }

    @Test
    void rejectsIncompleteOrCoercedDisplayFacts() {
        String valid = "{\"schemaVersion\":2,\"text\":\"request\",\"references\":[],\"attachments\":[],\"truncated\":false}";
        for (String invalid : List.of("null",
                valid.replace("\"text\":\"request\",", ""),
                valid.replace("\"text\":\"request\"", "\"text\":null"),
                valid.replace("\"schemaVersion\":2", "\"schemaVersion\":\"2\""),
                valid.replace("\"truncated\":false", "\"truncated\":null"),
                valid.replace("\"truncated\":false", "\"truncated\":\"false\""),
                valid.replace(",\"truncated\":false", ""),
                valid + " {}")) {
            assertThatThrownBy(() -> ProductPromptDisplayProjection.decode(
                    Map.of(ProductPromptDisplayProjection.METADATA_KEY, invalid)))
                .as(invalid).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void searchesAndResolvesCanonicalWorkspaceFileAtSubmissionTime() throws Exception {
        Path source = workspace.resolve("src/main/java/example/OrderService.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "final class OrderService { int value = 1; }\n");
        Files.writeString(workspace.resolve(".gitignore"), "generated/\n");
        Path gitIgnored = workspace.resolve("generated/OrderService.java");
        Files.createDirectories(gitIgnored.getParent());
        Files.writeString(gitIgnored, "generated");
        Path ignored = workspace.resolve("target/OrderService.class");
        Files.createDirectories(ignored.getParent());
        Files.writeString(ignored, "generated");

        ProductWorkspaceReferenceCatalog catalog = new ProductWorkspaceReferenceCatalog(workspace);
        AppProtocol.WorkspaceReferenceSearchResult search = catalog.search(
                new AppProtocol.WorkspaceReferenceSearchParams("", "OrderService",
                        List.of(AppProtocol.WorkspaceReferenceKind.FILE, AppProtocol.WorkspaceReferenceKind.DIRECTORY),
                        20));

        assertThat(search.candidates())
            .singleElement()
            .satisfies(candidate -> {
                assertThat(candidate.kind()).isEqualTo(AppProtocol.WorkspaceReferenceKind.FILE);
                assertThat(candidate.path()).isEqualTo("src/main/java/example/OrderService.java");
                assertThat(candidate.id()).matches("workspace-ref:[a-f0-9]{64}");
            });
        AppProtocol.WorkspaceReferenceCandidate candidate = search.candidates().get(0);
        assertThat(search.coverage()).isEqualTo(AppProtocol.WorkspaceCoverage.COMPLETE);
        AppProtocol.WorkspaceFilePreviewResult preview = catalog.preview(
                new AppProtocol.WorkspaceFilePreviewParams("", candidate.id(), candidate.path(), 1, 20, 16_384));
        assertThat(preview.content()).contains("OrderService");
        assertThat(preview.sha256()).matches("[a-f0-9]{64}");
        ProductPromptResolver resolver = new ProductPromptResolver(catalog);
        AppProtocol.ProductPromptSubmission submission = submission("Fix ",
                new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.REFERENCE, "", "file",
                        candidate.id(), candidate.label(), Map.of("path", candidate.path())));

        CodePromptResolution first = resolver.resolve(submission);
        assertThat(first.text()).isEqualTo("Fix @file:src/main/java/example/OrderService.java");
        assertThat(first.messageMetadata())
            .containsEntry("compileflow.product.prompt.reference-count", "1")
            .containsKey("compileflow.product.prompt.reference-manifest-sha256")
            .containsKey(ProductPromptDisplayProjection.METADATA_KEY);
        ProductPromptDisplayProjection.Display display =
                ProductPromptDisplayProjection.decode(first.messageMetadata()).orElseThrow();
        assertThat(display.schemaVersion()).isEqualTo(2);
        assertThat(display.text()).isEqualTo("Fix ");
        assertThat(display.references())
            .singleElement()
            .satisfies(reference -> {
                assertThat(reference.type()).isEqualTo("file");
                assertThat(reference.label()).isEqualTo(candidate.label());
            });

        String firstManifest = first.messageMetadata().get("compileflow.product.prompt.reference-manifest-sha256");
        Files.writeString(source, "final class OrderService { int value = 2; }\n");
        String secondManifest =
                resolver
            .resolve(submission)
            .messageMetadata()
            .get("compileflow.product.prompt.reference-manifest-sha256");
        assertThat(secondManifest).isNotEqualTo(firstManifest);
    }

    @Test
    void reusesOneFrozenSearchObservationThenRefreshesAndBoundsHostSessions() throws Exception {
        Path source = workspace.resolve("src/OrderService.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "class OrderService {}\n");
        ProductWorkspaceReferenceCatalog catalog = new ProductWorkspaceReferenceCatalog(workspace);
        String firstSessionId = "workspace-search:" + "0".repeat(32);

        AppProtocol.WorkspaceReferenceSearchResult first = catalog.search(searchSession(firstSessionId, "Service"));
        assertThat(first.candidates())
            .extracting(AppProtocol.WorkspaceReferenceCandidate::path)
            .containsExactly("src/OrderService.java");

        Files.writeString(workspace.resolve("src/PaymentService.java"), "class PaymentService {}\n");
        AppProtocol.WorkspaceReferenceSearchResult sameObservation =
                catalog.search(searchSession(firstSessionId, "Service"));
        assertThat(sameObservation.candidates())
            .extracting(AppProtocol.WorkspaceReferenceCandidate::path)
            .containsExactly("src/OrderService.java");

        String secondSessionId = "workspace-search:" + "1".repeat(32);
        AppProtocol.WorkspaceReferenceSearchResult refreshed = catalog.search(searchSession(secondSessionId, "Service"));
        assertThat(refreshed.candidates())
            .extracting(AppProtocol.WorkspaceReferenceCandidate::path)
            .containsExactlyInAnyOrder("src/OrderService.java", "src/PaymentService.java");

        catalog.search(searchSession("workspace-search:" + "2".repeat(32), "Service"));
        assertThat(catalog
            .stop(new AppProtocol.WorkspaceReferenceSearchSessionStopParams("", firstSessionId))
            .stopped())
            .isFalse();
        assertThat(catalog
            .stop(new AppProtocol.WorkspaceReferenceSearchSessionStopParams("", secondSessionId))
            .stopped())
            .isTrue();
        assertThat(catalog
            .stop(new AppProtocol.WorkspaceReferenceSearchSessionStopParams("", secondSessionId))
            .stopped())
            .isFalse();
    }

    @Test
    void boundsReusableWorkspaceObservationsWithoutRevivingRetiredCatalogs() throws Exception {
        Path firstWorkspace = Files.createDirectory(workspace.resolve("first"));
        Path secondWorkspace = Files.createDirectory(workspace.resolve("second"));
        Path thirdWorkspace = Files.createDirectory(workspace.resolve("third"));
        Path source = firstWorkspace.resolve("OrderService.java");
        Files.writeString(source, "class OrderService { int value = 1; }\n");
        Files.writeString(secondWorkspace.resolve("SecondService.java"), "class SecondService {}\n");
        Files.writeString(thirdWorkspace.resolve("ThirdService.java"), "class ThirdService {}\n");
        Map<SessionId, ProductExecutionEnvironment> environments = Map.of(
                SessionId.of("first"), ProductExecutionEnvironment.local(firstWorkspace),
                SessionId.of("second"), ProductExecutionEnvironment.local(secondWorkspace),
                SessionId.of("third"), ProductExecutionEnvironment.local(thirdWorkspace));
        ProductWorkspaceReferences references =
                new ProductWorkspaceReferences(workspace, id -> Optional.ofNullable(environments.get(id)));
        String searchId = "workspace-search:" + "3".repeat(32);
        var query = new AppProtocol.WorkspaceReferenceSearchSessionParams("first", searchId, "Service",
                List.of(AppProtocol.WorkspaceReferenceKind.FILE), 20);
        var stop = new AppProtocol.WorkspaceReferenceSearchSessionStopParams("first", searchId);
        ProductWorkspaceReferenceCatalog first = references.forDraft("first");
        var original = first.search(query).candidates().get(0);
        String originalDigest = first.resolve(original.kind(), original.path(), original.id()).digest();

        Files.writeString(firstWorkspace.resolve("PaymentService.java"), "class PaymentService {}\n");
        assertThat(first.search(query).candidates())
            .extracting(AppProtocol.WorkspaceReferenceCandidate::path)
            .containsExactly("OrderService.java");
        references.forDraft("second").search(searchSession(searchId, "Service"));
        references.forDraft("third").search(searchSession(searchId, "Service"));

        assertThat(first.stop(stop).stopped()).isFalse();
        assertThat(first.search(query).candidates())
            .extracting(AppProtocol.WorkspaceReferenceCandidate::path)
            .containsExactlyInAnyOrder("OrderService.java", "PaymentService.java");
        Files.writeString(firstWorkspace.resolve("RefundService.java"), "class RefundService {}\n");
        assertThat(first.search(query).candidates())
            .extracting(AppProtocol.WorkspaceReferenceCandidate::path)
            .containsExactlyInAnyOrder("OrderService.java", "PaymentService.java", "RefundService.java");
        assertThat(first.stop(stop).stopped()).isFalse();

        Files.writeString(source, "class OrderService { int value = 2; }\n");
        assertThat(first.preview(new AppProtocol.WorkspaceFilePreviewParams(
                "first", original.id(), original.path(), 1, 20, 16_384)).content()).contains("value = 2");
        assertThat(first.resolve(original.kind(), original.path(), original.id()).digest())
            .isNotEqualTo(originalDigest);

        ProductWorkspaceReferenceCatalog reopened = references.forDraft("first");
        assertThat(reopened).isNotSameAs(first);
        assertThat(reopened.search(query).candidates())
            .extracting(AppProtocol.WorkspaceReferenceCandidate::path)
            .containsExactlyInAnyOrder("OrderService.java", "PaymentService.java", "RefundService.java");
        Files.writeString(firstWorkspace.resolve("StockService.java"), "class StockService {}\n");
        assertThat(reopened.search(query).candidates())
            .extracting(AppProtocol.WorkspaceReferenceCandidate::path)
            .containsExactlyInAnyOrder("OrderService.java", "PaymentService.java", "RefundService.java");
        assertThat(reopened.stop(stop).stopped()).isTrue();
        assertThat(reopened.stop(stop).stopped()).isFalse();
    }

    private static AppProtocol.WorkspaceReferenceSearchSessionParams searchSession(String searchSessionId, String query) {
        return new AppProtocol.WorkspaceReferenceSearchSessionParams("", searchSessionId, query,
                List.of(AppProtocol.WorkspaceReferenceKind.FILE), 20);
    }

    @Test
    void rejectsForgedIdentitySymlinkTraversalAndUnownedCatalogTypes() throws Exception {
        Path source = workspace.resolve("src/OrderService.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "class OrderService {}\n");
        ProductWorkspaceReferenceCatalog catalog = new ProductWorkspaceReferenceCatalog(workspace);
        AppProtocol.WorkspaceReferenceCandidate candidate = catalog
            .search(
                    new AppProtocol.WorkspaceReferenceSearchParams("", "OrderService",
                            List.of(AppProtocol.WorkspaceReferenceKind.FILE), 10))
            .candidates()
            .get(0);
        ProductPromptResolver resolver = new ProductPromptResolver(catalog);

        assertThatThrownBy(() -> resolver.resolve(
                submission("Read ",
                        new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.REFERENCE, "", "file",
                                "workspace-ref:" + "0".repeat(64), candidate.label(), Map.of("path", candidate.path())))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("identity");

        Path outside = Files.createTempFile("compileflow-outside-", ".java");
        Path link = workspace.resolve("src/linked.java");
        try {
            Files.createSymbolicLink(link, outside);
            assertThatThrownBy(() -> catalog.resolvePath(AppProtocol.WorkspaceReferenceKind.FILE, "src/linked.java"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Symbolic links");
        } finally {
            Files.deleteIfExists(outside);
        }

        assertThatThrownBy(() -> resolver.resolve(
                submission("Use ",
                        new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.REFERENCE, "", "skill",
                                "java-review", "java-review", Map.of("skillId", "java-review")))))
            .isInstanceOf(UnsupportedOperationException.class)
            .hasMessageContaining("discovery is not safely configured");
    }

    @Test
    void resolvesExactReviewRangeFromRetainedAuthoritativeEvidence(@TempDir Path stateRoot) throws Exception {
        Path source = workspace.resolve("src/OrderService.java");
        Files.createDirectories(source.getParent());
        Files.writeString(source, "class OrderService {\n  void retry() {}\n}\n");
        SessionId session = SessionId.of("session-review");
        RunId run = RunId.of("run-review");
        String uri = "artifact://0123456789abcdef0123456789abcdef";
        byte[] patch = ("--- a/src/OrderService.java\n" + "+++ b/src/OrderService.java\n" + "@@ -2,3 +2,4 @@\n"
                + "-  void legacy() {}\n" + "   void retry() {}\n" + "+  void settle() {}\n" + "+  void audit() {}\n"
                + " }\n")
            .getBytes(StandardCharsets.UTF_8);
        String patchDigest = sha256(patch);
        CodeWorkspaceDiffEntry diff = new CodeWorkspaceDiffEntry("src/OrderService.java", "b".repeat(64), "a"
                    .repeat(64), 2, 1, uri, patchDigest, patch.length, true, "", "");
        Path state = privateDirectory(stateRoot.resolve("review-state"));
        ProductRunEvidenceStore store = new ProductRunEvidenceStore(state, workspace);
        store.write(new CodeSessionRunEvidence(session, 3, run, Instant.parse("2026-08-17T09:00:00Z"),
                CodeSessionRunEvidence.TerminalType.COMPLETED,
                Map.of("runtimeTermination", "COMPLETED", "changeCount", 1, "changeEvidenceTruncated", false,
                        "artifacts", List.of()), List.of(diff)), (requested, offset, maximum) -> {
            int start = Math.toIntExact(offset);
            int end = Math.min(patch.length, start + maximum);
            return new CodeArtifactPage(uri, patchDigest, patch.length, offset, Arrays.copyOfRange(patch, start, end),
                    end == patch.length);
        });
        ProductPromptResolver resolver = new ProductPromptResolver(new ProductWorkspaceReferenceCatalog(workspace),
                Optional.empty(), Optional.empty(), Optional.of(new ProductReviewReferenceResolver(store)));

        CodePromptResolution ranged = resolver.resolve(submission("Fix ",
                        new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.REFERENCE, "",
                                "review-comment", "review-comment-1", "OrderService.java:old 2-new 4",
                                Map.of("runId", run.value(), "patchDigest", patchDigest, "file", "src/OrderService.java",
                                        "side", "old", "line", "2", "endSide", "new", "endLine", "4", "text",
                                        "Keep one settlement path"))), session.value());

        assertThat(ranged.text())
            .startsWith(
                    "Fix @review:" + run.value() + ':' + patchDigest + ":src/OrderService.java:old:2-new:4"
                    + "[Keep one settlement path]")
            .contains("Longo authoritative review evidence")
            .contains("old:2\t\"-  void legacy() {}\"")
            .contains("new:4\t\"+  void audit() {}\"")
            .contains("[End Longo authoritative review evidence]");
        assertThat(ranged.messageMetadata()).containsEntry("compileflow.product.prompt.reference-count", "1");

        assertThatThrownBy(() -> resolver.resolve(submission("Forge ",
                        new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.REFERENCE, "",
                                "review-comment", "review-comment-forged", "OrderService.java:new 3",
                                Map.of("runId", run.value(), "patchDigest", "f".repeat(64), "file",
                                        "src/OrderService.java", "side", "new", "line", "3", "endSide", "new", "endLine",
                                        "3", "text", ""))), session.value()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("patch identity conflicts");
    }

    private static Path privateDirectory(Path path) throws Exception {
        Files.createDirectory(path);
        if (path.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"));
        }
        return path;
    }

    private static String sha256(byte[] value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    }

    private static AppProtocol.ProductPromptSubmission submission(String text, AppProtocol.ProductPromptPart reference) {
        return new AppProtocol.ProductPromptSubmission(1,
                List.of(new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT, text, "", "", "",
                                Map.of()), reference), List.of(), Map.of("client", "product-reference-test"));
    }
}
