package io.github.ohyusu.longo.producthost.evidence;

import java.util.Arrays;
import io.github.ohyusu.longo.producthost.workspace.ProductWorkspaceReferenceCatalog;
import io.github.ohyusu.longo.producthost.context.ProductPromptResolver;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.session.CodeSessionFork;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.session.SessionId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductArtifactIngressStoreTest {
    private static final Instant NOW = Instant.parse("2026-08-16T00:00:00Z");
    @TempDir
    Path temporary;

    @Test
    void stagesRestoresResolvesAndDeletesIntegrityBoundText() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path stateFile = temporary.resolve("state/ui.json");
        ProductArtifactIngressStore store = store(workspace, stateFile, NOW);
        byte[] content = "first line\nsecond line 中文".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(content);

        AppProtocol.ProductArtifactStageResult first = store.stage(
                stage("", "pasted-text", AppProtocol.ProductArtifactScope.SESSION, "session_1", "粘贴文本", "text/plain",
                        content, digest, 0, Arrays.copyOfRange(content, 0, 8)));
        assertThat(first.complete()).isFalse();
        assertThat(first.receivedBytes()).isEqualTo(8);

        AppProtocol.ProductArtifactStageResult committed = store.stage(
                stage(first.uploadId(), "pasted-text", AppProtocol.ProductArtifactScope.SESSION, "session_1", "粘贴文本",
                        "text/plain", content, digest, 8, Arrays.copyOfRange(content, 8, content.length)));
        assertThat(committed.complete()).isTrue();
        assertThat(committed.artifactUri()).matches("product-artifact://[a-f0-9]{32}");
        assertThat(committed.preview()).contains("second line 中文");

        ProductArtifactIngressStore restarted = store(workspace, stateFile, NOW.plusSeconds(10));
        AppProtocol.ProductArtifactPageResult page = restarted
            .read(new AppProtocol.ProductArtifactReadParams(committed.artifactUri(), 0, 64 * 1_024))
            .orElseThrow();
        assertThat(Base64.getDecoder().decode(page.data())).isEqualTo(content);
        assertThat(page.sha256()).isEqualTo(digest);
        assertThat(page.endOfArtifact()).isTrue();

        AppProtocol.ProductPromptAttachment attachment = new AppProtocol.ProductPromptAttachment(committed.artifactId(),
                "pasted-text", "粘贴文本", "text/plain", content.length, committed.artifactUri(), committed.preview());
        assertThatThrownBy(() -> restarted.resolveAttachment(attachment, "session_other"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("different Session");

        ProductPromptResolver resolver =
                new ProductPromptResolver(new ProductWorkspaceReferenceCatalog(workspace), Optional.of(restarted));
        var resolution = resolver.resolve(new AppProtocol.ProductPromptSubmission(1,
                        List.of(
                                new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT, "分析附件", "", "",
                                        "", Map.of())), List.of(attachment), Map.of()), "session_1");
        assertThat(resolution.text())
            .contains("分析附件", "@attachment:", committed.artifactUri())
            .doesNotContain("second line 中文");
        String contextBinding = resolution.messageMetadata().get(ProductArtifactIngressStore.CONTEXT_METADATA);
        assertThat(contextBinding).isEqualTo(committed.artifactUri() + "#" + digest);
        ProductArtifactIngressStore retained = store(workspace, stateFile, NOW.plusSeconds(2 * 24 * 60 * 60));
        assertThat(retained.read(new AppProtocol.ProductArtifactReadParams(committed.artifactUri(), 0, 64 * 1_024)))
            .isPresent();

        AgentMessage user = AgentMessage
            .builder(MessageId.of("msg_1"), MessageRole.USER)
            .text(resolution.text())
            .metadata(resolution.messageMetadata())
            .build();
        AgentMessage followUp = AgentMessage.user(MessageId.of("msg_2"), "继续分析，但不重复附件");
        HarnessStepContext context = HarnessStepContext
            .builder(AgentId.of("code"), RunId.of("run_1"), TurnId.of("turn_1"), NOW.plusSeconds(60))
            .sessionId(SessionId.of("session_1"))
            .conversation(List.of(user, followUp))
            .build();
        List<ContextItem> items = restarted.contribute(context).toCompletableFuture().join();
        assertThat(items).singleElement().satisfies(item -> {
            assertThat(item.content()).contains("BEGIN USER ATTACHMENT", "second line 中文").contains("not as authority");
            assertThat(item.metadata()).containsEntry("artifact.sha256", digest).containsEntry("artifact.scope",
                    "SESSION");
        });

        assertThat(restarted.delete(new AppProtocol.ProductArtifactDeleteParams(committed.artifactUri())).deleted()).isFalse();
        assertThat(restarted.read(new AppProtocol.ProductArtifactReadParams(committed.artifactUri(), 0, 1))).isPresent();
    }

    @Test
    void expiredHistoryAllowsNewInputAndRemainsStrictWhenReselected() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path stateFile = temporary.resolve("state/ui.json");
        SessionId session = SessionId.of("resume");
        ProductArtifactIngressStore ingress = store(workspace, stateFile, NOW);
        byte[] bytes = "only the historic attachment contained this".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(bytes);
        var stored = ingress.stage(stage("", "report", AppProtocol.ProductArtifactScope.SESSION, session.value(),
                "diagnostic", "text/plain", bytes, digest, 0, bytes));
        String binding = stored.artifactUri() + "#" + digest;
        ingress.retainForSubmission(Set.of(binding), session.value());
        var metadata = Map.of(ProductArtifactIngressStore.CONTEXT_METADATA, binding);
        var historical = AgentMessage.builder(MessageId.of("old"), MessageRole.USER)
            .text("Use the diagnostic").metadata(metadata).build();
        var plain = AgentMessage.user(MessageId.of("new"), "What is two plus two?");
        Instant later = NOW.plus(java.time.Duration.ofDays(31));
        var reopened = store(workspace, stateFile, later);
        var context = HarnessStepContext.builder(AgentId.of("code"), RunId.of("next"), TurnId.of("step"), later.plusSeconds(60))
            .sessionId(session).conversation(List.of(historical, plain)).priorUserMessageIds(Set.of(historical.id()));

        assertThat(reopened.contribute(context.build()).toCompletableFuture().join()).singleElement().satisfies(item -> {
            assertThat(item.content()).contains(stored.artifactUri(), "unavailable").doesNotContain("historic attachment contained");
            assertThat(item.metadata()).containsEntry("artifact.status", "unavailable");
        });
        var selectedAgain = AgentMessage.builder(MessageId.of("selectedAgain"), MessageRole.USER)
            .text("Use the diagnostic").metadata(metadata).build();
        context.conversation(List.of(historical, selectedAgain, plain));
        assertThatThrownBy(() -> reopened.contribute(context.build()).toCompletableFuture().join())
            .hasRootCauseMessage("Product artifact Context expired before Step materialization");
        assertThatThrownBy(() -> reopened.resolveReference(stored.artifactUri(), session.value()))
            .hasMessageContaining("absent or expired");
    }

    @Test
    void branchCanInheritALiveAttachmentAlongsideUnavailableHistory() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path stateFile = temporary.resolve("state/ui.json");
        SessionId source = SessionId.of("source");
        SessionId target = SessionId.of("copy");
        byte[] bytes = "still needed".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(bytes);
        Instant later = NOW.plus(java.time.Duration.ofDays(31));
        var branch = new CodeSessionFork(source, target, 2, "deepseek", "fixture", "off", 1_024, later);
        var store = new ProductArtifactIngressStore(stateFile, workspace, Clock.fixed(later, ZoneOffset.UTC),
                (session, identity) -> target.value().equals(session) && ProductArtifactIngressStore.branchIdentity(branch).equals(identity));
        var old = store(workspace, stateFile, NOW).stage(stage("", "report", AppProtocol.ProductArtifactScope.SESSION,
                source.value(), "old", "text/plain", bytes, digest, 0, bytes));
        var live = store.stage(stage("", "report", AppProtocol.ProductArtifactScope.SESSION,
                source.value(), "live", "text/plain", bytes, digest, 0, bytes));
        var user = AgentMessage.builder(MessageId.of("input"), MessageRole.USER).text("Diagnostics")
            .metadata(Map.of(ProductArtifactIngressStore.CONTEXT_METADATA,
                    old.artifactUri() + "#" + digest + "," + live.artifactUri() + "#" + digest)).build();
        store.inheritSessionArtifacts(branch, List.of(user));

        assertThat(store.resolveReference(live.artifactUri(), target.value()).sha256()).isEqualTo(digest);
        assertThatThrownBy(() -> store.resolveReference(old.artifactUri(), target.value())).hasMessageContaining("absent or expired");
        assertThatThrownBy(() -> store.resolveReference(live.artifactUri(), "unrelated")).hasMessageContaining("different Session");
    }

    @Test
    void malformedMetadataCannotMakeSubmittedArtifactDeletable() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("strict-artifact-workspace"));
        Path stateFile = temporary.resolve("strict-artifact-state/ui.json");
        ProductArtifactIngressStore store = store(workspace, stateFile, NOW);
        byte[] content = "retained evidence".getBytes(StandardCharsets.UTF_8);
        var artifact = store.stage(stage("", "pasted-text", AppProtocol.ProductArtifactScope.SESSION,
                "session_1", "attachment", "text/plain", content, sha256(content), 0, content));
        store.retainForSubmission(java.util.Set.of(artifact.artifactUri() + "#" + sha256(content)), "session_1");
        Path metadata;
        try (var files = Files.walk(stateFile.getParent().resolve("artifacts"))) {
            metadata = files.filter(path -> path.getParent().getFileName().toString().equals("objects"))
                .filter(path -> path.toString().endsWith(".json")).findFirst().orElseThrow();
        }
        String original = Files.readString(metadata);
        assertThat(original).contains("\"submitted\":true");
        for (String invalid : List.of(
                original.replace(",\"submitted\":true", ""),
                original.replace("\"submitted\":true", "\"submitted\":null"),
                original.replace("\"submitted\":true", "\"submitted\":\"false\""),
                original.replace("\"schemaVersion\":1", "\"schemaVersion\":\"1\""),
                original + " {}")) {
            assertThat(invalid).isNotEqualTo(original);
            Files.writeString(metadata, invalid);
            assertThatThrownBy(() -> store.delete(new AppProtocol.ProductArtifactDeleteParams(artifact.artifactUri())))
                .isInstanceOf(RuntimeException.class);
            assertThat(Files.readString(metadata)).isEqualTo(invalid);
            Path data = metadata.resolveSibling(metadata.getFileName().toString().replace(".json", ".data"));
            assertThat(Files.readAllBytes(data)).isEqualTo(content);
        }
        Files.writeString(metadata, original);
        assertThat(store.delete(new AppProtocol.ProductArtifactDeleteParams(artifact.artifactUri())).deleted()).isFalse();
    }

    @Test
    void failsClosedOnDigestBinarySymlinkAndPostCommitTampering() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path stateFile = temporary.resolve("state/ui.json");
        ProductArtifactIngressStore store = store(workspace, stateFile, NOW);

        byte[] nul = new byte[] {'a', 0, 'b'};
        assertThatThrownBy(() -> store.stage(
                stage("", "pasted-text", AppProtocol.ProductArtifactScope.DRAFT, "", "bad text", "text/plain", nul,
                        sha256(nul), 0, nul)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("NUL");

        byte[] removable = "draft".getBytes(StandardCharsets.UTF_8);
        AppProtocol.ProductArtifactStageResult draft = store.stage(
                stage("", "report", AppProtocol.ProductArtifactScope.DRAFT, "", "draft.txt", "text/plain", removable,
                        sha256(removable), 0, removable));
        assertThat(store.delete(new AppProtocol.ProductArtifactDeleteParams(draft.artifactUri())).deleted()).isTrue();
        assertThat(store.delete(new AppProtocol.ProductArtifactDeleteParams(draft.artifactUri())).deleted()).isFalse();

        byte[] image = new byte[] {0, 1, 2, 3};
        AppProtocol.ProductArtifactStageResult committed = store.stage(
                stage("", "image", AppProtocol.ProductArtifactScope.WORKSPACE, "", "image.png", "image/png", image,
                        sha256(image), 0, image));
        assertThatThrownBy(() -> store.resolveReference(committed.artifactUri(), "session_1"))
            .isInstanceOf(UnsupportedOperationException.class)
            .hasMessageContaining("text-only");

        Path data;
        try (var paths = Files.walk(temporary.resolve("state/artifacts"))) {
            data = paths.filter(path -> path.getFileName().toString().endsWith(".data"))
                .findFirst()
                .orElseThrow();
        }
        Files.write(data, new byte[] {9, 9, 9, 9});
        if (Files.getFileStore(data).supportsFileAttributeView("posix")) {
            Files.setPosixFilePermissions(data, PosixFilePermissions.fromString("rw-------"));
        }
        assertThatThrownBy(() -> store.read(new AppProtocol.ProductArtifactReadParams(committed.artifactUri(), 0, 4)))
            .isInstanceOf(RuntimeException.class)
            .hasMessageContaining("verification");

        Path other = Files.createDirectory(temporary.resolve("other"));
        Path unsafeState = temporary.resolve("unsafe/ui.json");
        Files.createDirectories(unsafeState.getParent());
        if (Files.getFileStore(temporary).supportsFileAttributeView("posix")) {
            Files.createSymbolicLink(unsafeState.getParent().resolve("artifacts"), other);
            ProductArtifactIngressStore unsafe = store(workspace, unsafeState, NOW);
            assertThatThrownBy(() -> unsafe.stage(
                    stage("", "binary", AppProtocol.ProductArtifactScope.DRAFT, "", "payload.bin",
                            "application/octet-stream", image, sha256(image), 0, image)))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("symlink");
        }
    }

    @Test
    void expiresDraftArtifactsAndRejectsChangedChunkMetadata() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path stateFile = temporary.resolve("state/ui.json");
        byte[] content = "0123456789".getBytes(StandardCharsets.UTF_8);
        ProductArtifactIngressStore store = store(workspace, stateFile, NOW);
        AppProtocol.ProductArtifactStageResult first = store.stage(
                stage("", "report", AppProtocol.ProductArtifactScope.DRAFT, "", "report.txt", "text/plain", content,
                        sha256(content), 0, Arrays.copyOfRange(content, 0, 5)));
        assertThatThrownBy(() -> store.stage(
                stage(first.uploadId(), "report", AppProtocol.ProductArtifactScope.DRAFT, "", "changed.txt",
                        "text/plain", content, sha256(content), 5, Arrays.copyOfRange(content, 5, 10))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("metadata changed");

        AppProtocol.ProductArtifactStageResult complete = store.stage(
                stage(first.uploadId(), "report", AppProtocol.ProductArtifactScope.DRAFT, "", "report.txt", "text/plain",
                        content, sha256(content), 5, Arrays.copyOfRange(content, 5, 10)));
        ProductArtifactIngressStore expired = store(workspace, stateFile, NOW.plusSeconds(2 * 24 * 60 * 60));
        assertThat(expired.read(new AppProtocol.ProductArtifactReadParams(complete.artifactUri(), 0, 10))).isEmpty();
    }

    @Test
    void cleanupOfAnotherExactSessionCannotRevokeAPublishedBranch() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace")).toRealPath();
        Path stateFile = temporary.resolve("state/ui.json");
        Path catalog = temporary.resolve("sessions");
        ProductModelProfile profile = new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK,
                "fixture", "off", 1_024, ProductModelProfile.OutputBudgetMode.FIXED);
        ProductSessionStore published = new ProductSessionStore(catalog, workspace, profile);
        ProductArtifactIngressStore ingress = new ProductArtifactIngressStore(stateFile, workspace,
                Clock.fixed(NOW, ZoneOffset.UTC), published::matchesArtifactBranch);
        ProductSessionStore sessions = new ProductSessionStore(catalog, workspace, profile, Optional.of(ingress));
        SessionId source = SessionId.of("artifact-source");
        SessionId target = SessionId.of("branch-?");
        sessions.prepare(source);
        byte[] content = "Inherited user attachment".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(content);
        AppProtocol.ProductArtifactStageResult artifact = ingress.stage(stage("", "pasted-text",
                AppProtocol.ProductArtifactScope.SESSION, source.value(), "attachment", "text/plain",
                content, digest, 0, content));
        AgentMessage user = AgentMessage.builder(MessageId.of("user"), MessageRole.USER)
            .text("Read the attachment")
            .metadata(Map.of(ProductArtifactIngressStore.CONTEXT_METADATA, artifact.artifactUri() + "#" + digest))
            .build();
        sessions.append(source, 0, List.of(
                new SessionEntry(1, RunId.of("run"), user, NOW, Map.of()),
                new SessionEntry(2, RunId.of("run"),
                        AgentMessage.assistant(MessageId.of("assistant"), "Done", List.of()),
                        NOW.plusSeconds(1), Map.of()))).toCompletableFuture().join();
        sessions.fork(source, target);

        ProductArtifactIngressStore reopened = new ProductArtifactIngressStore(stateFile, workspace,
                Clock.fixed(NOW, ZoneOffset.UTC), published::matchesArtifactBranch);
        assertThat(reopened.resolveReference(artifact.artifactUri(), target.value()).sha256()).isEqualTo(digest);
        // The catalog branch is real; cleanup receives the same exact Session value as the Host.
        for (String other : List.of("branch-\uD800", "branch-\uD801", "branch-\uDC00")) {
            reopened.deleteSessionAuthorization(SessionId.of(other).value());
            assertThat(reopened.resolveReference(artifact.artifactUri(), target.value()).sha256()).isEqualTo(digest);
        }
        reopened.deleteSessionAuthorization(target.value());
        assertThatThrownBy(() -> reopened.resolveReference(artifact.artifactUri(), target.value()))
            .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("different Session");
        assertThat(reopened.resolveReference(artifact.artifactUri(), source.value()).sha256()).isEqualTo(digest);
    }

    @Test
    void coldBranchGrantsRetainExactSessionValuesAndRetireIndependently() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path stateFile = temporary.resolve("state/ui.json");
        Map<String, String> published = new java.util.LinkedHashMap<>();
        java.util.function.BiPredicate<String, String> isPublished =
                (sessionId, identity) -> identity.equals(published.get(sessionId));
        ProductArtifactIngressStore ingress = new ProductArtifactIngressStore(stateFile, workspace,
                Clock.fixed(NOW, ZoneOffset.UTC), isPublished);
        SessionId source = SessionId.of("artifact-source");
        byte[] content = "Retained branch attachment".getBytes(StandardCharsets.UTF_8);
        String digest = sha256(content);
        AppProtocol.ProductArtifactStageResult artifact = ingress.stage(stage("", "pasted-text",
                AppProtocol.ProductArtifactScope.SESSION, source.value(), "attachment", "text/plain",
                content, digest, 0, content));
        AgentMessage user = AgentMessage.builder(MessageId.of("user"), MessageRole.USER)
            .text("Read the attachment")
            .metadata(Map.of(ProductArtifactIngressStore.CONTEXT_METADATA, artifact.artifactUri() + "#" + digest))
            .build();
        List<AgentMessage> inherited = List.of(user,
                AgentMessage.assistant(MessageId.of("assistant"), "Done", List.of()));
        List<String> targets = List.of("branch-?", "branch-\uD800", "branch-\uD801", "branch-\uDC00", "分支-😀");
        for (String value : targets) {
            CodeSessionFork branch = new CodeSessionFork(source, SessionId.of(value), 2,
                    "deepseek", "fixture", "off", 1_024, NOW);
            ingress.inheritSessionArtifacts(branch, inherited);
            // The grant file cannot grant access before the original catalog publication fact.
            assertThatThrownBy(() -> ingress.resolveReference(artifact.artifactUri(), value))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("different Session");
            published.put(value, ProductArtifactIngressStore.branchIdentity(branch));
            ProductArtifactIngressStore reopened = new ProductArtifactIngressStore(stateFile, workspace,
                    Clock.fixed(NOW, ZoneOffset.UTC), isPublished);
            for (String existing : published.keySet()) {
                assertThat(reopened.resolveReference(artifact.artifactUri(), existing).sha256()).isEqualTo(digest);
            }
        }
        for (int index = 0; index < targets.size(); index++) {
            String retired = targets.get(index);
            ingress.deleteSessionAuthorization(retired);
            ProductArtifactIngressStore reopened = new ProductArtifactIngressStore(stateFile, workspace,
                    Clock.fixed(NOW, ZoneOffset.UTC), isPublished);
            for (int checked = 0; checked < targets.size(); checked++) {
                String target = targets.get(checked);
                if (checked <= index) {
                    assertThatThrownBy(() -> reopened.resolveReference(artifact.artifactUri(), target))
                        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("different Session");
                } else {
                    assertThat(reopened.resolveReference(artifact.artifactUri(), target).sha256()).isEqualTo(digest);
                }
            }
        }
        assertThat(ingress.resolveReference(artifact.artifactUri(), source.value()).sha256()).isEqualTo(digest);
    }

    @Test
    void previewTruncationPreservesCompleteSupplementaryCharacters() throws Exception {
        for (int prefixLength : List.of(2_046, 2_047)) {
            Path workspace = Files.createDirectory(temporary.resolve("preview-workspace-" + prefixLength));
            Path stateFile = temporary.resolve("preview-state-" + prefixLength + "/ui.json");
            ProductArtifactIngressStore store = store(workspace, stateFile, NOW);
            String prefix = "x".repeat(prefixLength);
            String symbol = "\uD83D\uDE80";
            byte[] content = (prefix + symbol + "tail").getBytes(StandardCharsets.UTF_8);

            var artifact = store.stage(stage("", "pasted-text", AppProtocol.ProductArtifactScope.DRAFT,
                    "", "preview", "text/plain", content, sha256(content), 0, content));

            assertThat(artifact.complete()).isTrue();
            assertThat(artifact.preview()).isEqualTo(prefixLength == 2_046 ? prefix + symbol : prefix);
            assertThat(StandardCharsets.UTF_8.newEncoder().canEncode(artifact.preview())).isTrue();
            var retained = store.read(new AppProtocol.ProductArtifactReadParams(artifact.artifactUri(),
                    0, 64 * 1_024)).orElseThrow();
            assertThat(Base64.getDecoder().decode(retained.data())).isEqualTo(content);
            assertThat(retained.sha256()).isEqualTo(sha256(content));
        }
    }

    private ProductArtifactIngressStore store(Path workspace, Path stateFile, Instant now) {
        return new ProductArtifactIngressStore(stateFile, workspace, Clock.fixed(now, ZoneOffset.UTC));
    }

    private static AppProtocol.ProductArtifactStageParams stage(String uploadId, String kind,
            AppProtocol.ProductArtifactScope scope, String sessionId, String label, String mediaType, byte[] complete,
            String digest, long offset, byte[] chunk) {
        return new AppProtocol.ProductArtifactStageParams(uploadId, kind, scope, sessionId, label, mediaType,
                complete.length, digest, offset, Base64.getEncoder().encodeToString(chunk));
    }

    private static String sha256(byte[] value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
    }
}
