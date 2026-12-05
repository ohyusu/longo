package io.github.ohyusu.longo.harness.session;

import java.util.ArrayList;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Shared semantic corpus for storage-private {@link SessionStore}
 * implementations. Persistence encodings deliberately remain adapter-owned.
 */
public abstract class SessionStoreConformanceCorpus {
    private static final Instant AT = Instant.parse("2026-08-20T12:34:56.123456789Z");

    /**
     * Returns a fresh, isolated store for one inherited test.
     */
    protected abstract SessionStore newStore();

    @Test
    final void roundTripsEveryCausalMessageFieldInOrder() {
        SessionStore store = newStore();
        SessionId id = SessionId.of("corpus-roundtrip");
        ToolCall call = new ToolCall(ToolCallId.of("corpus-call"), "inventory.lookup", "{\"sku\":\"A-1\"}",
                Map.of("provider.call-id", "provider-42"));
        AgentMessage assistant = AgentMessage.assistantWithContinuation(MessageId.of("corpus-assistant"), "checking",
                List.of(call),
                new ProviderContinuation("provider-a", Optional.of("model-a"), "provider-a/continuation-v1",
                        "opaque-private-state"));
        AgentMessage tool = AgentMessage.toolStructured(MessageId.of("corpus-tool"), call.id(), "available",
                "{\"available\":true,\"quantity\":2}",
                ToolResultFact.from(call.toolName(),
                        ToolResult.accepted(ToolResult.successStructured("available",
                                "{\"available\":true,\"quantity\":2}"))), Map.of("projection", "exact"));
        ToolResult rejected = ToolResult.rejected(ToolResult.successJson("{\"wrong\":true}"), "TOOL_OUTPUT_INVALID",
                "Result did not match the output schema");
        AgentMessage rejectedTool = AgentMessage.tool(MessageId.of("corpus-rejected-tool"), call.id(),
                rejected.requireTextOnly(), ToolResultFact.from(call.toolName(), rejected),
                Map.of("projection", "rejected"));
        List<SessionEntry> expected =
                List.of(entry(1, assistant, "assistant"), entry(2, tool, "tool"), entry(3, rejectedTool, "tool"));

        SessionCommit commit = store.append(id, 0, expected).toCompletableFuture().join();

        assertThat(commit.previousVersion()).isZero();
        assertThat(commit.appendedEntryCount()).isEqualTo(3);
        assertThat(load(store, id, 1)).containsExactlyElementsOf(expected);
    }

    @Test
    final void cursorRemainsBoundWhileTheHeadAdvances() {
        SessionStore store = newStore();
        SessionId id = SessionId.of("corpus-snapshot");
        store.append(id, 0, List.of(userEntry(1, "one"), userEntry(2, "two"))).toCompletableFuture().join();

        SessionPage first = store.page(SessionCursor.start(id), 1).toCompletableFuture().join();
        store.append(id, 2, List.of(userEntry(3, "three"))).toCompletableFuture().join();
        SessionPage second = store.page(first.nextCursor().orElseThrow(), 1).toCompletableFuture().join();

        assertThat(first.head().version()).isEqualTo(2);
        assertThat(second.head()).isEqualTo(first.head());
        assertThat(second.entries()).containsExactly(userEntry(2, "two"));
        assertThat(second.complete()).isTrue();
        assertThat(store.head(id).toCompletableFuture().join().version()).isEqualTo(3);
    }

    @Test
    final void staleWriterFailsWithoutChangingCommittedTruth() {
        SessionStore store = newStore();
        SessionId id = SessionId.of("corpus-conflict");
        store.append(id, 0, List.of(userEntry(1, "winner"))).toCompletableFuture().join();

        assertThatThrownBy(() -> store.append(id, 0, List.of(userEntry(1, "loser"))).toCompletableFuture().join())
            .isInstanceOf(CompletionException.class)
            .cause()
            .isInstanceOf(SessionConflictException.class);
        assertThat(load(store, id, 10)).containsExactly(userEntry(1, "winner"));
    }

    @Test
    final void malformedBatchIsRejectedAtomically() {
        SessionStore store = newStore();
        SessionId id = SessionId.of("corpus-invalid-batch");

        assertThatThrownBy(() -> store
            .append(id, 0, List.of(userEntry(2, "non-contiguous")))
            .toCompletableFuture()
            .join())
            .isInstanceOfAny(IllegalArgumentException.class, CompletionException.class);
        assertThat(store.head(id).toCompletableFuture().join().version()).isZero();
    }

    private static List<SessionEntry> load(SessionStore store, SessionId id, int pageSize) {
        ArrayList<SessionEntry> entries = new ArrayList<>();
        SessionCursor cursor = SessionCursor.start(id);
        while (true) {
            SessionPage page = store.page(cursor, pageSize).toCompletableFuture().join();
            entries.addAll(page.entries());
            if (page.complete()) {
                return List.copyOf(entries);
            }
            cursor = page.nextCursor().orElseThrow();
        }
    }

    private static SessionEntry userEntry(long sequence, String text) {
        return entry(sequence, AgentMessage.user(MessageId.of("corpus-user-" + sequence), text), "user");
    }

    private static SessionEntry entry(long sequence, AgentMessage message, String kind) {
        return new SessionEntry(sequence, RunId.of("corpus-run"), message, AT.plusNanos(sequence), Map.of("kind", kind));
    }
}
