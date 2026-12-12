package io.github.ohyusu.longo.producthost.session;

import java.nio.file.LinkOption;
import java.util.concurrent.CompletionException;
import java.util.stream.IntStream;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.context.ProductPromptDisplayProjection;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.session.file.FileSessionStore;
import io.github.ohyusu.longo.deepseek.DeepSeekChatCompletionsModel;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.appserver.session.CodeSessionFork;
import io.github.ohyusu.longo.appserver.session.CodeSessionForkModelProfile;
import io.github.ohyusu.longo.appserver.session.CodeSessionLineage;
import io.github.ohyusu.longo.appserver.session.CodeSessionCompletion;
import io.github.ohyusu.longo.appserver.session.CodeSessionContinuation;
import io.github.ohyusu.longo.appserver.session.CodeSessionSummary;
import io.github.ohyusu.longo.appserver.session.CodeSessionListPage;
import io.github.ohyusu.longo.appserver.session.CodeSessionListQuery;
import io.github.ohyusu.longo.appserver.session.CodeProjectSummary;
import io.github.ohyusu.longo.appserver.session.CodeProjectTaskSearchQuery;
import io.github.ohyusu.longo.appserver.session.CodeProjectTaskSearchResult;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptPage;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptItem;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductSessionStoreTest {
    private static final ProductModelProfile TEST_PROFILE =
            new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK, "deepseek-fixture", "max", 131_072, ProductModelProfile.OutputBudgetMode.FIXED);
    @TempDir
    Path root;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void exactSessionIdentitiesKeepIndependentPackagesAndTranscripts(boolean reverse) throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-exact-identities"));
        Path directory = root.resolve("sessions-exact-identities");
        List<SessionId> ids = new ArrayList<>(List.of(SessionId.of("exact-?"), SessionId.of("exact-" + (char) 0xd800),
                SessionId.of("exact-" + (char) 0xd801), SessionId.of("exact-" + (char) 0xdc00),
                SessionId.of("exact-" + Character.toString(0x1f600)),
                SessionId.of("x".repeat(159) + (char) 0xd800)));
        if (reverse) java.util.Collections.reverse(ids);
        ProductSessionStore catalog = catalog(directory, workspace);
        for (int index = 0; index < ids.size(); index++) {
            SessionId id = ids.get(index);
            String prompt = "Independent prompt " + index;
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> appendConversation(catalog, id, prompt));
        }
        for (SessionId id : ids) {
            Files.setLastModifiedTime(dataPath(directory, id), FileTime.from(Instant.parse("2026-08-10T00:00:00Z")));
        }

        ProductSessionStore reopened = catalog(directory, workspace);
        assertThat(reopened.sessions(10)).extracting(CodeSessionSummary::sessionId)
                .containsExactlyInAnyOrderElementsOf(ids);
        for (int index = 0; index < ids.size(); index++) {
            SessionId id = ids.get(index);
            assertThat(reopened.modelProfileForOpen(id)).isEqualTo(TEST_PROFILE);
            assertThat(reopened.page(SessionCursor.start(id), 10).toCompletableFuture().join().entries())
                    .containsExactlyElementsOf(entries("Independent prompt " + index));
            assertThat(reopened.transcript(id, -1, 0, 10).orElseThrow().items().get(0).content())
                    .isEqualTo("Independent prompt " + index);
        }
        List<SessionId> paged = new ArrayList<>();
        String cursor = "";
        do {
            CodeSessionListPage page = reopened.sessionPage(new CodeSessionListQuery(1, false, cursor));
            paged.addAll(page.sessions().stream().map(CodeSessionSummary::sessionId).toList());
            assertThat(paged).hasSizeLessThanOrEqualTo(ids.size());
            cursor = page.nextCursor();
        } while (!cursor.isEmpty());
        assertThat(paged).containsExactlyElementsOf(ids.stream()
                .sorted(java.util.Comparator.comparing(SessionId::value)).toList());

        reopened.deleteTask(ids.get(0));
        assertThat(reopened.transcript(ids.get(0), -1, 0, 10)).isEmpty();
        assertThat(reopened.sessions(10)).extracting(CodeSessionSummary::sessionId)
                .containsExactlyInAnyOrderElementsOf(ids.subList(1, ids.size()));
    }

    @Test
    void sessionDirectoryCursorKeepsAnIdentityContainingANewline() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-exact-cursor"));
        Path directory = root.resolve("sessions-exact-cursor");
        ProductSessionStore catalog = catalog(directory, workspace);
        SessionId first = SessionId.of("page\nboundary");
        SessionId second = SessionId.of("other-page");
        appendConversation(catalog, first, "First page");
        appendConversation(catalog, second, "Second page");
        Files.setLastModifiedTime(dataPath(directory, first), FileTime.from(Instant.parse("2026-08-10T00:00:00Z")));
        Files.setLastModifiedTime(dataPath(directory, second), FileTime.from(Instant.parse("2026-08-09T00:00:00Z")));
        CodeSessionListPage page = catalog.sessionPage(new CodeSessionListQuery(1, false, ""));
        assertThat(page.sessions()).extracting(CodeSessionSummary::sessionId).containsExactly(first);
        assertThat(page.nextCursor()).isNotEmpty();
        CodeSessionListPage next = org.junit.jupiter.api.Assertions.assertDoesNotThrow(
                () -> catalog.sessionPage(new CodeSessionListQuery(1, false, page.nextCursor())));
        assertThat(next.sessions()).extracting(CodeSessionSummary::sessionId).containsExactly(second);
        assertThat(next.nextCursor()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "null", "missing-field", "unknown-field", "invalid-mode", "invalid-type"})
    void missingOrInvalidCreationProfileNeverBecomesTheCurrentSelection(String invalidProfile) throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-invalid-creation-profile"));
        Path sessions = root.resolve("sessions-invalid-creation-profile");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId source = SessionId.of("creation-profile-source");
        SessionId target = SessionId.of("creation-profile-target");
        appendConversation(catalog, source, "Keep the original fork profile authoritative");
        catalog.fork(source, target, CodeSessionForkModelProfile.INHERIT);
        catalog.prepare(target, new ProductModelProfile(TEST_PROFILE.provider(), "later-model", "high", 65_536,
                ProductModelProfile.OutputBudgetMode.PROVIDER_MANAGED));
        Path metadata = metadataPath(sessions, target);
        byte[] journal = Files.readAllBytes(dataPath(sessions, target));
        var mapper = tools.jackson.databind.json.JsonMapper.builder().build();
        var document = (tools.jackson.databind.node.ObjectNode) mapper.readTree(Files.readAllBytes(metadata));
        var creation = (tools.jackson.databind.node.ObjectNode) document.get("creationModelProfile");
        assertThat(creation).isNotNull();
        switch (invalidProfile) {
            case "missing" -> document.remove("creationModelProfile");
            case "null" -> document.putNull("creationModelProfile");
            case "missing-field" -> creation.remove("provider");
            case "unknown-field" -> creation.put("inferred", true);
            case "invalid-mode" -> creation.put("outputBudgetMode", "INFER");
            case "invalid-type" -> creation.put("maxOutputTokens", "65536");
            default -> throw new AssertionError(invalidProfile);
        }
        byte[] changed = mapper.writeValueAsBytes(document);
        Files.write(metadata, changed);

        ProductSessionStore reopened = catalog(sessions, workspace);
        assertThatThrownBy(() -> reopened.fork(source, target, CodeSessionForkModelProfile.INHERIT))
                .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
                .extracting("reasonCode").isEqualTo("session.catalog-metadata-invalid");
        assertThat(Files.readAllBytes(metadata)).containsExactly(changed);
        assertThat(Files.readAllBytes(dataPath(sessions, target))).containsExactly(journal);
    }

    @ParameterizedTest
    @EnumSource(ProductModelProfile.OutputBudgetMode.class)
    void forkAndReopenKeepTheExplicitlySelectedBudgetMode(ProductModelProfile.OutputBudgetMode mode) throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-budget"));
        Path sessions = root.resolve("sessions-budget");
        ProductModelProfile sourceProfile = new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK,
                "deepseek-flash", "high", 384_000, mode);
        ProductModelProfile currentProfile = new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK,
                "deepseek-flash", "high", 384_000, mode == ProductModelProfile.OutputBudgetMode.FIXED
                ? ProductModelProfile.OutputBudgetMode.PROVIDER_MANAGED : ProductModelProfile.OutputBudgetMode.FIXED);
        ProductSessionStore original = new ProductSessionStore(sessions, workspace, sourceProfile);
        SessionId source = SessionId.of("budget-source");
        SessionId inherited = SessionId.of("budget-inherited");
        SessionId selected = SessionId.of("budget-current");
        appendConversation(original, source, "Preserve the selected output policy");
        byte[] sourceMetadata = Files.readAllBytes(metadataPath(sessions, source));
        ProductSessionStore restarted = new ProductSessionStore(sessions, workspace, currentProfile);

        restarted.fork(source, inherited, CodeSessionForkModelProfile.INHERIT);
        restarted.fork(source, selected, CodeSessionForkModelProfile.CURRENT);
        ProductSessionStore reopened = new ProductSessionStore(sessions, workspace, sourceProfile);

        assertThat(reopened.modelProfileForOpen(source)).isEqualTo(sourceProfile);
        assertThat(reopened.modelProfileForOpen(inherited)).isEqualTo(sourceProfile);
        assertThat(reopened.modelProfileForOpen(selected)).isEqualTo(currentProfile);
        assertThat(Files.readAllBytes(metadataPath(sessions, source))).containsExactly(sourceMetadata);
    }

    @Test
    void anExplicitBudgetModeChangeUsesTheExistingCompletedTurnSelectionBoundary() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-budget-select"));
        Path sessions = root.resolve("sessions-budget-select");
        ProductSessionStore store = catalog(sessions, workspace);
        SessionId session = SessionId.of("mode-selection");
        appendConversation(store, session, "Change the selected profile deliberately");
        ProductModelProfile selected = new ProductModelProfile(TEST_PROFILE.provider(), TEST_PROFILE.model(),
                TEST_PROFILE.reasoningEffort(), TEST_PROFILE.maxOutputTokens(), ProductModelProfile.OutputBudgetMode.PROVIDER_MANAGED);
        assertThat(store.prepare(session, selected)).isEqualTo(selected);
        assertThat(catalog(sessions, workspace).modelProfileForOpen(session)).isEqualTo(selected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "null", "unknown"})
    void missingOrInvalidStoredBudgetModeIsASchemaRejection(String invalidMode) throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-invalid-budget"));
        Path sessions = root.resolve("sessions-invalid-budget");
        SessionId session = SessionId.of("invalid-budget");
        catalog(sessions, workspace).prepare(session);
        Path metadata = metadataPath(sessions, session);
        String original = Files.readString(metadata);
        String field = "\"outputBudgetMode\":\"FIXED\"";
        assertThat(original).contains(field);
        String changed = switch (invalidMode) {
            case "missing" -> original.replace(field + ",", "");
            case "null" -> original.replace(field, "\"outputBudgetMode\":null");
            default -> original.replace(field, "\"outputBudgetMode\":\"INFER\"");
        };
        assertThat(changed).isNotEqualTo(original);
        Files.writeString(metadata, changed);
        assertThatThrownBy(() -> catalog(sessions, workspace).modelProfileForOpen(session))
                .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
                .extracting("reasonCode").isEqualTo("session.catalog-metadata-invalid");
        assertThat(Files.readString(metadata)).isEqualTo(changed);
    }

    @Test
    void cleanupTombstonesAreIsolatedAcrossWorkspacesSharingACatalog() throws Exception {
        Path directory = root.resolve("shared-tombstones");
        ProductSessionStore first = catalog(directory, Files.createDirectory(root.resolve("first-workspace")));
        ProductSessionStore second = catalog(directory, Files.createDirectory(root.resolve("second-workspace")));
        SessionId a = SessionId.of("delete-first");
        SessionId b = SessionId.of("delete-second");
        appendConversation(first, a, "First task");
        appendConversation(second, b, "Second task");
        first.deleteTask(a);
        second.deleteTask(b);
        assertThat(first.pendingTaskDeletions().sessionIds()).containsExactly(a);
        assertThat(second.pendingTaskDeletions().sessionIds()).containsExactly(b);
        first.completeTaskDeletion(first.pendingTaskDeletions());
        assertThat(second.pendingTaskDeletions().sessionIds()).containsExactly(b);
        second.completeTaskDeletion(second.pendingTaskDeletions());
        assertThat(first.pendingTaskDeletions().sessionIds()).isEmpty();
        assertThat(second.pendingTaskDeletions().sessionIds()).isEmpty();
    }

    @Test
    void transcriptMakesProgressAcrossOneLargeMultiToolProposal() throws Exception {
        ProductSessionStore store =
                catalog(root.resolve("large-tools"), Files.createDirectory(root.resolve("workspace-tools")));
        SessionId session = SessionId.of("large-tools");
        List<ToolCall> calls = IntStream
            .range(0, 20)
            .mapToObj(index -> new ToolCall(ToolCallId.of("large-call-" + index), "write_file",
                    "{\"payload\":\"" + "x".repeat(16_384 - 14) + "\"}"))
            .toList();
        List<SessionEntry> entries = new ArrayList<>();
        entries.add(entry(1, AgentMessage.user(MessageId.of("large-user"), "Write the files")));
        entries.add(entry(2, AgentMessage.assistant(MessageId.of("large-proposal"), "", calls)));
        store.append(session, 0, entries).toCompletableFuture().join();
        CodeSessionTranscriptPage tip = store.transcript(session, -1, 0, 1).orElseThrow();
        assertThat(tip.items())
            .singleElement()
            .satisfies(item -> {
                assertThat(item.toolCalls()).hasSize(20);
                assertThat(item
                    .toolCalls()
                    .stream()
                    .filter(call -> call.argumentsTruncated())
                    .count()).isEqualTo(18);
            });
        assertThat(tip.hasMore()).isTrue();
        assertThat(tip.nextBeforeSequence()).isEqualTo(2);
        for (int index = 0; index < calls.size(); index++) {
            ToolCall call = calls.get(index);
            entries.add(
                    entry(index + 3,
                            AgentMessage.tool(MessageId.of("large-result-" + index), call.id(), "done",
                                    ToolResultFact.from("write_file", ToolResult.success("done")), Map.of())));
        }
        entries.add(entry(23, AgentMessage.assistant(MessageId.of("large-final"), "Done", List.of())));
        store.append(session, 2, entries.subList(2, entries.size())).toCompletableFuture().join();
        CodeSessionTranscriptPage older = store.transcript(session, 23, 3, 1).orElseThrow();
        assertThat(older.items())
            .singleElement()
            .satisfies(item -> assertThat(item.sequence()).isEqualTo(2));
        assertThat(older.nextBeforeSequence()).isEqualTo(2);
        assertThat(store.transcript(session, 23, older.nextBeforeSequence(), 1).orElseThrow().items())
            .singleElement()
            .satisfies(item -> assertThat(item.sequence()).isEqualTo(1));
    }

    @Test
    void atomicallySelectsTheModelForACompletedSessionsNextRun() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-profile"));
        Path sessions = root.resolve("sessions-profile");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId sessionId = SessionId.of("selected-profile-session");
        ProductModelProfile flash =
                new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK, "deepseek-v4-flash", "max", 131_072, ProductModelProfile.OutputBudgetMode.FIXED);

        assertThat(catalog.prepare(sessionId, flash)).isEqualTo(flash);
        assertThat(catalog.modelProfileForOpen(sessionId)).isEqualTo(flash);
        appendConversation(catalog, sessionId, "Keep the task in one conversation");
        ProductToolExchangeCheckpointState checkpoint = new ProductToolExchangeCheckpointState(1, 1, 2, "a".repeat(64),
                List.of("assistant-fixture-1"), "model-specific checkpoint", 10_000, 4_000);
        assertThat(catalog.compareAndSetToolExchangeCheckpoint(sessionId, 0, checkpoint)).isTrue();
        ProductConversationCompactionState compaction = new ProductConversationCompactionState(1, 1, 2, "b".repeat(64),
                List.of("user-fixture-1"), "provider-neutral task handoff", 9_000, 3_000);
        assertThat(catalog.compareAndSetConversationCompaction(sessionId, 0, compaction)).isTrue();

        assertThat(catalog.prepare(sessionId, TEST_PROFILE)).isEqualTo(TEST_PROFILE);
        ProductSessionStore restarted = catalog(sessions, workspace);
        assertThat(restarted.modelProfileForOpen(sessionId)).isEqualTo(TEST_PROFILE);
        assertThat(restarted.toolExchangeCheckpoint(sessionId)).isEmpty();
        assertThat(restarted.conversationCompaction(sessionId)).contains(compaction);
    }

    @Test
    void rejectsModelSelectionAcrossAnIncompleteBoundary() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-incomplete-profile"));
        ProductSessionStore catalog = catalog(root.resolve("sessions-incomplete-profile"), workspace);
        SessionId sessionId = SessionId.of("incomplete-profile-session");
        ProductModelProfile flash =
                new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK, "deepseek-v4-flash", "max", 131_072, ProductModelProfile.OutputBudgetMode.FIXED);
        catalog.prepare(sessionId, flash);
        catalog
            .append(sessionId, 0,
                    List.of(
                            entry(1,
                                    AgentMessage.user(MessageId.of("incomplete-profile-user"),
                                            "Do not cross this boundary"))))
            .toCompletableFuture()
            .join();

        assertThatThrownBy(() -> catalog.prepare(sessionId, TEST_PROFILE))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("incomplete Session");
        assertThat(catalog.modelProfileForOpen(sessionId)).isEqualTo(flash);
    }

    @Test
    void atomicallyPersistsAndFencesTheProviderOnlyCheckpointSidecar() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-checkpoint"));
        Path sessions = root.resolve("sessions-checkpoint");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId sessionId = SessionId.of("checkpoint-session");
        catalog.prepare(sessionId);
        ProductToolExchangeCheckpointState first = new ProductToolExchangeCheckpointState(1, 1, 3, "a".repeat(64),
                List.of("assistant-1", "tool-1"), "frozen checkpoint", 10_000, 4_000);

        assertThat(catalog.compareAndSetToolExchangeCheckpoint(sessionId, 0, first)).isTrue();
        assertThat(catalog(sessions, workspace).toolExchangeCheckpoint(sessionId)).contains(first);
        assertThat(catalog.compareAndSetToolExchangeCheckpoint(sessionId, 0, first)).isFalse();

        ProductToolExchangeCheckpointState second = new ProductToolExchangeCheckpointState(1, 2, 5, "b".repeat(64),
                List.of("assistant-1", "tool-1", "assistant-2", "tool-2"), "updated frozen checkpoint", 14_000, 5_000);
        assertThat(catalog.compareAndSetToolExchangeCheckpoint(sessionId, 1, second)).isTrue();
        assertThat(catalog(sessions, workspace).toolExchangeCheckpoint(sessionId)).contains(second);
        assertThat(catalog.page(SessionCursor.start(sessionId), 10).toCompletableFuture().join().head().version()).isZero();
    }

    @Test
    void atomicallyPersistsAndFencesTheLosslessConversationCompactionSidecar() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-conversation-compaction"));
        Path sessions = root.resolve("sessions-conversation-compaction");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId sessionId = SessionId.of("conversation-compaction-session");
        catalog.prepare(sessionId);
        ProductConversationCompactionState first = new ProductConversationCompactionState(1, 1, 4, "c".repeat(64),
                List.of("user-1", "assistant-1"), "factual task handoff", 20_000, 5_000);

        assertThat(catalog.compareAndSetConversationCompaction(sessionId, 0, first)).isTrue();
        assertThat(catalog(sessions, workspace).conversationCompaction(sessionId)).contains(first);
        assertThat(catalog.compareAndSetConversationCompaction(sessionId, 0, first)).isFalse();

        ProductConversationCompactionState second = new ProductConversationCompactionState(1, 2, 8, "d".repeat(64),
                List.of("user-1", "assistant-1", "user-2", "assistant-2"), "updated factual task handoff", 28_000, 6_000);
        assertThat(catalog.compareAndSetConversationCompaction(sessionId, 1, second)).isTrue();
        assertThat(catalog(sessions, workspace).conversationCompaction(sessionId)).contains(second);
        assertThat(catalog.page(SessionCursor.start(sessionId), 10).toCompletableFuture().join().head().version()).isZero();
    }

    @Test
    void listsOnlyCommittedCurrentWorkspaceSessionsNewestFirst() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId older = SessionId.of("older-session");
        SessionId newer = SessionId.of("newer-session");
        SessionId orphan = SessionId.of("orphan-session");

        catalog.prepare(orphan);
        appendConversation(catalog, older, "Inspect the API\nwithout changing it");
        appendConversation(catalog, newer, "Fix the failing\u001b[31m integration test");
        Files.setLastModifiedTime(dataPath(sessions, older), FileTime.from(Instant.parse("2026-08-09T10:00:00Z")));
        Files.setLastModifiedTime(dataPath(sessions, newer), FileTime.from(Instant.parse("2026-08-09T11:00:00Z")));

        List<CodeSessionSummary> result = catalog(sessions, workspace).sessions(100);

        assertThat(result)
            .extracting(value -> value.sessionId().value())
            .containsExactly("newer-session", "older-session");
        assertThat(result)
            .extracting(CodeSessionSummary::title)
            .containsExactly("Fix the failing integration test", "Inspect the API without changing it");
        assertThat(result).extracting(CodeSessionSummary::messageCount).containsExactly(2L, 2L);
        assertThat(result).allSatisfy(summary -> {
            assertThat(summary.provider()).isEqualTo("deepseek");
            assertThat(summary.model()).isEqualTo("deepseek-fixture");
            assertThat(summary.reasoningEffort()).isEqualTo("max");
            assertThat(summary.maxOutputTokens()).isEqualTo(131_072);
            assertThat(summary.completion()).isEqualTo(CodeSessionCompletion.COMPLETED);
            assertThat(summary.continuation()).isEqualTo(CodeSessionContinuation.NORMAL);
        });
        assertThat(result.get(0).updatedAt()).isEqualTo(Instant.parse("2026-08-09T11:00:00Z"));
        assertThat(catalog.sessions(1)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {8, 9, 10})
    void startsASeparateCatalogGenerationWithoutParsingPreviousMetadata(int previousVersion) throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-new-catalog-generation"));
        Path sessions = root.resolve("sessions-new-catalog-generation");
        Path previousPackage = sessions.resolve("catalog-v" + previousVersion + "/sessions/legacy-package");
        Files.createDirectories(previousPackage);
        Files.setPosixFilePermissions(sessions, PosixFilePermissions.fromString("rwx------"));
        String previousMetadata = "{\"formatVersion\":" + previousVersion + "}";
        Files.writeString(previousPackage.resolve("metadata.json"), previousMetadata);

        ProductSessionStore catalog = catalog(sessions, workspace);

        assertThat(catalog.sessions(100)).isEmpty();
        assertThat(Files.readString(previousPackage.resolve("metadata.json"))).isEqualTo(previousMetadata);
        assertThat(sessions.resolve("catalog-v" + ProductSessionCatalogMetadata.FORMAT_VERSION + "/sessions")).isDirectory();
    }

    @Test
    void pagesTheCompleteTaskDirectoryWithAStableHostOwnedCursor() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-paged"));
        Path sessions = root.resolve("sessions-paged");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId newest = SessionId.of("task-newest");
        SessionId tiedFirst = SessionId.of("task-a");
        SessionId tiedSecond = SessionId.of("task-b");
        appendConversation(catalog, tiedSecond, "Second tied task");
        appendConversation(catalog, newest, "Newest task");
        appendConversation(catalog, tiedFirst, "First tied task");
        Files.setLastModifiedTime(dataPath(sessions, newest), FileTime.from(Instant.parse("2026-08-09T12:00:00Z")));
        Files.setLastModifiedTime(dataPath(sessions, tiedFirst), FileTime.from(Instant.parse("2026-08-09T11:00:00Z")));
        Files.setLastModifiedTime(dataPath(sessions, tiedSecond), FileTime.from(Instant.parse("2026-08-09T11:00:00Z")));

        CodeSessionListPage first = catalog(sessions, workspace).sessionPage(new CodeSessionListQuery(2, false, ""));

        assertThat(first.totalSessions()).isEqualTo(3);
        assertThat(first.nextCursor()).isNotEmpty();
        assertThat(first.sessions())
            .extracting(value -> value.sessionId().value())
            .containsExactly("task-newest", "task-a");

        CodeSessionListPage second =
                catalog(sessions, workspace).sessionPage(new CodeSessionListQuery(2, false, first.nextCursor()));

        assertThat(second.totalSessions()).isEqualTo(3);
        assertThat(second.nextCursor()).isEmpty();
        assertThat(second.sessions())
            .extracting(value -> value.sessionId().value())
            .containsExactly("task-b");
        assertThatThrownBy(() -> catalog(sessions, workspace)
            .sessionPage(new CodeSessionListQuery(2, false, "bm90LWFuLWlzc3VlZC1jdXJzb3I")))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .hasMessageContaining("cursor");
    }

    @Test
    void derivesABoundedCurrentProjectFirstTaskDirectoryFromCanonicalSessionMetadata() throws Exception {
        Path firstWorkspace = Files.createDirectory(root.resolve("first-project"));
        Path secondWorkspace = Files.createDirectory(root.resolve("second-project"));
        Path removedWorkspace = Files.createDirectory(root.resolve("removed-project"));
        Path emptyWorkspace = Files.createDirectory(root.resolve("empty-project"));
        Path sessions = root.resolve("sessions");
        SessionId firstOlder = SessionId.of("first-older");
        SessionId firstNewer = SessionId.of("first-newer");
        SessionId second = SessionId.of("second-task");
        SessionId removed = SessionId.of("removed-task");

        appendConversation(catalog(sessions, firstWorkspace), firstOlder, "Older first-project task");
        appendConversation(catalog(sessions, firstWorkspace), firstNewer, "Newer first-project task");
        appendConversation(catalog(sessions, secondWorkspace), second, "Second-project task");
        appendConversation(catalog(sessions, removedWorkspace), removed, "Removed temporary project task");
        Files.delete(removedWorkspace);
        Files.setLastModifiedTime(dataPath(sessions, firstOlder), FileTime.from(Instant.parse("2026-08-09T09:00:00Z")));
        Files.setLastModifiedTime(dataPath(sessions, firstNewer), FileTime.from(Instant.parse("2026-08-09T10:00:00Z")));
        Files.setLastModifiedTime(dataPath(sessions, second), FileTime.from(Instant.parse("2026-08-09T11:00:00Z")));

        List<CodeProjectSummary> result = catalog(sessions, firstWorkspace).projects(10, 1);

        assertThat(result).extracting(CodeProjectSummary::name).containsExactly("first-project", "second-project");
        assertThat(result.get(0).workspacePath()).isEqualTo(firstWorkspace.toRealPath().toString());
        assertThat(result.get(0).sessions()).extracting(CodeSessionSummary::title).containsExactly(
                "Newer first-project task");
        assertThat(result.get(1).sessions()).extracting(CodeSessionSummary::title).containsExactly(
                "Second-project task");
        assertThat(dataPath(sessions, removed)).exists();
        assertThat(catalog(sessions, firstWorkspace)
            .searchProjectTasks(new CodeProjectTaskSearchQuery("removed temporary", 10, false))
            .matches())
            .isEmpty();

        List<CodeProjectSummary> emptyCurrent = catalog(sessions, emptyWorkspace).projects(1, 1);
        assertThat(emptyCurrent).hasSize(1);
        assertThat(emptyCurrent.get(0).workspacePath()).isEqualTo(emptyWorkspace.toRealPath().toString());
        assertThat(emptyCurrent.get(0).sessions()).isEmpty();
        assertThatThrownBy(() -> catalog(sessions, firstWorkspace).projects(33, 1))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> catalog(sessions, firstWorkspace).projects(1, 13))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void searchesExactTasksAcrossProjectsWithoutOpeningOrSwitchingAWorkspace() throws Exception {
        Path current = Files.createDirectory(root.resolve("orders-project"));
        Path other = Files.createDirectory(root.resolve("durable-project"));
        Path sessions = root.resolve("search-sessions");
        SessionId newest = SessionId.of("task-orders");
        SessionId durable = SessionId.of("task-durable");
        SessionId archived = SessionId.of("task-archived");
        appendConversation(catalog(sessions, current), newest, "Fix order retry semantics");
        appendConversation(catalog(sessions, other), durable, "Review Durable recovery boundary");
        appendConversation(catalog(sessions, other), archived, "Archived Durable experiment");
        catalog(sessions, other).archive(archived, true);
        Files.setLastModifiedTime(dataPath(sessions, newest), FileTime.from(Instant.parse("2026-08-09T12:00:00Z")));
        Files.setLastModifiedTime(dataPath(sessions, durable), FileTime.from(Instant.parse("2026-08-09T11:00:00Z")));
        Files.setLastModifiedTime(dataPath(sessions, archived), FileTime.from(Instant.parse("2026-08-09T10:00:00Z")));

        ProductSessionStore restarted = catalog(sessions, current);
        CodeProjectTaskSearchResult exact =
                restarted.searchProjectTasks(new CodeProjectTaskSearchQuery("ＤＵＲＡＢＬＥ", 10, false));

        assertThat(exact.totalMatches()).isEqualTo(1);
        assertThat(exact.truncated()).isFalse();
        assertThat(exact.matches())
            .singleElement()
            .satisfies(match -> {
                assertThat(match.workspacePath()).isEqualTo(other.toRealPath().toString());
                assertThat(match.projectName()).isEqualTo("durable-project");
                assertThat(match.session().sessionId()).isEqualTo(durable);
            });

        CodeProjectTaskSearchResult bounded =
                restarted.searchProjectTasks(new CodeProjectTaskSearchQuery("project", 1, false));
        assertThat(bounded.matches()).hasSize(1);
        assertThat(bounded.totalMatches()).isEqualTo(2);
        assertThat(bounded.truncated()).isTrue();
        assertThat(bounded.matches().get(0).session().sessionId()).isEqualTo(newest);

        String exactPath = other.toRealPath().toString();
        CodeProjectTaskSearchResult scoped = restarted.searchProjectTasks(
                new CodeProjectTaskSearchQuery("project", 1, false, java.util.Optional.of(exactPath)));
        assertThat(scoped.totalMatches()).isOne();
        assertThat(scoped.truncated()).isFalse();
        assertThat(scoped.matches().get(0).session().sessionId()).isEqualTo(durable);
        assertThat(restarted.searchProjectTasks(new CodeProjectTaskSearchQuery("project", 1, false,
                java.util.Optional.of(exactPath + "-copy"))).matches()).isEmpty();

        CodeProjectTaskSearchResult archivedOnly =
                restarted.searchProjectTasks(new CodeProjectTaskSearchQuery("durable", 10, true));
        assertThat(archivedOnly.matches())
            .extracting(match -> match.session().sessionId())
            .containsExactly(archived);
    }

    @Test
    void derivesReadableFallbackAndPersistsUserRenameAcrossHosts() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        SessionId sessionId = SessionId.of("renamed-session");
        ProductSessionStore first = catalog(sessions, workspace);
        appendConversation(first, sessionId,
                """
                # Task

                `Calculator.add(2, 3)` returns the wrong value
                """);

        assertThat(first.sessions(10).get(0).title()).isEqualTo("Calculator.add(2, 3) returns the wr…");
        assertThat(first.rename(sessionId, "  修复计算器  \n 回归测试  "))
            .get()
            .extracting(CodeSessionSummary::title)
            .isEqualTo("修复计算器 回归测试");

        ProductSessionStore fresh = catalog(sessions, workspace);
        assertThat(fresh.sessions(10).get(0).title()).isEqualTo("修复计算器 回归测试");
        assertThat(Files.readString(titlePath(sessions, sessionId))).contains("\"source\":\"USER\"");
        assertThat(fresh.rename(SessionId.of("missing-session"), "No state")).isEmpty();
        assertThat(Files.exists(packagePath(sessions, SessionId.of("missing-session")))).isFalse();
    }

    @Test
    void generatedTitleUsesVisibleUserTextAndCannotOverwriteAManualRename() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-generated-title-v2"));
        Path sessions = root.resolve("sessions-generated-title-v2");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId sessionId = SessionId.of("generated-title-v2");
        LinkedHashMap<String, String> metadata = new LinkedHashMap<>();
        ProductPromptDisplayProjection.attach(metadata,
                new AppProtocol.ProductPromptSubmission(1,
                        List.of(
                                new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT,
                                        "优化中文任务标题与侧栏体验", "", "", "", Map.of())), List.of(), Map.of()));
        catalog.prepare(sessionId);
        catalog
            .append(sessionId, 0,
                    List.of(entry(1,
                                    AgentMessage
                                        .builder(MessageId.of("generated-title-user"), MessageRole.USER)
                                        .text("INTERNAL ENGLISH TASK WRAPPER THAT MUST NOT NAME THE SESSION")
                                        .metadata(metadata)
                                        .build()),
                            entry(2, AgentMessage.assistant(MessageId.of("generated-title-answer"), "done", List.of()))))
            .toCompletableFuture()
            .join();

        ProductSessionStore.TitleGenerationSeed seed = catalog.titleGenerationSeed(sessionId).orElseThrow();
        assertThat(seed.input()).isEqualTo("优化中文任务标题与侧栏体验");
        assertThat(seed.provisionalTitle()).isEqualTo("优化中文任务标题与侧栏体验");
        assertThat(catalog.compareAndSetGeneratedTitle(sessionId, seed.provisionalTitle(), "“整理编码任务标题。”")).isTrue();
        assertThat(catalog.sessions(10)).extracting(CodeSessionSummary::title).containsExactly("整理编码任务标题");
        assertThat(Files.readString(titlePath(sessions, sessionId)))
            .contains("\"formatVersion\":2", "\"source\":\"GENERATED\"");

        assertThat(catalog.rename(sessionId, "用户指定标题")).isPresent();
        assertThat(catalog.compareAndSetGeneratedTitle(sessionId, seed.provisionalTitle(), "延迟生成标题")).isFalse();
        assertThat(catalog.sessions(10)).extracting(CodeSessionSummary::title).containsExactly("用户指定标题");
    }

    @Test
    void archivesAndRestoresWithoutDeletingHistoryOrAllowingArchivedRunAdmission() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        SessionId sessionId = SessionId.of("archived-session");
        ProductSessionStore first = catalog(sessions, workspace);
        appendConversation(first, sessionId, "Keep the completed task for later");
        byte[] journal = Files.readAllBytes(dataPath(sessions, sessionId));

        assertThat(first.archive(sessionId, true)).isTrue();
        assertThat(first.sessions(10)).isEmpty();
        assertThat(first.sessions(10, true)).extracting(CodeSessionSummary::sessionId).containsExactly(sessionId);
        String archivedAtField = "\"archivedAt\"";
        assertThat(Files.readString(archivePath(sessions, sessionId))).contains("\"formatVersion\":1", archivedAtField);
        assertThatThrownBy(() -> first.prepareForRun(sessionId, CodeRunIntent.NORMAL))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("restored");
        assertThat(Files.readAllBytes(dataPath(sessions, sessionId))).isEqualTo(journal);

        ProductSessionStore fresh = catalog(sessions, workspace);
        assertThat(fresh.archive(sessionId, false)).isTrue();
        assertThat(fresh.sessions(10)).extracting(CodeSessionSummary::sessionId).containsExactly(sessionId);
        assertThat(fresh.sessions(10, true)).isEmpty();
        assertThat(Files.exists(archivePath(sessions, sessionId))).isFalse();
        assertThat(fresh.prepareForRun(sessionId, CodeRunIntent.NORMAL)).isEqualTo(TEST_PROFILE);
        assertThat(fresh.archive(SessionId.of("missing-archive"), true)).isFalse();
    }

    @Test
    void permanentlyDeletesOneCommittedSessionWithoutTouchingSiblingHistory() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("delete-workspace"));
        Path sessions = root.resolve("delete-sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId deleted = SessionId.of("deleted-session");
        SessionId sibling = SessionId.of("retained-session");
        appendConversation(catalog, deleted, "Delete this task");
        appendConversation(catalog, sibling, "Keep this task");

        assertThat(catalog.deleteTask(deleted).sessionIds()).containsExactly(deleted);
        assertThat(catalog.deleteTask(deleted).sessionIds()).isEmpty();
        assertThat(Files.exists(packagePath(sessions, deleted))).isFalse();
        assertThat(catalog.transcript(deleted, -1, 0, 20)).isEmpty();
        assertThat(catalog.transcript(sibling, -1, 0, 20)).isPresent();
    }

    @Test
    void doesNotConfirmDeletionWhenCleanupTombstoneDirectoryCannotBeSynchronized() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("delete-sync-workspace"));
        Path sessions = root.resolve("delete-sync-sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId deleted = SessionId.of("deleted-sync-session");
        appendConversation(catalog, deleted, "Keep cleanup recoverable until it is confirmed");
        Path staging = sessions.resolve("catalog-v" + ProductSessionCatalogMetadata.FORMAT_VERSION + "/staging");
        Assumptions.assumeTrue(Files.getFileStore(staging).supportsFileAttributeView("posix"));
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(staging);
        try {
            // Rename needs write and search permission; opening the directory to synchronize it needs read.
            Files.setPosixFilePermissions(staging, PosixFilePermissions.fromString("-wx------"));
            Assumptions.assumeFalse(Files.isReadable(staging),
                    "The current user bypasses directory read permissions");
            assertThatThrownBy(() -> catalog.deleteTask(deleted))
                .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
                .extracting("reasonCode")
                .isEqualTo("session.catalog-commit-uncertain");
        } finally {
            Files.setPosixFilePermissions(staging, permissions);
        }

        assertThat(Files.exists(packagePath(sessions, deleted))).isFalse();
        ProductSessionStore restarted = catalog(sessions, workspace);
        assertThat(restarted.transcript(deleted, -1, 0, 20)).isEmpty();
        ProductSessionStore.TaskDeletion pending = restarted.pendingTaskDeletions();
        assertThat(pending.sessionIds()).containsExactly(deleted);
        restarted.completeTaskDeletion(pending);
        assertThat(restarted.pendingTaskDeletions().sessionIds()).isEmpty();
    }

    @Test
    void interruptedCleanupDoesNotBlockOtherTasksOrReleaseAnUnidentifiedGeneration() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("cleanup-workspace"));
        Path sessions = root.resolve("cleanup-sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId old = SessionId.of("legacy-deletion");
        SessionId sibling = SessionId.of("other-deletion");
        appendConversation(catalog, old, "Legacy cleanup");
        appendConversation(catalog, sibling, "New cleanup");
        catalog.deleteTask(old);
        Path staging = sessions.resolve("catalog-v" + ProductSessionCatalogMetadata.FORMAT_VERSION + "/staging");
        Path legacy;
        try (var paths = Files.newDirectoryStream(staging, "delete-*")) {
            legacy = paths.iterator().next();
        }
        Files.delete(legacy.resolve("metadata.json"));
        Path partial = Files.createDirectory(staging.resolve("purge-" + java.util.UUID.randomUUID()));
        Files.writeString(partial.resolve("remaining"), "interrupted");
        ProductSessionStore restarted = catalog(sessions, workspace);
        restarted.deleteTask(sibling);
        assertThat(restarted.pendingTaskDeletions().sessionIds()).containsExactly(sibling);
        restarted.completeTaskDeletion(restarted.pendingTaskDeletions());
        assertThat(restarted.pendingTaskDeletions().sessionIds()).isEmpty();
        assertThat(partial).doesNotExist();
        assertThat(legacy).isDirectory();
        assertThatThrownBy(() -> appendConversation(restarted, old, "Another generation"))
                .hasMessageContaining("cleanup");
    }

    @Test
    void retainsAndCompletesDeletionCleanupAcrossStoreRestart() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("delete-cleanup-workspace"));
        Path sessions = root.resolve("delete-cleanup-sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId deleted = SessionId.of("deleted-cleanup-session");
        appendConversation(catalog, deleted, "Delete and recover cleanup");

        ProductSessionStore.TaskDeletion deletion = catalog.deleteTask(deleted);
        ProductSessionStore restarted = catalog(sessions, workspace);

        assertThat(restarted.pendingTaskDeletions().sessionIds()).containsExactly(deleted);
        restarted.completeTaskDeletion(deletion);
        assertThat(restarted.pendingTaskDeletions().sessionIds()).isEmpty();
        try (var staged = Files.list(sessions.resolve("catalog-v" + ProductSessionCatalogMetadata.FORMAT_VERSION + "/staging"))) {
            assertThat(staged).isEmpty();
        }
    }

    @Test
    void persistsAnImmutableWorktreeBindingAndReleasesAnEmptyReservationOnDelete() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("environment-workspace"));
        Path worktree = Files.createDirectory(root.resolve("environment-worktree"));
        Path otherWorktree = Files.createDirectory(root.resolve("environment-other-worktree"));
        Path sessions = root.resolve("environment-sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId sessionId = SessionId.of("worktree-environment-session");
        ProductExecutionEnvironment environment = ProductExecutionEnvironment.worktree(worktree, sessionId);

        assertThat(catalog.bindExecutionEnvironment(sessionId, environment)).isEqualTo(TEST_PROFILE);
        assertThat(catalog.bindExecutionEnvironment(sessionId, environment)).isEqualTo(TEST_PROFILE);
        assertThat(catalog(sessions, workspace).executionEnvironment(sessionId)).isEqualTo(environment);
        assertThatThrownBy(() -> catalog.bindExecutionEnvironment(sessionId,
                ProductExecutionEnvironment.worktree(otherWorktree, sessionId)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("immutable");

        ProductSessionStore.TaskDeletion deletion = catalog.deleteTask(sessionId);
        assertThat(deletion.sessionIds()).containsExactly(sessionId);
        assertThat(deletion.releasedExecutionEnvironments()).containsExactly(environment);
        assertThat(catalog.deleteTask(sessionId).sessionIds()).isEmpty();
    }

    @Test
    void refusesToDeleteASourceSessionWhileItsBranchIsRetained() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("delete-lineage-workspace"));
        Path sessions = root.resolve("delete-lineage-sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId source = SessionId.of("delete-lineage-source");
        SessionId branch = SessionId.of("delete-lineage-branch");
        appendConversation(catalog, source, "Keep lineage valid");
        catalog.fork(source, branch);

        assertThatThrownBy(() -> catalog.deleteTask(source))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .extracting("reasonCode")
            .isEqualTo("session.delete-has-descendants");
        assertThat(catalog.transcript(source, -1, 0, 20)).isPresent();
        assertThat(catalog.transcript(branch, -1, 0, 20)).isPresent();
    }

    @Test
    void deletesEveryAutomaticRecoveryGenerationAsOneLogicalTask() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("delete-recovery-workspace"));
        Path sessions = root.resolve("delete-recovery-sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId source = SessionId.of("delete-recovery-source");
        SessionId firstRecovery = SessionId.of("delete-recovery-first");
        SessionId secondRecovery = SessionId.of("delete-recovery-second");
        catalog.prepare(source);
        catalog
            .append(source, 0,
                    List.of(entry(1, AgentMessage.user(MessageId.of("delete-recovery-user"), "Recover this task"))))
            .toCompletableFuture()
            .join();
        catalog.recover(source, firstRecovery, CodeSessionForkModelProfile.INHERIT);
        catalog
            .append(firstRecovery, 1,
                    List.of(
                            entry(2,
                                    AgentMessage.user(MessageId.of("delete-recovery-user-2"),
                                            "Recovery remained incomplete"))))
            .toCompletableFuture()
            .join();
        catalog.recover(firstRecovery, secondRecovery, CodeSessionForkModelProfile.INHERIT);

        assertThat(catalog.deleteTask(firstRecovery).sessionIds()).containsExactly(secondRecovery, firstRecovery, source);
        assertThat(catalog.transcript(source, -1, 0, 20)).isEmpty();
        assertThat(catalog.transcript(firstRecovery, -1, 0, 20)).isEmpty();
        assertThat(catalog.transcript(secondRecovery, -1, 0, 20)).isEmpty();
    }

    @Test
    void failsClosedForCorruptArchiveMetadata() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId sessionId = SessionId.of("corrupt-archive");
        appendConversation(catalog, sessionId, "Retain exact archive state");
        catalog.archive(sessionId, true);
        String corruptArchive = "{\"formatVersion\":1,\"archivedAt\":\"not-an-instant\"}";
        Files.writeString(archivePath(sessions, sessionId), corruptArchive);

        assertThatThrownBy(() -> catalog.sessions(10, true))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .extracting("reasonCode")
            .isEqualTo("session.archive-invalid");
    }

    @Test
    void failsClosedForCorruptUserTitleMetadata() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId corrupt = SessionId.of("corrupt-title");
        appendConversation(catalog, corrupt, "Original title");
        catalog.rename(corrupt, "Accepted title");
        Files.writeString(titlePath(sessions, corrupt),
                "{\"formatVersion\":1,\"title\":\"unsafe\\u202Etitle\"," + "\"source\":\"USER\","
                + "\"updatedAt\":\"2026-08-09T09:00:00Z\"}");

        assertThatThrownBy(() -> catalog.sessions(10))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .extracting("reasonCode")
            .isEqualTo("session.title-invalid");
    }

    @Test
    void rejectsRetiredGeneratedTitleMetadata() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-generated-title"));
        Path sessions = root.resolve("sessions-generated-title");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId sessionId = SessionId.of("legacy-generated-title");
        appendConversation(catalog, sessionId, "Canonical transcript title");
        Files.writeString(titlePath(sessions, sessionId),
                "{\"formatVersion\":1,\"title\":\"Stale generated title\"," + "\"source\":\"GENERATED\","
                + "\"updatedAt\":\"2026-08-09T09:00:00Z\"}");
        Assumptions.assumeTrue(workspace.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Files.setPosixFilePermissions(titlePath(sessions, sessionId),
                Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));

        assertThatThrownBy(() -> catalog.sessions(10))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .extracting("reasonCode")
            .isEqualTo("session.title-invalid");
    }

    @Test
    void findsOnlyTheExactCanonicalCommittedUserOccurrence() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        ProductSessionStore catalog = catalog(root.resolve("sessions"), workspace);
        SessionId sessionId = SessionId.of("task-admission-reconcile");
        appendConversation(catalog, sessionId, "Commit this task exactly");

        var occurrence = catalog.committedInput(sessionId, MessageId.of("user-fixture-1"));

        assertThat(occurrence).isPresent();
        assertThat(occurrence.orElseThrow().runId()).isEqualTo(RunId.of("run-fixture"));
        assertThat(occurrence.orElseThrow().message().requireTextOnly()).isEqualTo("Commit this task exactly");
        assertThatThrownBy(() -> catalog.committedInput(sessionId, MessageId.of("assistant-fixture-1")))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .hasMessageContaining("not one unique USER occurrence");
        assertThat(catalog.committedInput(sessionId, MessageId.of("missing-input"))).isEmpty();
    }

    @Test
    void resolvesTheRunStartingInputWhenTheSameRunContainsLaterUserGuidance() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-run-input"));
        ProductSessionStore catalog = catalog(root.resolve("sessions-run-input"), workspace);
        SessionId sessionId = SessionId.of("run-input-with-guidance");
        RunId runId = RunId.of("run-transcript-fixture");
        catalog.prepare(sessionId);
        catalog
            .append(sessionId, 0,
                    List.of(entry(1, AgentMessage.user(MessageId.of("starting-input"), "Start the task")),
                            entry(2,
                                    AgentMessage.assistant(MessageId.of("assistant-before-guidance"), "Working",
                                            List.of())),
                            entry(3, AgentMessage.user(MessageId.of("runtime-guidance"), "Prioritize the tests"))))
            .toCompletableFuture()
            .join();

        var occurrence = catalog.committedRunInput(sessionId, runId);

        assertThat(occurrence).isPresent();
        assertThat(occurrence.orElseThrow().message().id()).isEqualTo(MessageId.of("starting-input"));
        assertThat(occurrence.orElseThrow().message().requireTextOnly()).isEqualTo("Start the task");
    }

    @Test
    void classifiesIncompleteTailsAndPreservesThemInARecoveryBranch() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId source = SessionId.of("interrupted-source");
        SessionId recovery = SessionId.of("interrupted-recovery");
        catalog.prepare(source);
        catalog
            .append(source, 0,
                    List.of(entry(1, AgentMessage.user(MessageId.of("interrupted-user"), "Finish the product change"))))
            .toCompletableFuture()
            .join();

        CodeSessionSummary sourceSummary = catalog.sessions(100).get(0);
        assertThat(sourceSummary.sessionId()).isEqualTo(source);
        assertThat(sourceSummary.completion()).isEqualTo(CodeSessionCompletion.INCOMPLETE);
        assertThat(sourceSummary.continuation()).isEqualTo(CodeSessionContinuation.RECOVERY_REQUIRED);

        assertThatThrownBy(() -> catalog.fork(source, SessionId.of("unsafe-ordinary-branch")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("cannot be forked normally");

        CodeSessionFork fork = catalog.recover(source, recovery, CodeSessionForkModelProfile.INHERIT);

        assertThat(fork.sourceVersion()).isEqualTo(1);
        assertThat(catalog(sessions, workspace).recover(source, recovery, CodeSessionForkModelProfile.INHERIT)).isEqualTo(
                fork);
        assertThat(catalog.page(SessionCursor.start(recovery), 10).toCompletableFuture().join().entries())
            .extracting(value -> value.message().requireTextOnly())
            .containsExactly("Finish the product change");
        CodeSessionSummary freshRecovery =
                catalog
            .sessions(100)
            .stream()
            .filter(value -> value.sessionId().equals(recovery))
            .findFirst()
            .orElseThrow();
        assertThat(catalog.sessions(100)).extracting(CodeSessionSummary::sessionId).containsExactly(recovery);
        assertThat(freshRecovery.completion()).isEqualTo(CodeSessionCompletion.INCOMPLETE);
        assertThat(freshRecovery.continuation()).isEqualTo(CodeSessionContinuation.RECOVERY);

        catalog
            .append(recovery, 1,
                    List.of(entry(2,
                                    AgentMessage.user(MessageId.of("recovery-user"),
                                            "Inspect observed facts, then continue safely")),
                            entry(3,
                                    AgentMessage.assistant(MessageId.of("recovery-assistant"), "Recovered and verified",
                                            List.of()))))
            .toCompletableFuture()
            .join();

        CodeSessionSummary completedRecovery =
                catalog
            .sessions(100)
            .stream()
            .filter(value -> value.sessionId().equals(recovery))
            .findFirst()
            .orElseThrow();
        assertThat(completedRecovery.completion()).isEqualTo(CodeSessionCompletion.COMPLETED);
        assertThat(completedRecovery.continuation()).isEqualTo(CodeSessionContinuation.NORMAL);
        CodeSessionSummary preservedSource = catalog
            .lineage(recovery, 10)
            .orElseThrow()
            .sessions()
            .stream()
            .filter(value -> value.sessionId().equals(source))
            .findFirst()
            .orElseThrow();
        assertThat(preservedSource.completion()).isEqualTo(CodeSessionCompletion.INCOMPLETE);
        assertThat(preservedSource.continuation()).isEqualTo(CodeSessionContinuation.RECOVERY_REQUIRED);

        SessionId replacement = SessionId.of("interrupted-recovery-replacement");
        assertThatThrownBy(() -> catalog.recover(source, replacement, CodeSessionForkModelProfile.INHERIT))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("already has a recovery target");
        assertThat(catalog.sessions(100)).extracting(CodeSessionSummary::sessionId).containsExactly(recovery);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void retainsTheVisibleTaskTitleWhenRecoveringAnInterruptedSession(boolean withoutTitleSidecar) throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path directory = root.resolve("sessions");
        SessionId source = SessionId.of("interrupted");
        SessionId target = SessionId.of("recovered");
        ProductSessionStore catalog = catalog(directory, workspace);
        catalog.append(source, 0, List.of(entry(1, AgentMessage.user(MessageId.of("start"), "Original objective"))))
                .toCompletableFuture().join();
        catalog.rename(source, "Release checklist").orElseThrow();
        catalog.recover(source, target, CodeSessionForkModelProfile.INHERIT);

        if (withoutTitleSidecar) {
            Files.deleteIfExists(dataPath(directory, target).getParent().resolve("title.json"));
        } else {
            assertThat(dataPath(directory, target).getParent().resolve("title.json")).exists();
        }
        ProductSessionStore reopened = catalog(directory, workspace);
        assertThat(reopened.lineage(target, 10).orElseThrow().sessions()).extracting(CodeSessionSummary::title)
                .containsExactly("Release checklist", "Release checklist");
        assertThat(reopened.titleGenerationSeed(target)).isEmpty();
        assertThat(reopened.compareAndSetGeneratedTitle(target, "Original objective", "New generated name")).isFalse();
        assertThat(reopened.searchProjectTasks(new CodeProjectTaskSearchQuery("Release checklist", 10, false)).matches())
                .singleElement().satisfies(match -> assertThat(match.session().sessionId()).isEqualTo(target));
        assertThat(reopened.sessions(10)).singleElement().satisfies(summary -> {
            assertThat(summary.sessionId()).isEqualTo(target);
            assertThat(summary.title()).isEqualTo("Release checklist");
        });
        reopened.rename(target, "Verify release").orElseThrow();
        reopened.recover(source, target, CodeSessionForkModelProfile.INHERIT);
        assertThat(reopened.sessions(10)).singleElement().extracting(CodeSessionSummary::title).isEqualTo("Verify release");
    }

    @Test
    void selectsTheNewestRecoveryGenerationWhenJournalTimestampsAreEqual() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path directory = root.resolve("sessions");
        ProductSessionStore catalog = catalog(directory, workspace);
        SessionId source = SessionId.of("root-task");
        SessionId middle = SessionId.of("z-first-recovery");
        SessionId newest = SessionId.of("a-second-recovery");
        catalog.append(source, 0, List.of(entry(1, AgentMessage.user(MessageId.of("start"), "Start this task"))))
                .toCompletableFuture().join();
        catalog.recover(source, middle, CodeSessionForkModelProfile.INHERIT);
        catalog.append(middle, 1, List.of(entry(2, AgentMessage.user(MessageId.of("retry"), "Resume this task"))))
                .toCompletableFuture().join();
        catalog.recover(middle, newest, CodeSessionForkModelProfile.INHERIT);
        FileTime sameTime = FileTime.from(Instant.parse("2026-08-09T10:00:00Z"));
        Files.setLastModifiedTime(dataPath(directory, middle), sameTime);
        Files.setLastModifiedTime(dataPath(directory, newest), sameTime);

        assertThat(catalog(directory, workspace).sessions(10)).singleElement().satisfies(summary -> {
            assertThat(summary.sessionId()).isEqualTo(newest);
            assertThat(summary.continuation()).isEqualTo(CodeSessionContinuation.RECOVERY);
        });
    }

    @Test
    void keepsTheTaskDirectoryAvailableWhenARecoverySourceIsMissing() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-orphaned-recovery"));
        Path sessions = root.resolve("sessions-orphaned-recovery");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId source = SessionId.of("removed-recovery-source");
        SessionId recovery = SessionId.of("surviving-recovery");
        catalog.prepare(source);
        catalog
            .append(source, 0,
                    List.of(entry(1, AgentMessage.user(MessageId.of("orphaned-recovery-user"), "Finish safely"))))
            .toCompletableFuture()
            .join();
        catalog.recover(source, recovery, CodeSessionForkModelProfile.INHERIT);
        Files.delete(dataPath(sessions, source));

        assertThat(catalog.sessions(100)).extracting(CodeSessionSummary::sessionId).containsExactly(recovery);
        assertThat(catalog.projects(10, 10))
            .flatExtracting(CodeProjectSummary::sessions)
            .extracting(CodeSessionSummary::sessionId)
            .containsExactly(recovery);
        assertThat(catalog.deleteTask(recovery).sessionIds()).containsExactly(recovery);
        assertThat(catalog.sessions(100)).isEmpty();
    }

    @Test
    void admitsOnlyFreshRecoveryBranchesAndConsumesThemOnFirstUserCommit() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        ProductSessionStore catalog = catalog(root.resolve("sessions"), workspace);
        SessionId source = SessionId.of("recovery-admission-source");
        SessionId recovery = SessionId.of("recovery-admission-first");
        SessionId retry = SessionId.of("recovery-admission-retry");
        catalog.prepare(source);
        catalog
            .append(source, 0,
                    List.of(
                            entry(1,
                                    AgentMessage.user(MessageId.of("recovery-admission-user"),
                                            "Apply the requested change"))))
            .toCompletableFuture()
            .join();

        assertThatThrownBy(() -> catalog.prepareForRun(source, CodeRunIntent.NORMAL))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("cannot be continued directly");
        assertThatThrownBy(() -> catalog.prepareForRun(source, CodeRunIntent.RECOVERY))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Host-issued recovery branch");

        catalog.recover(source, recovery, CodeSessionForkModelProfile.INHERIT);
        assertThat(catalog
            .sessions(100)
            .stream()
            .filter(value -> value.sessionId().equals(recovery))
            .findFirst()
            .orElseThrow()
            .continuation())
            .isEqualTo(CodeSessionContinuation.RECOVERY);
        assertThat(catalog.recoverySource(recovery)).contains(source);
        assertThat(catalog.recoverySource(source)).isEmpty();
        assertThatThrownBy(() -> catalog.prepareForRun(recovery, CodeRunIntent.NORMAL))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("cannot be continued directly");
        assertThat(catalog.prepareForRun(recovery, CodeRunIntent.RECOVERY)).isEqualTo(TEST_PROFILE);

        catalog
            .append(recovery, 1,
                    List.of(
                            entry(2,
                                    AgentMessage.user(MessageId.of("recovery-admission-attempt"),
                                            "Reconcile observed facts first"))))
            .toCompletableFuture()
            .join();
        assertThat(catalog
            .sessions(100)
            .stream()
            .filter(value -> value.sessionId().equals(recovery))
            .findFirst()
            .orElseThrow()
            .continuation())
            .isEqualTo(CodeSessionContinuation.RECOVERY_REQUIRED);
        assertThatThrownBy(() -> catalog.prepareForRun(recovery, CodeRunIntent.RECOVERY))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("already consumed");
        assertThatThrownBy(() -> catalog.recover(source, recovery, CodeSessionForkModelProfile.INHERIT))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("already consumed");

        catalog.recover(recovery, retry, CodeSessionForkModelProfile.INHERIT);
        assertThat(catalog
            .sessions(100)
            .stream()
            .filter(value -> value.sessionId().equals(retry))
            .findFirst()
            .orElseThrow()
            .continuation())
            .isEqualTo(CodeSessionContinuation.RECOVERY);
        assertThat(catalog.prepareForRun(retry, CodeRunIntent.RECOVERY)).isEqualTo(TEST_PROFILE);

        catalog
            .append(recovery, 2,
                    List.of(
                            entry(3,
                                    AgentMessage.assistant(MessageId.of("recovery-admission-answer"), "Recovered",
                                            List.of()))))
            .toCompletableFuture()
            .join();
        assertThat(catalog.prepareForRun(recovery, CodeRunIntent.NORMAL)).isEqualTo(TEST_PROFILE);
        assertThatThrownBy(() -> catalog.prepareForRun(recovery, CodeRunIntent.RECOVERY))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("completed Session");
    }

    @Test
    void workspaceRunLeaseRejectsConcurrentSessionsAndAllowsIndependentWorkspaces() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore first = catalog(sessions, workspace);
        ProductSessionStore second = catalog(sessions, workspace);
        Path otherWorkspace = Files.createDirectory(root.resolve("other-workspace"));
        ProductSessionStore other = catalog(sessions, otherWorkspace);

        WorkspaceRunLeases.RunLease held = WorkspaceRunLeases.acquireRunLease(workspace);
        try {
            assertThatThrownBy(() -> WorkspaceRunLeases.acquireRunLease(workspace))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("active in this workspace");
            assertThatThrownBy(() -> WorkspaceRunLeases.acquireRunLease(workspace))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("active in this workspace");
            try (WorkspaceRunLeases.RunLease otherWorkspaceLease = WorkspaceRunLeases.acquireRunLease(otherWorkspace)) {
                assertThat(otherWorkspaceLease).isNotNull();
            }
        } finally {
            held.close();
            held.close();
        }

        try (WorkspaceRunLeases.RunLease reacquired = WorkspaceRunLeases.acquireRunLease(workspace)) {
            assertThat(reacquired).isNotNull();
        }
    }

    @Test
    void rejectsCrossWorkspaceReuse() throws Exception {
        Path firstWorkspace = Files.createDirectory(root.resolve("first"));
        Path secondWorkspace = Files.createDirectory(root.resolve("second"));
        Path sessions = root.resolve("sessions");
        SessionId bound = SessionId.of("workspace-bound");
        catalog(sessions, firstWorkspace).prepare(bound);

        assertThatThrownBy(() -> catalog(sessions, secondWorkspace).prepare(bound))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("different canonical workspace");
    }

    @Test
    void concurrentWorkspaceBindingHasExactlyOneWinner() throws Exception {
        Path firstWorkspace = Files.createDirectory(root.resolve("first"));
        Path secondWorkspace = Files.createDirectory(root.resolve("second"));
        Path sessions = root.resolve("sessions");
        SessionId sessionId = SessionId.of("concurrent-binding");
        ProductSessionStore first = catalog(sessions, firstWorkspace);
        ProductSessionStore second = catalog(sessions, secondWorkspace);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Throwable> failures = new ArrayList<>();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> firstResult = executor.submit(() -> prepare(first, sessionId, ready, start, failures));
            Future<Boolean> secondResult = executor.submit(() -> prepare(second, sessionId, ready, start, failures));
            ready.await();
            start.countDown();

            assertThat(List.of(firstResult.get(), secondResult.get())).containsExactlyInAnyOrder(true, false);
        } finally {
            executor.shutdownNow();
        }
        assertThat(failures)
            .hasSize(1)
            .allSatisfy(failure -> assertThat(failure).isInstanceOf(IllegalArgumentException.class));
    }

    @Test
    void concurrentAppendTitleComesFromTheCommittedWinner() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        SessionId sessionId = SessionId.of("concurrent-append");
        ProductSessionStore first = catalog(sessions, workspace);
        ProductSessionStore second = catalog(sessions, workspace);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> firstResult =
                    executor.submit(() -> append(first, sessionId, "First competing prompt", ready, start));
            Future<String> secondResult =
                    executor.submit(() -> append(second, sessionId, "Second competing prompt", ready, start));
            ready.await();
            start.countDown();
            List<String> committed =
                    List
                .of(firstResult.get(), secondResult.get())
                .stream()
                .filter(value -> !value.isEmpty())
                .toList();

            assertThat(committed).hasSize(1);
            assertThat(catalog(sessions, workspace).sessions(1).get(0).title()).isEqualTo(committed.get(0));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void catalogMetadataRejectsFractionalIntegralFields() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId sessionId = SessionId.of("fractional-metadata");
        appendConversation(catalog, sessionId, "Keep numeric facts exact");
        Path metadata = metadataPath(sessions, sessionId);
        String original = Files.readString(metadata);
        String version = "\"formatVersion\":" + ProductSessionCatalogMetadata.FORMAT_VERSION;
        assertThat(original).contains(version);
        String fractional = original.replace(version, version + ".0");
        Files.writeString(metadata, fractional);

        assertThatThrownBy(() -> catalog.sessions(100))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .extracting("reasonCode")
            .isEqualTo("session.catalog-metadata-invalid");
    }

    @Test
    void failsClosedForCorruptOrSymlinkedCatalogMetadata() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId corrupt = SessionId.of("corrupt-metadata");
        appendConversation(catalog, corrupt, "Keep metadata strict");
        Path metadata = metadataPath(sessions, corrupt);
        Files.writeString(metadata, "{\"formatVersion\":1}");

        assertThatThrownBy(() -> catalog.sessions(100)).isInstanceOf(ProductCatalogFiles.CatalogFailure.class);

        Path unsafeSessions = root.resolve("unsafe-profile-sessions");
        ProductSessionStore unsafeCatalog = catalog(unsafeSessions, workspace);
        SessionId unsafeProfile = SessionId.of("unsafe-profile");
        appendConversation(unsafeCatalog, unsafeProfile, "Reject unsafe profiles");
        Path unsafeMetadata = metadataPath(unsafeSessions, unsafeProfile);
        String tampered = Files.readString(unsafeMetadata).replace("deepseek-fixture", "deepseek-\\u202Efixture");
        Files.writeString(unsafeMetadata, tampered);
        assertThatThrownBy(() -> unsafeCatalog.prepare(unsafeProfile))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .extracting("reasonCode")
            .isEqualTo("session.catalog-metadata-invalid");

        Assumptions.assumeTrue(!System.getProperty("os.name").toLowerCase().contains("win"));
        Path secondSessions = root.resolve("symlink-sessions");
        ProductSessionStore second = catalog(secondSessions, workspace);
        SessionId symlinked = SessionId.of("symlinked-metadata");
        appendConversation(second, symlinked, "Reject symlinks");
        Path secondMetadata = metadataPath(secondSessions, symlinked);
        Path outside = root.resolve("outside.json");
        Files.copy(secondMetadata, outside);
        Files.delete(secondMetadata);
        Files.createSymbolicLink(secondMetadata, outside);

        assertThatThrownBy(() -> second.sessions(100))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .hasMessageContaining("regular file");
    }

    @Test
    void rejectsSessionFilesReadableByOtherLocalUsers() throws Exception {
        Assumptions.assumeTrue(root.getFileSystem().supportedFileAttributeViews().contains("posix"));
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId sessionId = SessionId.of("unsafe-data-permissions");
        appendConversation(catalog, sessionId, "Keep session data private");
        Files.setPosixFilePermissions(dataPath(sessions, sessionId),
                Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.GROUP_READ));

        assertThatThrownBy(() -> catalog.sessions(100))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .extracting("reasonCode")
            .isEqualTo("session.catalog-file-permissions");
    }

    @Test
    void atomicallyForksCommittedSnapshotAndThenDiverges() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId source = SessionId.of("source-session");
        SessionId target = SessionId.of("target-session");
        appendConversation(catalog, source, "Fix the source branch");
        byte[] sourceMetadataBefore = Files.readAllBytes(metadataPath(sessions, source));
        byte[] sourceTranscriptBefore = Files.readAllBytes(dataPath(sessions, source));

        CodeSessionFork fork = catalog.fork(source, target);

        assertThat(fork.sourceSessionId()).isEqualTo(source);
        assertThat(fork.targetSessionId()).isEqualTo(target);
        assertThat(fork.sourceVersion()).isEqualTo(2);
        assertThat(Files.readAllBytes(metadataPath(sessions, source))).containsExactly(sourceMetadataBefore);
        assertThat(Files.readAllBytes(dataPath(sessions, source))).containsExactly(sourceTranscriptBefore);
        assertThat(catalog
            .page(SessionCursor.start(target), 10)
            .toCompletableFuture()
            .join()
            .entries()
            .stream()
            .map(entry -> entry.message().requireTextOnly()))
            .containsExactly("Fix the source branch", "Fixture answer");

        catalog.append(target, 2, entriesAt(3, "Continue only on the target branch")).toCompletableFuture().join();
        assertThat(catalog.head(source).toCompletableFuture().join().version()).isEqualTo(2);
        assertThat(catalog.head(target).toCompletableFuture().join().version()).isEqualTo(4);

        CodeSessionSummary branched = catalog
            .sessions(100)
            .stream()
            .filter(summary -> summary.sessionId().equals(target))
            .findFirst()
            .orElseThrow();
        assertThat(branched.forkedFromSessionId()).isEqualTo(Optional.of(source));
        assertThat(branched.forkedFromVersion()).isEqualTo(2);
        assertThat(branched.provider()).isEqualTo("deepseek");
        assertThat(branched.model()).isEqualTo("deepseek-fixture");
        assertThat(branched.reasoningEffort()).isEqualTo("max");
        assertThat(branched.maxOutputTokens()).isEqualTo(131_072);
        assertThat(catalog(sessions, workspace).fork(source, target)).isEqualTo(fork);

        SessionId otherSource = SessionId.of("other-source");
        appendConversation(catalog, otherSource, "Unrelated history");
        assertThatThrownBy(() -> catalog.fork(otherSource, target))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("different lineage");
    }

    @Test
    void returnsAnExactParentClosedSessionFamilyWithoutCreatingState() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId familyRoot = SessionId.of("lineage-root");
        SessionId firstBranch = SessionId.of("lineage-first");
        SessionId secondBranch = SessionId.of("lineage-second");
        SessionId grandchild = SessionId.of("lineage-grandchild");
        SessionId unrelated = SessionId.of("lineage-unrelated");
        SessionId missing = SessionId.of("lineage-missing");
        appendConversation(catalog, familyRoot, "Root product task");
        catalog.fork(familyRoot, firstBranch);
        catalog.fork(familyRoot, secondBranch);
        catalog.fork(firstBranch, grandchild);
        appendConversation(catalog, unrelated, "Unrelated product task");
        Files.setLastModifiedTime(dataPath(sessions, firstBranch), FileTime.from(Instant.parse("2026-08-09T10:00:00Z")));
        Files.setLastModifiedTime(dataPath(sessions, secondBranch), FileTime.from(Instant.parse("2026-08-09T11:00:00Z")));
        Files.setLastModifiedTime(dataPath(sessions, grandchild), FileTime.from(Instant.parse("2026-08-09T12:00:00Z")));

        CodeSessionLineage complete = catalog.lineage(grandchild, 512).orElseThrow();

        assertThat(complete.selectedSessionId()).isEqualTo(grandchild);
        assertThat(complete.rootSessionId()).isEqualTo(familyRoot);
        assertThat(complete.totalSessions()).isEqualTo(4);
        assertThat(complete.truncated()).isFalse();
        assertThat(complete.sessions())
            .extracting(summary -> summary.sessionId().value())
            .containsExactly("lineage-root", "lineage-second", "lineage-first", "lineage-grandchild");
        assertThat(complete.sessions()).noneMatch(summary -> summary.sessionId().equals(unrelated));
        assertThat(complete.sessions().get(3).forkedFromSessionId()).contains(firstBranch);

        CodeSessionLineage bounded = catalog.lineage(grandchild, 3).orElseThrow();
        assertThat(bounded.totalSessions()).isEqualTo(4);
        assertThat(bounded.truncated()).isTrue();
        assertThat(bounded.sessions())
            .extracting(summary -> summary.sessionId().value())
            .containsExactly("lineage-root", "lineage-first", "lineage-grandchild");

        assertThat(catalog.lineage(missing, 512)).isEmpty();
        assertThat(Files.exists(packagePath(sessions, missing), LinkOption.NOFOLLOW_LINKS)).isFalse();

        String corrupted = Files
            .readString(metadataPath(sessions, secondBranch))
            .replace("\"forkedFromSessionId\":\"lineage-root\"", "\"forkedFromSessionId\":\"missing-parent\"");
        Files.writeString(metadataPath(sessions, secondBranch), corrupted);
        assertThatThrownBy(() -> catalog.lineage(grandchild, 512))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .extracting("reasonCode")
            .isEqualTo("session.lineage-parent-missing");
    }

    @Test
    void inheritedForkReplayRetainsItsOriginalProfileAfterSourceSelectionChanges() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("fork-source-profile-workspace"));
        Path sessions = root.resolve("fork-source-profile-sessions");
        ProductSessionStore original = catalog(sessions, workspace);
        SessionId source = SessionId.of("fork-source-profile-source");
        SessionId target = SessionId.of("fork-source-profile-target");
        appendConversation(original, source, "Retain the original fork selection");
        CodeSessionFork fork = original.fork(source, target, CodeSessionForkModelProfile.INHERIT);
        ProductModelProfile later = new ProductModelProfile(TEST_PROFILE.provider(), "deepseek-source-later",
                "high", 65_536, ProductModelProfile.OutputBudgetMode.PROVIDER_MANAGED);
        original.prepare(source, later);
        byte[] sourceMetadata = Files.readAllBytes(metadataPath(sessions, source));
        byte[] targetMetadata = Files.readAllBytes(metadataPath(sessions, target));

        ProductSessionStore reopened = catalog(sessions, workspace);
        assertThat(reopened.fork(source, target, CodeSessionForkModelProfile.INHERIT)).isEqualTo(fork);
        assertThat(reopened.modelProfileForOpen(source)).isEqualTo(later);
        assertThat(reopened.modelProfileForOpen(target)).isEqualTo(TEST_PROFILE);
        assertThat(Files.readAllBytes(metadataPath(sessions, source))).containsExactly(sourceMetadata);
        assertThat(Files.readAllBytes(metadataPath(sessions, target))).containsExactly(targetMetadata);
    }

    @ParameterizedTest
    @EnumSource(CodeSessionForkModelProfile.class)
    void forkReplayRetainsItsCreationProfileAfterTargetSelectionChanges(CodeSessionForkModelProfile selection)
            throws Exception {
        Path workspace = Files.createDirectory(root.resolve("fork-target-profile-workspace"));
        Path sessions = root.resolve("fork-target-profile-sessions");
        ProductSessionStore original = catalog(sessions, workspace);
        SessionId source = SessionId.of("fork-target-profile-source");
        SessionId target = SessionId.of("fork-target-profile-target");
        appendConversation(original, source, "Select a different model after creating the branch");
        CodeSessionFork fork = original.fork(source, target, selection);
        ProductModelProfile later = new ProductModelProfile(TEST_PROFILE.provider(), "deepseek-target-later",
                "high", 65_536, ProductModelProfile.OutputBudgetMode.PROVIDER_MANAGED);
        original.prepare(target, later);
        byte[] sourceMetadata = Files.readAllBytes(metadataPath(sessions, source));
        byte[] targetMetadata = Files.readAllBytes(metadataPath(sessions, target));

        ProductSessionStore reopened = catalog(sessions, workspace);
        assertThat(reopened.fork(source, target, selection)).isEqualTo(fork);
        assertThat(reopened.modelProfileForOpen(source)).isEqualTo(TEST_PROFILE);
        assertThat(reopened.modelProfileForOpen(target)).isEqualTo(later);
        assertThat(Files.readAllBytes(metadataPath(sessions, source))).containsExactly(sourceMetadata);
        assertThat(Files.readAllBytes(metadataPath(sessions, target))).containsExactly(targetMetadata);
    }

    @Test
    void currentProfileForkChangesOnlyTheNewImmutableBranch() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore original = catalog(sessions, workspace);
        SessionId source = SessionId.of("profile-source");
        SessionId target = SessionId.of("profile-target");
        appendConversation(original, source, "Compare a new model safely");
        byte[] sourceMetadata = Files.readAllBytes(metadataPath(sessions, source));
        byte[] sourceTranscript = Files.readAllBytes(dataPath(sessions, source));
        ProductModelProfile currentProfile =
                new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK, "deepseek-current", "high", 65_536, ProductModelProfile.OutputBudgetMode.FIXED);
        ProductSessionStore changed = new ProductSessionStore(sessions, workspace, currentProfile);

        CodeSessionFork fork = changed.fork(source, target, CodeSessionForkModelProfile.CURRENT);

        assertThat(fork.provider()).isEqualTo("deepseek");
        assertThat(fork.model()).isEqualTo("deepseek-current");
        assertThat(fork.reasoningEffort()).isEqualTo("high");
        assertThat(fork.maxOutputTokens()).isEqualTo(65_536);
        assertThat(Files.readAllBytes(metadataPath(sessions, source))).containsExactly(sourceMetadata);
        assertThat(Files.readAllBytes(dataPath(sessions, source))).containsExactly(sourceTranscript);
        List<CodeSessionSummary> summaries = changed.sessions(100);
        CodeSessionSummary sourceSummary =
                summaries
            .stream()
            .filter(value -> value.sessionId().equals(source))
            .findFirst()
            .orElseThrow();
        CodeSessionSummary targetSummary =
                summaries
            .stream()
            .filter(value -> value.sessionId().equals(target))
            .findFirst()
            .orElseThrow();
        assertThat(sourceSummary.model()).isEqualTo("deepseek-fixture");
        assertThat(sourceSummary.reasoningEffort()).isEqualTo("max");
        assertThat(targetSummary.model()).isEqualTo("deepseek-current");
        assertThat(targetSummary.reasoningEffort()).isEqualTo("high");

        ProductModelProfile laterProfile =
                new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK, "deepseek-later", "max", 262_144, ProductModelProfile.OutputBudgetMode.FIXED);
        ProductSessionStore restarted = new ProductSessionStore(sessions, workspace, laterProfile);
        assertThat(restarted.fork(source, target, CodeSessionForkModelProfile.CURRENT)).isEqualTo(fork);
        assertThatThrownBy(() -> restarted.fork(source, target, CodeSessionForkModelProfile.INHERIT))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .extracting("reasonCode")
            .isEqualTo("session.fork-model-profile-selection-diverged");
    }

    @Test
    void forksACompletedHistoricalTurnWithStrictVersionIntent() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId source = SessionId.of("historical-source");
        SessionId historical = SessionId.of("historical-target");
        catalog.prepare(source);
        catalog.append(source, 0, entriesAt(1, "First historical prompt")).toCompletableFuture().join();
        catalog.append(source, 2, entriesAt(3, "Second historical prompt")).toCompletableFuture().join();
        catalog.append(source, 4, entriesAt(5, "Third historical prompt")).toCompletableFuture().join();
        byte[] sourceMetadata = Files.readAllBytes(metadataPath(sessions, source));
        byte[] sourceTranscript = Files.readAllBytes(dataPath(sessions, source));

        CodeSessionFork fork = catalog.fork(source, historical, 4, CodeSessionForkModelProfile.INHERIT);

        assertThat(fork.sourceVersion()).isEqualTo(4);
        assertThat(catalog.page(SessionCursor.start(historical), 10).toCompletableFuture().join().entries())
            .extracting(entry -> entry.message().requireTextOnly())
            .containsExactly("First historical prompt", "Fixture answer", "Second historical prompt", "Fixture answer");
        assertThat(Files.readAllBytes(metadataPath(sessions, source))).containsExactly(sourceMetadata);
        assertThat(Files.readAllBytes(dataPath(sessions, source))).containsExactly(sourceTranscript);
        assertThat(catalog
            .sessions(100)
            .stream()
            .filter(summary -> summary.sessionId().equals(historical))
            .findFirst()
            .orElseThrow()
            .forkedFromVersion())
            .isEqualTo(4);
        assertThat(catalog(sessions, workspace).fork(source, historical, 4, CodeSessionForkModelProfile.INHERIT))
            .isEqualTo(fork);

        assertThatThrownBy(() -> catalog.fork(source, historical, -1, CodeSessionForkModelProfile.INHERIT))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .extracting("reasonCode")
            .isEqualTo("session.fork-version-selection-diverged");
        assertThatThrownBy(() -> catalog.fork(source, historical, 2, CodeSessionForkModelProfile.INHERIT))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .extracting("reasonCode")
            .isEqualTo("session.fork-version-selection-diverged");
        assertThatThrownBy(() -> catalog.fork(source, SessionId.of("not-a-turn-boundary"), 3,
                CodeSessionForkModelProfile.INHERIT))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .extracting("reasonCode")
            .isEqualTo("session.fork-version-not-turn-boundary");
        assertThatThrownBy(() -> catalog.fork(source, SessionId.of("future-version"), 7,
                CodeSessionForkModelProfile.INHERIT))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .extracting("reasonCode")
            .isEqualTo("session.fork-version-unavailable");
        assertThat(Files.exists(packagePath(sessions, SessionId.of("not-a-turn-boundary")),
                LinkOption.NOFOLLOW_LINKS))
            .isFalse();
        assertThat(Files.exists(packagePath(sessions, SessionId.of("future-version")),
                LinkOption.NOFOLLOW_LINKS))
            .isFalse();

        ProductModelProfile currentProfile = new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK,
                "deepseek-historical-current", "high", 65_536, ProductModelProfile.OutputBudgetMode.FIXED);
        ProductSessionStore changed = new ProductSessionStore(sessions, workspace, currentProfile);
        SessionId historicalCurrent = SessionId.of("historical-current-model-profile");
        CodeSessionFork historicalCurrentFork =
                changed.fork(source, historicalCurrent, 2, CodeSessionForkModelProfile.CURRENT);
        assertThat(historicalCurrentFork.sourceVersion()).isEqualTo(2);
        assertThat(historicalCurrentFork.model()).isEqualTo("deepseek-historical-current");
        assertThat(historicalCurrentFork.reasoningEffort()).isEqualTo("high");
        assertThat(changed.page(SessionCursor.start(historicalCurrent), 10).toCompletableFuture().join().entries())
            .extracting(entry -> entry.message().requireTextOnly())
            .containsExactly("First historical prompt", "Fixture answer");

        SessionId latest = SessionId.of("latest-target");
        CodeSessionFork latestFork = catalog.fork(source, latest, -1, CodeSessionForkModelProfile.INHERIT);
        assertThat(latestFork.sourceVersion()).isEqualTo(6);
        catalog.append(source, 6, entriesAt(7, "Source advanced later")).toCompletableFuture().join();
        assertThat(catalog(sessions, workspace).fork(source, latest, -1, CodeSessionForkModelProfile.INHERIT))
            .isEqualTo(latestFork);
    }

    @Test
    void neverPublishesATargetForAnEmptySource() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId source = SessionId.of("empty-source");
        SessionId target = SessionId.of("invisible-target");
        catalog.prepare(source);

        assertThatThrownBy(() -> catalog.fork(source, target))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("no committed history");
        assertThat(Files.exists(packagePath(sessions, target), LinkOption.NOFOLLOW_LINKS)).isFalse();
        try (var staged = Files.list(sessions.resolve("catalog-v" + ProductSessionCatalogMetadata.FORMAT_VERSION + "/staging"))) {
            assertThat(staged).isEmpty();
        }
    }

    @Test
    void transcriptDisplaysEmptyCommittedTextWithoutChangingTheJournal() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-empty-transcript"));
        Path sessions = root.resolve("sessions-empty-transcript");
        SessionId sessionId = SessionId.of("empty-text-transcript");
        ToolCallId callId = ToolCallId.of("empty-text-call");
        List<AgentMessage> messages = List.of(
                AgentMessage.user(MessageId.of("empty-user"), ""),
                AgentMessage.builder(MessageId.of("empty-assistant"), MessageRole.ASSISTANT).text("").build(),
                AgentMessage.user(MessageId.of("whitespace-user"), " \t\n"),
                AgentMessage.assistant(MessageId.of("empty-tool-proposal"), "",
                        List.of(new ToolCall(callId, "lookup", "{}"))),
                AgentMessage.toolStructured(MessageId.of("tool-result"), callId,
                        "PRIVATE_TOOL_RESULT", "{\"private\":true}",
                        ToolResultFact.from("lookup", ToolResult.success("PRIVATE_TOOL_RESULT")), Map.of()),
                AgentMessage.assistant(MessageId.of("visible-final"), "ordinary 界😀", List.of()));
        List<SessionEntry> entries = IntStream.range(0, messages.size())
                .mapToObj(index -> entry(index + 1, messages.get(index))).toList();
        ProductSessionStore catalog = catalog(sessions, workspace);
        assertThat(catalog.append(sessionId, 0, entries).toCompletableFuture().join().head().version()).isEqualTo(6);
        byte[] canonicalBefore = Files.readAllBytes(dataPath(sessions, sessionId));

        ProductSessionStore reopened = catalog(sessions, workspace);
        assertThat(reopened.page(SessionCursor.start(sessionId), 10).toCompletableFuture().join().entries())
                .containsExactlyElementsOf(entries);
        CodeSessionTranscriptPage page = reopened.transcript(sessionId, -1, 0, 10).orElseThrow();
        assertThat(page.snapshotVersion()).isEqualTo(6);
        assertThat(page.items()).extracting(CodeSessionTranscriptItem::content)
                .containsExactly("[No visible text]", "[No visible text]", " \t\n", "", "", "ordinary 界😀");
        assertThat(page.items()).extracting(CodeSessionTranscriptItem::role)
                .containsExactly(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.USER,
                        MessageRole.ASSISTANT, MessageRole.TOOL, MessageRole.ASSISTANT);
        assertThat(page.items().get(3).toolCalls()).singleElement()
                .satisfies(call -> assertThat(call.toolCallId()).isEqualTo(callId));
        assertThat(page.items().get(4).inResponseTo()).isEqualTo(callId.value());
        assertThat(page.items()).allSatisfy(item -> {
            assertThat(item.contentTruncated()).isFalse();
            assertThat(item.unsafeCharactersReplaced()).isFalse();
        });
        assertThat(Files.readAllBytes(dataPath(sessions, sessionId))).containsExactly(canonicalBefore);
    }

    @Test
    void transcriptRetainsExactToolInputContentAfterReopeningTheJournal() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-transcript-tool-input"));
        Path sessions = root.resolve("sessions-transcript-tool-input");
        SessionId sessionId = SessionId.of("transcript-tool-input");
        List<ToolCall> calls = List.of(
                new ToolCall(ToolCallId.of("whitespace-json"), "lookup", " \n{\"value\":1}\t "),
                ToolCall.freeForm(ToolCallId.of("empty-free-form"), "lookup", "", Map.of()),
                ToolCall.freeForm(ToolCallId.of("whitespace-free-form"), "lookup", " \t\n", Map.of()));
        List<SessionEntry> entries = List.of(
                entry(1, AgentMessage.user(MessageId.of("tool-input-user"), "Inspect the exact proposed input")),
                entry(2, AgentMessage.assistant(MessageId.of("tool-input-proposal"), "", calls)));
        catalog(sessions, workspace).append(sessionId, 0, entries).toCompletableFuture().join();
        byte[] canonicalBefore = Files.readAllBytes(dataPath(sessions, sessionId));

        ProductSessionStore reopened = catalog(sessions, workspace);
        assertThat(reopened.page(SessionCursor.start(sessionId), 10).toCompletableFuture().join().entries())
                .containsExactlyElementsOf(entries);
        CodeSessionTranscriptPage page = reopened.transcript(sessionId, -1, 0, 10).orElseThrow();
        assertThat(page.items().get(1).toolCalls()).extracting(call -> call.argumentsJson())
                .containsExactly(" \n{\"value\":1}\t ", "", " \t\n");
        assertThat(page.items().get(1).toolCalls())
                .allSatisfy(call -> assertThat(call.argumentsTruncated()).isFalse());
        assertThat(Files.readAllBytes(dataPath(sessions, sessionId))).containsExactly(canonicalBefore);
    }

    @Test
    void transcriptRetainsExactToolIdentitiesAfterReopeningTheJournal() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-transcript-tool-identities"));
        Path sessions = root.resolve("sessions-transcript-tool-identities");
        List<String> identities = List.of("call\nline", "call\ttab", "call\u0085c1", "call\u202Eformat",
                "call-" + (char) 0xd800, "call-" + (char) 0xd801, "call-" + (char) 0xdc00,
                "\u00a0", "call-" + Character.toString(0x1f600), "x".repeat(160));
        for (int index = 0; index < identities.size(); index++) {
            SessionId sessionId = SessionId.of("transcript-tool-identity-" + index);
            ToolCallId callId = ToolCallId.of(identities.get(index));
            List<SessionEntry> entries = List.of(
                    entry(1, AgentMessage.user(MessageId.of("identity-user"), "Inspect the original Tool result")),
                    entry(2, AgentMessage.assistant(MessageId.of("identity-proposal"), "",
                            List.of(new ToolCall(callId, "lookup", "{}")))),
                    entry(3, AgentMessage.toolStructured(MessageId.of("identity-result"), callId,
                            "PRIVATE_TOOL_RESULT", "{\"private\":true}",
                            ToolResultFact.from("lookup", ToolResult.success("PRIVATE_TOOL_RESULT")), Map.of())));
            catalog(sessions, workspace).append(sessionId, 0, entries).toCompletableFuture().join();
            byte[] canonicalBefore = Files.readAllBytes(dataPath(sessions, sessionId));

            ProductSessionStore reopened = catalog(sessions, workspace);
            assertThat(reopened.page(SessionCursor.start(sessionId), 10).toCompletableFuture().join().entries())
                    .containsExactlyElementsOf(entries);
            CodeSessionTranscriptPage page = reopened.transcript(sessionId, -1, 0, 10).orElseThrow();
            assertThat(page.items().get(1).toolCalls()).singleElement()
                    .satisfies(call -> assertThat(call.toolCallId().value()).isEqualTo(callId.value()));
            assertThat(page.items().get(2).inResponseTo()).isEqualTo(callId.value());
            assertThat(page.items().get(2).content()).isEmpty();
            assertThat(page.items().get(2).toolOutcome()).isEqualTo("SUCCEEDED");
            assertThat(Files.readAllBytes(dataPath(sessions, sessionId))).containsExactly(canonicalBefore);
        }
    }

    @Test
    void reopenedJournalKeepsToolContinuationAndOnlyThePublicFinalMessage() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId source = SessionId.of("journal-retention");
        var callId = ToolCallId.of("read");
        var intent = entry(1, AgentMessage.assistantWithContinuation(MessageId.of("intent"), "Inspecting",
                List.of(new ToolCall(callId, "read", "{}")), continuation("tool-only-sentinel")));
        var result = entry(2, AgentMessage.tool(MessageId.of("result"), callId, "public result",
                ToolResultFact.from("read", ToolResult.success("public result")), Map.of("kind", "fixture")));
        var original = entry(3, journalAnswer("final-only-sentinel"));
        catalog.append(source, 0, List.of(intent, result, original)).toCompletableFuture().join();

        ProductSessionStore reopened = catalog(sessions, workspace);
        var page = reopened.page(SessionCursor.start(source), 3).toCompletableFuture().join();
        var finalEntry = page.entries().get(2);
        assertThat(page.entries().subList(0, 2).equals(List.of(intent, result))).isTrue();
        assertThat(finalEntry.message().providerContinuation().isEmpty()).isTrue();
        assertThat(finalEntry.message().content()).isEqualTo(original.message().content());
        assertThat(finalEntry.message().metadata()).isEqualTo(original.message().metadata());
        assertThat(finalEntry.message().id()).isEqualTo(original.message().id());
        assertThat(finalEntry.message().role()).isEqualTo(original.message().role());
        assertThat(finalEntry.sequence()).isEqualTo(original.sequence());
        assertThat(finalEntry.runId()).isEqualTo(original.runId());
        assertThat(finalEntry.createdAt()).isEqualTo(original.createdAt());
        assertThat(finalEntry.metadata()).isEqualTo(original.metadata());
        assertThat(original.message().providerContinuation().isPresent()).isTrue();
        String bytes = Files.readString(dataPath(sessions, source));
        assertThat(bytes.contains("final-only-sentinel")).isFalse();
        assertThat(bytes.contains("tool-only-sentinel")).isTrue();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void copyingLegacyHistoryDropsFinalContinuationWithoutRewritingTheSource(boolean recovery) throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId source = SessionId.of("legacy-source");
        SessionId target = SessionId.of("new-target");
        catalog.prepare(source);
        var history = new ArrayList<>(List.of(entry(1, journalAnswer("old-final-sentinel"))));
        if (recovery) history.add(entry(2, AgentMessage.user(MessageId.of("next-input"), "Continue")));
        new FileSessionStore(packagePath(sessions, source)).append(source, 0, history).toCompletableFuture().join();
        byte[] original = Files.readAllBytes(dataPath(sessions, source));
        assertThat(new String(original, StandardCharsets.UTF_8).contains("old-final-sentinel")).isTrue();

        var fork = recovery ? catalog.recover(source, target, CodeSessionForkModelProfile.INHERIT)
                : catalog.fork(source, target);
        var reopened = catalog(sessions, workspace);
        assertThat(recovery ? reopened.recover(source, target, CodeSessionForkModelProfile.INHERIT)
                : reopened.fork(source, target)).isEqualTo(fork);
        assertThat(Files.readString(dataPath(sessions, target)).contains("old-final-sentinel")).isFalse();
        assertThat(java.util.Arrays.equals(original, Files.readAllBytes(dataPath(sessions, source)))).isTrue();
    }

    @Test
    void otherProviderReplayProtocolsArePreservedExactlyEvenOnFinalAnswers() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId source = SessionId.of("other-protocols");
        var values = List.of(
                new ProviderContinuation("openai", Optional.empty(), "openai.responses.stateless-output-items.v1", "fixture"),
                new ProviderContinuation("another", Optional.empty(), DeepSeekChatCompletionsModel.CONTINUATION_PROTOCOL, "fixture"),
                new ProviderContinuation(DeepSeekChatCompletionsModel.PROVIDER_ID, Optional.empty(), "other.protocol/1", "fixture"));
        var entries = new ArrayList<SessionEntry>();
        for (var value : values) {
            int sequence = entries.size() + 1;
            entries.add(entry(sequence, AgentMessage.assistantWithContinuation(MessageId.of("answer-" + sequence),
                    "Visible answer", List.of(), value)));
        }
        catalog.append(source, 0, entries).toCompletableFuture().join();
        var reopened = catalog(sessions, workspace).page(SessionCursor.start(source), values.size()).toCompletableFuture().join();
        assertThat(reopened.entries().equals(entries)).isTrue();
    }

    @Test
    void existingLegacyForkAcceptsOnlyTheExactOrProjectedSourcePrefix() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId source = SessionId.of("legacy-source");
        SessionId target = SessionId.of("legacy-target");
        catalog.prepare(source);
        var history = List.of(entry(1, journalAnswer("old-final-sentinel")));
        new FileSessionStore(packagePath(sessions, source)).append(source, 0, history).toCompletableFuture().join();
        var fork = catalog.fork(source, target);
        Path targetFile = dataPath(sessions, target);
        // Recreate a pre-upgrade target using the original journal codec and its own Session identity.
        Files.delete(targetFile);
        var rawTarget = new FileSessionStore(packagePath(sessions, target));
        rawTarget.append(target, 0, history).toCompletableFuture().join();
        assertThat(catalog.fork(source, target)).isEqualTo(fork);

        Files.delete(targetFile);
        rawTarget.append(target, 0, List.of(entry(1, journalAnswer("different-sentinel")))).toCompletableFuture().join();
        assertThatThrownBy(() -> catalog.fork(source, target)).hasMessageContaining("declared source prefix");
    }

    private static ProviderContinuation continuation(String value) {
        return new ProviderContinuation(DeepSeekChatCompletionsModel.PROVIDER_ID, Optional.of("fixture"),
                DeepSeekChatCompletionsModel.CONTINUATION_PROTOCOL, value);
    }

    private static AgentMessage journalAnswer(String continuationValue) {
        return AgentMessage.builder(MessageId.of("public-answer"), MessageRole.ASSISTANT)
            .content(List.of(MessageContent.text("Visible answer"),
                    MessageContent.resource(ResourceDescriptor.embedded("text/plain", new byte[] {65}))))
            .metadata(Map.of("source", "fixture"))
            .providerContinuation(continuation(continuationValue))
            .build();
    }

    @Test
    void transcriptProjectsSanitizedConversationAndToolSettlementFacts() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId sessionId = SessionId.of("display-safe-transcript");
        SessionId missing = SessionId.of("missing-transcript");
        ToolCallId callId = ToolCallId.of("call-private");
        catalog.prepare(sessionId);
        catalog
            .append(sessionId, 0,
                    List.of(entry(1, AgentMessage.system(MessageId.of("system-private"), "SYSTEM_PRIVATE_MARKER")),
                            entry(2,
                                    AgentMessage.context(MessageId.of("context-private"), "AGENTS_PRIVATE_MARKER",
                                            Map.of("source", "AGENTS.md"))),
                            entry(3,
                                    AgentMessage.user(MessageId.of("visible-user"),
                                            "Visible\u001b[31m user\u202E text\u2028line\u2029paragraph\r\nnext\t界😀")),
                            entry(4,
                                    AgentMessage.assistantWithContinuation(MessageId.of("assistant-tool-private"),
                                            "Visible progress before the Tool call",
                                            List.of(new ToolCall(callId, "lookup", "{\"secret\":true}")),
                                            new ProviderContinuation("deepseek", Optional.of("reasoner"), "reasoning/1",
                                                    "PRIVATE_REASONING_MARKER"))),
                            entry(5,
                                    AgentMessage.toolStructured(MessageId.of("tool-private"), callId,
                                            "PRIVATE_TOOL_RESULT", "{\"private\":true}",
                                            ToolResultFact.from("lookup", ToolResult.success("PRIVATE_TOOL_RESULT")),
                                            Map.of("private", "metadata"))),
                            entry(6,
                                    AgentMessage.assistant(MessageId.of("visible-assistant"), "Safe final answer 界😀\n\tend",
                                            List.of())),
                            entry(7,
                                    AgentMessage
                                        .builder(MessageId.of("automatic-recovery"), MessageRole.USER)
                                        .text("INTERNAL_RECOVERY_CONTROL")
                                        .metadata(Map.of(AppProtocol.AUTOMATIC_RECOVERY_CONTROL_METADATA, "true"))
                                        .build())))
            .toCompletableFuture()
            .join();

        byte[] canonicalBefore = Files.readAllBytes(dataPath(sessions, sessionId));
        CodeSessionTranscriptPage page = catalog.transcript(sessionId, -1, 0, 512).orElseThrow();
        assertThat(Files.readAllBytes(dataPath(sessions, sessionId))).containsExactly(canonicalBefore);

        assertThat(page.snapshotVersion()).isEqualTo(7);
        assertThat(page.beforeSequence()).isEqualTo(8);
        assertThat(page.hasMore()).isFalse();
        assertThat(page.nextBeforeSequence()).isZero();
        assertThat(page.items())
            .extracting(item -> item.sequence())
            .containsExactly(3L, 4L, 5L, 6L);
        assertThat(page.items())
            .extracting(item -> item.content())
            .containsExactly("Visible�[31m user� text�line�paragraph\nnext\t界😀", "Visible progress before the Tool call", "",
                    "Safe final answer 界😀\n\tend");
        assertThat(page.items().get(0).unsafeCharactersReplaced()).isTrue();
        assertThat(page.items().get(0).contentTruncated()).isFalse();
        assertThat(page.items().get(1).toolCalls())
            .singleElement()
            .satisfies(call -> {
                assertThat(call.toolCallId()).isEqualTo(callId);
                assertThat(call.toolName()).isEqualTo("lookup");
            });
        assertThat(page.items().get(2).inResponseTo()).isEqualTo(callId.value());
        assertThat(page.items().get(2).toolName()).isEqualTo("lookup");
        assertThat(page.items().get(2).toolOutcome()).isEqualTo("SUCCEEDED");
        assertThat(page.items().get(3).unsafeCharactersReplaced()).isFalse();
        assertThat(page.items())
            .allSatisfy(item -> assertThat(item.content())
                .doesNotContain("SYSTEM_PRIVATE_MARKER", "AGENTS_PRIVATE_MARKER", "PRIVATE_REASONING_MARKER",
                        "PRIVATE_TOOL_RESULT", "INTERNAL_RECOVERY_CONTROL"));

        assertThat(catalog.transcript(missing, -1, 0, 10)).isEmpty();
        assertThat(Files.exists(packagePath(sessions, missing), LinkOption.NOFOLLOW_LINKS)).isFalse();
    }

    @Test
    void onlyTheAcceptedFinalAnswerCanBeDisplayedAndForkedAfterFinalizationContinuation() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-finalization-transcript"));
        Path sessions = root.resolve("sessions-finalization-transcript");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId sessionId = SessionId.of("accepted-final-only");
        catalog.prepare(sessionId);
        catalog
            .append(sessionId, 0,
                    List.of(new SessionEntry(1, RunId.of("run-final"),
                                    AgentMessage.user(MessageId.of("user-final"), "Run the test"),
                                    Instant.parse("2026-08-09T09:00:00Z"), Map.of("causalBoundary", "input")),
                            new SessionEntry(2, RunId.of("run-final"),
                                    AgentMessage.assistant(MessageId.of("candidate-final"), "No command was run",
                                            List.of()), Instant.parse("2026-08-09T09:00:01Z"),
                                    Map.of("causalBoundary", "finalization-continuation")),
                            new SessionEntry(3, RunId.of("run-final"),
                                    AgentMessage.context(MessageId.of("finalization-feedback"),
                                            "Rewrite from Tool facts", Map.of()), Instant.parse("2026-08-09T09:00:02Z"),
                                    Map.of("causalBoundary", "finalization-continuation")),
                            new SessionEntry(4, RunId.of("run-final"),
                                    AgentMessage.assistant(MessageId.of("accepted-final"), "The focused test passed",
                                            List.of()), Instant.parse("2026-08-09T09:00:03Z"),
                                    Map.of("causalBoundary", "final"))))
            .toCompletableFuture()
            .join();

        CodeSessionTranscriptPage page = catalog.transcript(sessionId, -1, 0, 10).orElseThrow();

        assertThat(page.items())
            .extracting(CodeSessionTranscriptItem::content)
            .containsExactly("Run the test", "The focused test passed");
        assertThat(page.items())
            .extracting(CodeSessionTranscriptItem::messageId)
            .containsExactly(MessageId.of("user-final"), MessageId.of("accepted-final"));

        ProductSessionStore reopened = catalog(sessions, workspace);
        SessionId candidateBranch = SessionId.of("candidate-branch");
        assertThatThrownBy(() -> reopened.fork(sessionId, candidateBranch, 2, CodeSessionForkModelProfile.INHERIT))
            .isInstanceOf(ProductCatalogFiles.CatalogFailure.class)
            .extracting("reasonCode")
            .isEqualTo("session.fork-version-not-turn-boundary");
        assertThat(reopened.transcript(candidateBranch, -1, 0, 10)).isEmpty();

        SessionId acceptedBranch = SessionId.of("accepted-branch");
        assertThat(reopened.fork(sessionId, acceptedBranch, 4, CodeSessionForkModelProfile.INHERIT).sourceVersion())
            .isEqualTo(4);
        assertThat(reopened.transcript(acceptedBranch, -1, 0, 10).orElseThrow().items())
            .isEqualTo(page.items());
    }

    @Test
    void aPersistedHistoryEndingAtAFinalizationCandidateRequiresRecovery() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        SessionId existing = SessionId.of("previous-candidate-cut");
        SessionId recovery = SessionId.of("candidate-recovery");
        SessionEntry input = entry(1, AgentMessage.user(MessageId.of("user"), "Run the test"));
        SessionEntry candidate = new SessionEntry(2, input.runId(),
                AgentMessage.assistant(MessageId.of("candidate"), "No command was run", List.of()),
                input.createdAt().plusSeconds(1), Map.of("causalBoundary", "finalization-continuation"));
        catalog(sessions, workspace).append(existing, 0, List.of(input, candidate)).toCompletableFuture().join();

        ProductSessionStore reopened = catalog(sessions, workspace);
        assertThat(reopened.sessions(10)).singleElement().satisfies(summary -> {
            assertThat(summary.completion()).isEqualTo(CodeSessionCompletion.INCOMPLETE);
            assertThat(summary.continuation()).isEqualTo(CodeSessionContinuation.RECOVERY_REQUIRED);
        });
        assertThatThrownBy(() -> reopened.prepareForRun(existing, CodeRunIntent.NORMAL))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("cannot be continued directly");
        assertThat(reopened.recover(existing, recovery, CodeSessionForkModelProfile.INHERIT).sourceVersion())
            .isEqualTo(2);
        assertThat(reopened.prepareForRun(recovery, CodeRunIntent.RECOVERY)).isEqualTo(TEST_PROFILE);
    }

    @Test
    void transcriptRestoresJavaIssuedStructuredUserInputAcrossStoreInstances() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-structured-transcript"));
        Path sessions = root.resolve("sessions-structured-transcript");
        SessionId sessionId = SessionId.of("structured-transcript");
        LinkedHashMap<String, String> metadata = new LinkedHashMap<>();
        ProductPromptDisplayProjection.attach(metadata,
                new AppProtocol.ProductPromptSubmission(1,
                        List.of(new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT, "Inspect ", "",
                                        "", "", Map.of()),
                                new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.REFERENCE, "",
                                        "file", "workspace-ref:" + "a".repeat(64), "src/Main.java",
                                        Map.of("path", "src/Main.java"))),
                        List.of(
                                new AppProtocol.ProductPromptAttachment("product-artifact:" + "b".repeat(32), "report",
                                        "failure.log", "text/plain", 42, "product-artifact://" + "b".repeat(32),
                                        "failure")), Map.of()));
        ProductSessionStore first = catalog(sessions, workspace);
        first.prepare(sessionId);
        first
            .append(sessionId, 0,
                    List.of(
                            entry(1,
                                    AgentMessage
                                        .builder(MessageId.of("structured-user"),
                                                MessageRole.USER)
                                        .text(
                                                "Inspect @file:src/Main.java\n@attachment:product-artifact://" + "b"
                                                    .repeat(32) + " [failure.log]")
                                        .metadata(metadata)
                                        .build())))
            .toCompletableFuture()
            .join();

        var item = catalog(sessions, workspace).transcript(sessionId, -1, 0, 10).orElseThrow().items().get(0);

        assertThat(item.content()).isEqualTo("Inspect ");
        assertThat(item.promptReferences())
            .singleElement()
            .satisfies(reference -> {
                assertThat(reference.type()).isEqualTo("file");
                assertThat(reference.label()).isEqualTo("src/Main.java");
            });
        assertThat(item.promptAttachments())
            .singleElement()
            .satisfies(attachment -> {
                assertThat(attachment.label()).isEqualTo("failure.log");
                assertThat(attachment.mediaType()).isEqualTo("text/plain");
                assertThat(attachment.bytes()).isEqualTo(42);
            });
        assertThat(item.structuredInputTruncated()).isFalse();
    }

    @Test
    void transcriptHidesJavaIssuedTaskBriefFromPlainUserMessages() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace-legacy-task-brief"));
        Path sessions = root.resolve("sessions-legacy-task-brief");
        SessionId sessionId = SessionId.of("legacy-task-brief");
        ProductSessionStore store = catalog(sessions, workspace);
        store.prepare(sessionId);
        store
            .append(sessionId, 0,
                    List.of(
                            entry(1,
                                    AgentMessage
                                        .builder(MessageId.of("legacy-task-brief-user"),
                                                MessageRole.USER)
                                        .text(
                                                "继续\n\n<compileflow_task_brief revision=\"7\">\nObjective:\n内部目标" + "\n</compileflow_task_brief>")
                                        .metadata(Map.of("compileflow.task-brief-revision", "7"))
                                        .build())))
            .toCompletableFuture()
            .join();

        var item = catalog(sessions, workspace).transcript(sessionId, -1, 0, 10).orElseThrow().items().get(0);

        assertThat(item.content()).isEqualTo("继续");
    }

    @Test
    void transcriptPagesBackwardOverTheOriginallySelectedSnapshot() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        Path sessions = root.resolve("sessions");
        ProductSessionStore catalog = catalog(sessions, workspace);
        SessionId sessionId = SessionId.of("stable-transcript-pages");
        catalog.prepare(sessionId);
        catalog.append(sessionId, 0, entriesAt(1, "First prompt")).toCompletableFuture().join();
        catalog.append(sessionId, 2, entriesAt(3, "Second prompt")).toCompletableFuture().join();
        catalog.append(sessionId, 4, entriesAt(5, "Third prompt")).toCompletableFuture().join();

        CodeSessionTranscriptPage newest = catalog.transcript(sessionId, -1, 0, 2).orElseThrow();
        assertThat(newest.snapshotVersion()).isEqualTo(6);
        assertThat(newest.items())
            .extracting(item -> item.sequence())
            .containsExactly(5L, 6L);
        assertThat(newest.hasMore()).isTrue();
        assertThat(newest.nextBeforeSequence()).isEqualTo(5);

        catalog.append(sessionId, 6, entriesAt(7, "Later prompt")).toCompletableFuture().join();
        CodeSessionTranscriptPage older =
                catalog.transcript(sessionId, newest.snapshotVersion(), newest.nextBeforeSequence(), 2).orElseThrow();

        assertThat(older.snapshotVersion()).isEqualTo(6);
        assertThat(older.beforeSequence()).isEqualTo(5);
        assertThat(older.items())
            .extracting(item -> item.sequence())
            .containsExactly(3L, 4L);
        assertThat(older.items())
            .extracting(item -> item.content())
            .doesNotContain("Later prompt");
        assertThat(catalog.transcript(sessionId, -1, 0, 2).orElseThrow().snapshotVersion()).isEqualTo(8);
    }

    @Test
    void transcriptTruncatesAtACompleteUtf8CodePoint() throws Exception {
        Path workspace = Files.createDirectory(root.resolve("workspace"));
        ProductSessionStore catalog = catalog(root.resolve("sessions"), workspace);
        SessionId sessionId = SessionId.of("utf8-transcript-bound");
        String oversized = "界".repeat(11_000);
        catalog.prepare(sessionId);
        catalog
            .append(sessionId, 0, List.of(entry(1, AgentMessage.user(MessageId.of("large-user"), oversized))))
            .toCompletableFuture()
            .join();

        var item = catalog.transcript(sessionId, -1, 0, 10).orElseThrow().items().get(0);
        assertThat(item.contentTruncated()).isTrue();
        assertThat(item.content().getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(32 * 1_024);
        assertThat(item.content()).doesNotEndWith("�");
    }

    private static boolean prepare(ProductSessionStore catalog, SessionId sessionId, CountDownLatch ready,
            CountDownLatch start, List<Throwable> failures) throws InterruptedException {
        ready.countDown();
        start.await();
        try {
            catalog.prepare(sessionId);
            return true;
        } catch (Throwable failure) {
            synchronized (failures) {
                failures.add(failure);
            }
            return false;
        }
    }

    private static ProductSessionStore catalog(Path directory, Path workspace) {
        return new ProductSessionStore(directory, workspace, TEST_PROFILE);
    }

    private static String append(ProductSessionStore catalog, SessionId sessionId, String prompt, CountDownLatch ready,
            CountDownLatch start) throws InterruptedException {
        ready.countDown();
        start.await();
        try {
            catalog.append(sessionId, 0, entries(prompt)).toCompletableFuture().join();
            return prompt;
        } catch (CompletionException rejected) {
            return "";
        }
    }

    private static void appendConversation(ProductSessionStore catalog, SessionId sessionId, String prompt) {
        catalog.prepare(sessionId);
        catalog.append(sessionId, 0, entries(prompt)).toCompletableFuture().join();
    }

    private static List<SessionEntry> entries(String prompt) {
        return entriesAt(1, prompt);
    }

    private static List<SessionEntry> entriesAt(long sequence, String prompt) {
        return List.of(new SessionEntry(sequence, RunId.of("run-fixture"),
                        AgentMessage.user(MessageId.of("user-fixture-" + sequence), prompt),
                        Instant.parse("2026-08-09T09:00:00Z"), Map.of()),
                new SessionEntry(sequence + 1, RunId.of("run-fixture"),
                        AgentMessage.assistant(MessageId.of("assistant-fixture-" + sequence), "Fixture answer",
                                List.of()), Instant.parse("2026-08-09T09:00:01Z"), Map.of()));
    }

    private static SessionEntry entry(long sequence, AgentMessage message) {
        return new SessionEntry(sequence, RunId.of("run-transcript-fixture"), message,
                Instant.parse("2026-08-09T09:00:00Z").plusSeconds(sequence),
                Map.of("private-entry-metadata", "not-rendered"));
    }

    private static Path dataPath(Path directory, SessionId sessionId) throws Exception {
        return packagePath(directory, sessionId).resolve(storageKey(sessionId) + ".jsonl");
    }

    private static Path metadataPath(Path directory, SessionId sessionId) throws Exception {
        return packagePath(directory, sessionId).resolve("metadata.json");
    }

    private static Path titlePath(Path directory, SessionId sessionId) throws Exception {
        return packagePath(directory, sessionId).resolve("title.json");
    }

    private static Path archivePath(Path directory, SessionId sessionId) throws Exception {
        return packagePath(directory, sessionId).resolve("archive.json");
    }

    private static Path packagePath(Path directory, SessionId sessionId) throws Exception {
        return directory.resolve("catalog-v" + ProductSessionCatalogMetadata.FORMAT_VERSION + "/sessions").resolve(storageKey(sessionId));
    }

    private static String storageKey(SessionId sessionId) throws Exception {
        return io.github.ohyusu.longo.session.file.SessionStorageKey.of(sessionId);
    }
}
