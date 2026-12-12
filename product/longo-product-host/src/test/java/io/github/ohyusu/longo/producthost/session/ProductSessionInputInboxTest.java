package io.github.ohyusu.longo.producthost.session;

import java.nio.file.Files;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputPrompt;
import io.github.ohyusu.longo.harness.session.InMemorySessionStore;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionCommit;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionHead;
import io.github.ohyusu.longo.harness.session.SessionPage;
import io.github.ohyusu.longo.harness.session.SessionStore;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.input.SessionInputItem;
import io.github.ohyusu.longo.harness.session.input.SessionInputMutationOutcome;
import io.github.ohyusu.longo.harness.session.input.SessionInputPlacement;
import io.github.ohyusu.longo.harness.session.input.SessionInputStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductSessionInputInboxTest {
    private static final Instant NOW = Instant.parse("2026-08-17T00:00:00Z");
    private static final SessionId SESSION = SessionId.of("session-product-input");
    private static final RunId RUN = RunId.of("run-product-input");
    @TempDir
    Path temporary;

    @Test
    void exactClaimSurvivesHostRestartAndReconcilesFromSessionTruth() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path state = temporary.resolve("state");
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        AgentMessage message = AgentMessage.user(MessageId.of("persistent-input"), "keep this input");
        ProductSessionInputInbox first = new ProductSessionInputInbox(state, workspace, clock);
        first.offer(SESSION, RUN, SessionInputPlacement.STEERING, message);
        assertThat(first.claim(SESSION, RUN, SessionInputPlacement.STEERING)).containsExactly(message);

        ProductSessionInputInbox restarted = new ProductSessionInputInbox(state, workspace, clock);
        assertThat(restarted.snapshot(SESSION))
            .singleElement()
            .extracting(SessionInputItem::status)
            .isEqualTo(SessionInputStatus.CLAIMED);

        InMemorySessionStore sessions = new InMemorySessionStore();
        sessions.append(SESSION, 0, List.of(new SessionEntry(1, RUN, message, NOW, Map.of()))).toCompletableFuture().join();
        restarted.reconcileStoppedRun(SESSION, RUN, sessions).toCompletableFuture().join();

        ProductSessionInputInbox afterReconciliation = new ProductSessionInputInbox(state, workspace, clock);
        assertThat(afterReconciliation.snapshot(SESSION))
            .singleElement()
            .extracting(SessionInputItem::status)
            .isEqualTo(SessionInputStatus.CONSUMED);
    }

    @Test
    void originalMultipartInputCanBeRetriedAndClaimedExactlyAfterReopen() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-multipart-input"));
        Path state = temporary.resolve("state-multipart-input");
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        AgentMessage original = AgentMessage.builder(MessageId.of("multipart-input"), MessageRole.USER)
            .text("").text("First part. ").text("Second part.").text("")
            .metadata(Map.of("source", "operator")).build();
        var inbox = new ProductSessionInputInbox(state, workspace, clock);
        inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, original);

        var restarted = new ProductSessionInputInbox(state, workspace, clock);
        restarted.offer(SESSION, RUN, SessionInputPlacement.STEERING, original);
        assertThat(restarted.claim(SESSION, RUN, SessionInputPlacement.STEERING)).containsExactly(original);
        var sessions = new InMemorySessionStore();
        sessions.append(SESSION, 0, List.of(new SessionEntry(1, RUN, original, NOW, Map.of())))
            .toCompletableFuture().join();
        new ProductSessionInputInbox(state, workspace, clock)
            .reconcileStoppedRun(SESSION, RUN, sessions).toCompletableFuture().join();

        assertThat(new ProductSessionInputInbox(state, workspace, clock).snapshot(SESSION))
            .singleElement().satisfies(item -> {
                assertThat(item.message()).isEqualTo(original);
                assertThat(item.status()).isEqualTo(SessionInputStatus.CONSUMED);
            });
    }

    @Test
    void legacySingleTextSnapshotKeepsItsExactIdentity() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-legacy-input"));
        Path state = temporary.resolve("state-legacy-input");
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        AgentMessage original = AgentMessage.user(MessageId.of("legacy-input"), "first second");
        var inbox = new ProductSessionInputInbox(state, workspace, clock);
        inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, original);
        Path stateFile;
        try (var files = Files.walk(state)) {
            stateFile = files.filter(path -> path.getFileName().toString().endsWith(".json"))
                .findFirst().orElseThrow();
        }
        String legacy = Files.readString(stateFile);
        assertThat(legacy).contains("\"schemaVersion\":2").doesNotContain("textParts");

        var restarted = new ProductSessionInputInbox(state, workspace, clock);
        restarted.offer(SESSION, RUN, SessionInputPlacement.STEERING, original);
        AgentMessage differentParts = AgentMessage.builder(original.id(), MessageRole.USER)
            .text("first ").text("second").build();
        assertThatThrownBy(() -> restarted.offer(SESSION, RUN, SessionInputPlacement.STEERING, differentParts))
            .isInstanceOf(IllegalStateException.class).hasMessageContaining("identity is already bound");
        assertThat(restarted.claim(SESSION, RUN, SessionInputPlacement.STEERING)).containsExactly(original);
    }

    @Test
    void multipartInputRetainsTheExistingTotalTextBound() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-input-text-bound"));
        var inbox = new ProductSessionInputInbox(temporary.resolve("state-input-text-bound"), workspace,
                Clock.fixed(NOW, ZoneOffset.UTC));
        AgentMessage retained = AgentMessage.user(MessageId.of("retained-input"), "original input");
        inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, retained);
        AgentMessage excessive = AgentMessage.builder(MessageId.of("excessive-input"), MessageRole.USER)
            .text("x".repeat(2_097_152)).text("x".repeat(2_097_152)).text("x").build();

        assertThatThrownBy(() -> inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, excessive))
            .isInstanceOf(IllegalArgumentException.class).hasMessage("text exceeds its bounded length");
        assertThat(inbox.snapshot(SESSION)).extracting(SessionInputItem::message).containsExactly(retained);
    }

    @Test
    void journalObservationReleasesTheWorkspaceLockAndMergesOnlyUnchangedInputs() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-reconcile"));
        Path state = temporary.resolve("state-reconcile");
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        var inbox = new ProductSessionInputInbox(state, workspace, clock);
        AgentMessage committed = AgentMessage.user(MessageId.of("committed"), "committed");
        AgentMessage editable = AgentMessage.user(MessageId.of("editable"), "original");
        inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, committed);
        inbox.claim(SESSION, RUN, SessionInputPlacement.STEERING);
        inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP, editable);
        var observation = new CompletableFuture<SessionPage>();
        SessionId another = SessionId.of("other-session");
        SessionStore journal = journal(observation, () -> assertThat(inbox.snapshot(another)).isEmpty());

        var reconciliation = inbox.reconcileStoppedRun(SESSION, RUN, journal).toCompletableFuture();
        assertThat(reconciliation.isDone()).isFalse();
        var concurrent = new ProductSessionInputInbox(state, workspace, clock);
        AgentMessage edited = AgentMessage.user(editable.id(), "edited");
        assertThat(concurrent.replace(SESSION, editable.id(), 1L, edited).outcome())
            .isEqualTo(SessionInputMutationOutcome.APPLIED);
        concurrent.offer(another, RUN, SessionInputPlacement.STEERING, editable);
        observation.complete(new SessionPage(new SessionHead(SESSION, 1), new SessionCursor(SESSION, 1, 1),
                List.of(new SessionEntry(1, RUN, committed, NOW, Map.of())), java.util.Optional.empty()));

        var result = reconciliation.get(5, TimeUnit.SECONDS);
        assertThat(result).extracting(SessionInputItem::status)
            .containsExactly(SessionInputStatus.CONSUMED, SessionInputStatus.PENDING);
        assertThat(result).extracting(SessionInputItem::message).containsExactly(committed, edited);
        var restarted = new ProductSessionInputInbox(state, workspace, clock);
        assertThat(restarted.snapshot(SESSION)).isEqualTo(result);
        assertThat(restarted.snapshot(another)).extracting(SessionInputItem::message).containsExactly(editable);
    }

    @Test
    void delayedReconciliationDoesNotResurrectADeletedSession() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-reconcile-delete"));
        Path state = temporary.resolve("state-reconcile-delete");
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        var inbox = new ProductSessionInputInbox(state, workspace, clock);
        AgentMessage message = AgentMessage.user(MessageId.of("deleted"), "committed input");
        inbox.offer(SESSION, RUN, SessionInputPlacement.STEERING, message);
        inbox.claim(SESSION, RUN, SessionInputPlacement.STEERING);
        var observation = new CompletableFuture<SessionPage>();
        var reconciliation = inbox.reconcileStoppedRun(SESSION, RUN, journal(observation,
                () -> assertThat(inbox.snapshot(SESSION)).hasSize(1))).toCompletableFuture();
        assertThat(reconciliation.isDone()).isFalse();

        new ProductSessionInputInbox(state, workspace, clock).delete(SESSION);
        observation.complete(new SessionPage(new SessionHead(SESSION, 1), new SessionCursor(SESSION, 1, 1),
                List.of(new SessionEntry(1, RUN, message, NOW, Map.of())), java.util.Optional.empty()));

        assertThat(reconciliation.get(5, TimeUnit.SECONDS)).isEmpty();
        assertThat(new ProductSessionInputInbox(state, workspace, clock).snapshot(SESSION)).isEmpty();
    }

    private static SessionStore journal(CompletableFuture<SessionPage> observation, Runnable duringRead) {
        return new SessionStore() {
            @Override
            public CompletionStage<SessionHead> head(SessionId sessionId) {
                throw new AssertionError("The first page selects the journal snapshot");
            }

            @Override
            public CompletionStage<SessionPage> page(SessionCursor cursor, int maximum) {
                assertThat(cursor).isEqualTo(SessionCursor.start(SESSION));
                duringRead.run();
                return observation;
            }

            @Override
            public CompletionStage<SessionCommit> append(SessionId sessionId, long expectedVersion,
                    List<SessionEntry> entries) {
                throw new AssertionError("Reconciliation only reads the journal");
            }
        };
    }

    @Test
    void overBudgetSerializedStateCannotReplaceTheLastReadableSnapshot() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-read-bound"));
        Path state = temporary.resolve("state-read-bound");
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        var inbox = new ProductSessionInputInbox(state, workspace, clock);
        AgentMessage retained = AgentMessage.user(MessageId.of("retained"), "must survive rejected write");
        inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP, retained);
        Map<String, String> attributes = new java.util.LinkedHashMap<>();
        for (int i = 0; i < 24; i++) {
            attributes.put("key" + i, "value");
        }
        var part = new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.REFERENCE, "", "file",
                "workspace-ref:" + "a".repeat(64), "file.java", attributes);
        var prompt = new AppProtocol.ProductPromptSubmission(1, java.util.Collections.nCopies(256, part),
                List.of(), Map.of());

        boolean rejected = false;
        for (int i = 0; i < 24; i++) {
            try {
                inbox.preparePrompt(SESSION, MessageId.of("prepared-" + i), prompt);
            } catch (IllegalStateException limit) {
                assertThat(limit).hasMessage("Could not publish Session input state");
                assertThat(limit.getCause()).isInstanceOf(tools.jackson.core.JacksonException.class);
                rejected = true;
                break;
            }
        }

        assertThat(rejected).isTrue();
        var restarted = new ProductSessionInputInbox(state, workspace, clock);
        assertThat(restarted.snapshot(SESSION)).extracting(SessionInputItem::message).containsExactly(retained);
    }


    @Test
    void corruptPersistedIdentityOrOrderIsRejectedBeforeReadOrMutation() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-corrupt-inbox"));
        Path state = temporary.resolve("state-corrupt-inbox");
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        var inbox = new ProductSessionInputInbox(state, workspace, clock);
        AgentMessage first = AgentMessage.user(MessageId.of("first-corrupt"), "first");
        AgentMessage second = AgentMessage.user(MessageId.of("second-corrupt"), "second");
        inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP, first);
        inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP, second);
        Path stateFile;
        try (var files = Files.walk(state)) {
            stateFile = files.filter(path -> path.getFileName().toString().endsWith(".json"))
                .findFirst().orElseThrow();
        }
        String valid = Files.readString(stateFile);
        assertThat(valid).contains("\"messageId\":\"second-corrupt\"", "\"ordinal\":1", "\"ordinal\":2");
        List<String> corruptions = List.of(
                valid.replace("\"messageId\":\"second-corrupt\"", "\"messageId\":\"first-corrupt\""),
                valid.replace("\"ordinal\":2", "\"ordinal\":1"),
                valid.replace("\"ordinal\":1", "\"ordinal\":3"));
        for (String corrupted : corruptions) {
            Files.writeString(stateFile, corrupted);
            var restarted = new ProductSessionInputInbox(state, workspace, clock);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> restarted.snapshot(SESSION))
                .isInstanceOf(IllegalStateException.class).hasMessage("Could not read Session input state");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> restarted.prompt(SESSION, first.id()))
                .isInstanceOf(IllegalStateException.class).hasMessage("Could not read Session input state");
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> restarted.claim(SESSION, RUN, SessionInputPlacement.FOLLOW_UP))
                .isInstanceOf(IllegalStateException.class).hasMessage("Could not read Session input state");
            assertThat(Files.readString(stateFile)).isEqualTo(corrupted);
        }
        Files.writeString(stateFile, valid);
        assertThat(new ProductSessionInputInbox(state, workspace, clock).snapshot(SESSION))
            .extracting(SessionInputItem::message).containsExactly(first, second);
    }

    @Test
    void nullPreparedPromptCollectionIsRejectedClosedAfterRestart() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-null-prompts"));
        Path state = temporary.resolve("state-null-prompts");
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        var inbox = new ProductSessionInputInbox(state, workspace, clock);
        inbox.preparePrompt(SESSION, MessageId.of("prepared-null-prompts"),
                prompt("Review ", "workspace-ref:" + "a".repeat(64), "Order.java"));
        Path stateFile;
        try (var files = Files.walk(state)) {
            stateFile = files.filter(path -> path.getFileName().toString().endsWith(".json"))
                    .findFirst().orElseThrow();
        }
        String corrupted = Files.readString(stateFile).replace("\"prompts\":[", "\"prompts\":null");
        assertThat(corrupted).contains("\"prompts\":null");
        Files.writeString(stateFile, corrupted);

        var restarted = new ProductSessionInputInbox(state, workspace, clock);
        assertThatThrownBy(() -> restarted.snapshot(SESSION))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Could not read Session input state");
        assertThat(Files.readString(stateFile)).isEqualTo(corrupted);
    }

    @Test
    void optimisticEditAndDiscardArePersistedAsAuthoritativeOutcomes() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-edit"));
        Path state = temporary.resolve("state-edit");
        ProductSessionInputInbox inbox =
                new ProductSessionInputInbox(state, workspace, Clock.fixed(NOW, ZoneOffset.UTC));
        AgentMessage original = AgentMessage.user(MessageId.of("editable-input"), "original");
        inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP, original);
        SessionInputItem item = inbox.snapshot(SESSION).get(0);

        assertThat(inbox
            .replace(SESSION, original.id(), item.revision(), AgentMessage.user(original.id(), "edited"))
            .outcome())
            .isEqualTo(SessionInputMutationOutcome.APPLIED);
        SessionInputItem edited = inbox.snapshot(SESSION).get(0);
        assertThat(inbox.discard(SESSION, original.id(), edited.revision()).outcome())
            .isEqualTo(SessionInputMutationOutcome.APPLIED);

        ProductSessionInputInbox restarted =
                new ProductSessionInputInbox(state, workspace, Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(restarted.snapshot(SESSION))
            .singleElement()
            .satisfies(value -> {
                assertThat(value.message().requireTextOnly()).isEqualTo("edited");
                assertThat(value.status()).isEqualTo(SessionInputStatus.DISCARDED);
            });
    }

    @Test
    void structuredPromptAndCanonicalReplacementCommitTogetherAcrossRestart() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-structured"));
        Path state = temporary.resolve("state-structured");
        ProductSessionInputInbox inbox =
                new ProductSessionInputInbox(state, workspace, Clock.fixed(NOW, ZoneOffset.UTC));
        MessageId identity = MessageId.of("structured-input");
        AppProtocol.ProductPromptSubmission original =
                prompt("Fix ", "workspace-ref:" + "a".repeat(64), "OrderService.java");
        inbox.preparePrompt(SESSION, identity, original);
        inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP,
                AgentMessage.user(identity, "Fix @file:src/OrderService.java"));

        ProductSessionInputInbox restarted =
                new ProductSessionInputInbox(state, workspace, Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(restarted.prompt(SESSION, identity)).contains(new CodeSessionInputPrompt(original, true));

        AppProtocol.ProductPromptSubmission edited =
                prompt("Review ", "workspace-ref:" + "b".repeat(64), "OrderController.java");
        AgentMessage canonical = AgentMessage.user(identity, "Review @file:src/OrderController.java");
        long revision = restarted.snapshot(SESSION).get(0).revision();
        assertThat(restarted.replacePrompt(SESSION, identity, revision, edited, canonical).outcome())
            .isEqualTo(SessionInputMutationOutcome.APPLIED);

        ProductSessionInputInbox afterEdit =
                new ProductSessionInputInbox(state, workspace, Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(afterEdit.snapshot(SESSION))
            .singleElement()
            .extracting(item -> item.message().requireTextOnly())
            .isEqualTo(canonical.requireTextOnly());
        assertThat(afterEdit.prompt(SESSION, identity)).contains(new CodeSessionInputPrompt(edited, true));
    }

    @Test
    void replayUsesOnlySubmittedPromptsBoundToRetainedCanonicalItems() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-binding"));
        Path state = temporary.resolve("state-binding");
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        var inbox = new ProductSessionInputInbox(state, workspace, clock);
        MessageId id = MessageId.of("review");
        var submitted = prompt("Fix ", "workspace-ref:" + "a".repeat(64), "OrderService.java");
        var original = AgentMessage.user(id, "Fix @file:src/OrderService.java");
        inbox.preparePrompt(SESSION, id, submitted);
        assertThat(inbox.binding(SESSION, id)).isEmpty();
        inbox.offer(SESSION, RUN, SessionInputPlacement.FOLLOW_UP, original);
        var replacement = AgentMessage.user(id, "New text");
        assertThat(inbox.replace(SESSION, id, 2, replacement).outcome())
            .isEqualTo(SessionInputMutationOutcome.REVISION_CONFLICT);
        assertThat(inbox.binding(SESSION, id).orElseThrow().prompt()).contains(submitted);
        assertThat(inbox.replace(SESSION, id, 1, replacement).outcome()).isEqualTo(SessionInputMutationOutcome.APPLIED);
        assertThat(inbox.binding(SESSION, id).orElseThrow().prompt()).isEmpty();
        assertThat(inbox.prompt(SESSION, id)).contains(CodeSessionInputPrompt.canonicalText(replacement));

        assertThat(inbox.replacePrompt(SESSION, id, 2, submitted, original).outcome())
            .isEqualTo(SessionInputMutationOutcome.APPLIED);
        assertThat(inbox.discard(SESSION, id, 3).outcome()).isEqualTo(SessionInputMutationOutcome.APPLIED);
        var restarted = new ProductSessionInputInbox(state, workspace, clock);
        assertThat(restarted.prompt(SESSION, id)).isEmpty();
        var binding = restarted.binding(SESSION, id).orElseThrow();
        assertThat(binding.prompt()).contains(submitted);
        assertThat(binding.item().status()).isEqualTo(SessionInputStatus.DISCARDED);
    }

    @Test
    void repositoryControlledInboxStateIsRejected() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-controlled"));

        assertThat(ProductSessionInputInbox.isWorkspaceControlled(workspace.resolve("state"), workspace)).isTrue();
    }

    @Test
    void deletingAnAbsentExactSessionCannotRemoveAnotherSessionsInput() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-delete-exact"));
        Path state = temporary.resolve("state-delete-exact");
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        SessionId retained = SessionId.of("session?");
        SessionId distinct = SessionId.of("session" + (char) 0xD800);
        AgentMessage message = AgentMessage.user(MessageId.of("input"), "Retained input");
        ProductSessionInputInbox inbox = new ProductSessionInputInbox(state, workspace, clock);
        inbox.offer(retained, RUN, SessionInputPlacement.FOLLOW_UP, message);
        assertThat(inbox.snapshot(retained)).extracting(SessionInputItem::message).containsExactly(message);
        inbox.delete(distinct);
        assertThat(new ProductSessionInputInbox(state, workspace, clock).snapshot(retained))
                .extracting(SessionInputItem::message).containsExactly(message);
    }

    @Test
    void distinctAcceptedSessionCodeUnitsKeepIndependentInputAcrossRestart() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace-session-exact"));
        Path state = temporary.resolve("state-session-exact");
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        SessionId firstSession = SessionId.of("session?");
        SessionId secondSession = SessionId.of("session" + (char) 0xD800);
        AgentMessage first = AgentMessage.user(MessageId.of("input"), "First input");
        AgentMessage second = AgentMessage.user(MessageId.of("input"), "Second input");
        ProductSessionInputInbox inbox = new ProductSessionInputInbox(state, workspace, clock);
        inbox.offer(firstSession, RUN, SessionInputPlacement.FOLLOW_UP, first);
        inbox.offer(secondSession, RUN, SessionInputPlacement.FOLLOW_UP, second);
        ProductSessionInputInbox restarted = new ProductSessionInputInbox(state, workspace, clock);
        assertThat(restarted.snapshot(firstSession)).extracting(SessionInputItem::message).containsExactly(first);
        assertThat(restarted.snapshot(secondSession)).extracting(SessionInputItem::message).containsExactly(second);
        restarted.delete(firstSession);
        ProductSessionInputInbox afterDelete = new ProductSessionInputInbox(state, workspace, clock);
        assertThat(afterDelete.snapshot(firstSession)).isEmpty();
        assertThat(afterDelete.snapshot(secondSession)).extracting(SessionInputItem::message).containsExactly(second);
    }

    private static AppProtocol.ProductPromptSubmission prompt(String text, String referenceId, String label) {
        return new AppProtocol.ProductPromptSubmission(1,
                List.of(new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT, text, "", "", "",
                                Map.of()),
                        new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.REFERENCE, "", "file",
                                referenceId, label, Map.of("path", "src/" + label))), List.of(), Map.of());
    }
}
