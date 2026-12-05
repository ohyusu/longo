package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import java.net.URI;
import java.util.Optional;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.harness.session.SessionAppendRejectedException;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InMemorySessionStoreTest extends SessionStoreConformanceCorpus {
    @Override
    protected SessionStore newStore() {
        return new InMemorySessionStore();
    }

    @Test
    void rejectsCountCapacityWithoutMutatingExistingSessions() {
        InMemorySessionStore store = new InMemorySessionStore(1, 1, 1_024);
        SessionId first = SessionId.of("session_1");
        store.append(first, 0, List.of(entry(1, "one"))).toCompletableFuture().join();

        assertRejected(() -> store.append(first, 1, List.of(entry(2, "two"))).toCompletableFuture().join(),
                "session.capacity-entries");
        assertRejected(() -> store
                    .append(SessionId.of("session_2"), 0, List.of(entry(1, "other")))
                    .toCompletableFuture()
                    .join(), "session.capacity-sessions");

        assertThat(store.page(SessionCursor.start(first), 10).toCompletableFuture().join().entries())
            .extracting(value -> value.message().requireTextOnly())
            .containsExactly("one");
    }

    @Test
    void rejectsCharacterCapacityAtomically() {
        InMemorySessionStore store = new InMemorySessionStore(10, 10, 1_024);
        SessionId id = SessionId.of("session_1");

        assertRejected(() -> store.append(id, 0, List.of(entry(1, "x".repeat(1_011)))).toCompletableFuture().join(),
                "session.capacity-characters");

        assertThat(store.head(id).toCompletableFuture().join().version()).isZero();
    }

    @Test
    void toolFailureEvidenceCountsTowardCapacityWithoutReservingRejectedIdentities() {
        SessionId id = SessionId.of("session_1");
        InMemorySessionStore store = new InMemorySessionStore(1, 2, 1_024);
        SessionEntry enlarged = toolEntry("E".repeat(128));

        assertRejected(() -> store.append(id, 0, List.of(enlarged)).toCompletableFuture().join(),
                "session.capacity-characters");
        assertThat(store.head(id).toCompletableFuture().join().version()).isZero();

        SessionEntry bounded = toolEntry("E");
        store.append(id, 0, List.of(bounded)).toCompletableFuture().join();
        assertThat(store.page(SessionCursor.start(id), 2).toCompletableFuture().join().entries())
            .containsExactly(bounded);
    }

    @Test
    void resourceExpiryCountsTowardCapacityAtTheBoundary() {
        SessionId id = SessionId.of("session_1");
        InMemorySessionStore store = new InMemorySessionStore(1, 2, 1_024);
        SessionEntry enlarged = resourceEntry(Optional.of(Instant.parse("2026-12-01T00:00:00Z")));

        assertRejected(() -> store.append(id, 0, List.of(enlarged)).toCompletableFuture().join(),
                "session.capacity-characters");
        assertThat(store.head(id).toCompletableFuture().join().version()).isZero();

        SessionEntry bounded = resourceEntry(Optional.empty());
        store.append(id, 0, List.of(bounded)).toCompletableFuture().join();
        assertThat(store.page(SessionCursor.start(id), 2).toCompletableFuture().join().entries())
            .containsExactly(bounded);
    }

    private static SessionEntry toolEntry(String errorCode) {
        ToolResult result = ToolResult.terminalFailure(errorCode, "x".repeat(900));
        AgentMessage message = AgentMessage.tool(MessageId.of("msg_1"), ToolCallId.of("call_1"),
                result.payload(), ToolResultFact.from("lookup", result), Map.of());
        return new SessionEntry(1, RunId.of("run_1"), message, Instant.EPOCH, Map.of());
    }

    private static SessionEntry resourceEntry(Optional<Instant> expiresAt) {
        var reference = new ResourceDescriptor.Reference(URI.create("https://example.com/document.txt"),
                "text/plain", expiresAt, Optional.empty());
        AgentMessage message = AgentMessage.builder(MessageId.of("msg_1"), MessageRole.USER)
            .content(List.of(MessageContent.text("x".repeat(968)), new MessageContent.Resource(reference)))
            .build();
        return new SessionEntry(1, RunId.of("run_1"), message, Instant.EPOCH, Map.of());
    }

    @Test
    void cursorKeepsOneSnapshotWhileConcurrentAppendsContinue() {
        InMemorySessionStore store = new InMemorySessionStore();
        SessionId id = SessionId.of("session_1");
        store.append(id, 0, List.of(entry(1, "one"), entry(2, "two"))).toCompletableFuture().join();

        var first = store.page(SessionCursor.start(id), 1).toCompletableFuture().join();
        store.append(id, 2, List.of(entry(3, "three"))).toCompletableFuture().join();
        var second = store.page(first.nextCursor().orElseThrow(), 1).toCompletableFuture().join();

        assertThat(first.head().version()).isEqualTo(2);
        assertThat(second.head()).isEqualTo(first.head());
        assertThat(second.entries())
            .extracting(value -> value.message().requireTextOnly())
            .containsExactly("two");
        assertThat(second.complete()).isTrue();
        assertThat(store.head(id).toCompletableFuture().join().version()).isEqualTo(3);
    }

    @Test
    @Timeout(30)
    void longSessionProtocolPagesTenThousandFactsWithoutDrift() {
        InMemorySessionStore store = new InMemorySessionStore(1, 10_001, 4_194_304);
        SessionId id = SessionId.of("long_session");
        List<SessionEntry> entries = new ArrayList<>(10_000);
        for (int index = 1; index <= 10_000; index++) {
            entries.add(entry(index, "fact-" + index));
        }
        store.append(id, 0, entries).toCompletableFuture().join();

        SessionCursor cursor = SessionCursor.start(id);
        long expectedSequence = 1;
        int pageCount = 0;
        do {
            var page = store.page(cursor, 257).toCompletableFuture().join();
            if (pageCount == 0) {
                store.append(id, 10_000, List.of(entry(10_001, "new-head"))).toCompletableFuture().join();
            }
            assertThat(page.head().version()).isEqualTo(10_000);
            for (SessionEntry value : page.entries()) {
                assertThat(value.sequence()).isEqualTo(expectedSequence++);
            }
            pageCount++;
            if (page.complete()) {
                break;
            }
            cursor = page.nextCursor().orElseThrow();
        } while (true);

        assertThat(expectedSequence).isEqualTo(10_001);
        assertThat(pageCount).isEqualTo(39);
        assertThat(store.head(id).toCompletableFuture().join().version()).isEqualTo(10_001);
    }

    private static SessionEntry entry(long sequence, String text) {
        return new SessionEntry(sequence, RunId.of("run_1"), AgentMessage.user(MessageId.of("msg_" + sequence), text),
                Instant.EPOCH, Map.of());
    }

    private static void assertRejected(Runnable operation, String reasonCode) {
        assertThatThrownBy(operation::run)
            .isInstanceOf(CompletionException.class)
            .cause()
            .isInstanceOf(SessionAppendRejectedException.class)
            .satisfies(failure -> assertThat(((SessionAppendRejectedException) failure).reasonCode())
                .isEqualTo(reasonCode));
    }
}
