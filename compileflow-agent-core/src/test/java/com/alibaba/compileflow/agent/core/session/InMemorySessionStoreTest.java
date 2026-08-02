package com.alibaba.compileflow.agent.core.session;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.SessionId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.session.SessionAppendRejectedException;
import com.alibaba.compileflow.agent.api.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InMemorySessionStoreTest {

    @Test
    void rejectsCountCapacityWithoutMutatingExistingSessions() {
        InMemorySessionStore store = new InMemorySessionStore(1, 1, 1_024);
        SessionId first = SessionId.of("session_1");
        store.append(first, 0, List.of(entry(1, "one")))
                .toCompletableFuture().join();

        assertRejected(
                () -> store.append(
                        first, 1, List.of(entry(2, "two")))
                        .toCompletableFuture().join(),
                "session.capacity-entries");
        assertRejected(
                () -> store.append(
                        SessionId.of("session_2"),
                        0,
                        List.of(entry(1, "other")))
                        .toCompletableFuture().join(),
                "session.capacity-sessions");

        assertThat(store.load(first).toCompletableFuture().join().entries())
                .extracting(value -> value.message().text())
                .containsExactly("one");
    }

    @Test
    void rejectsCharacterCapacityAtomically() {
        InMemorySessionStore store =
                new InMemorySessionStore(10, 10, 1_024);
        SessionId id = SessionId.of("session_1");

        assertRejected(
                () -> store.append(
                        id,
                        0,
                        List.of(entry(1, "x".repeat(1_011))))
                        .toCompletableFuture().join(),
                "session.capacity-characters");

        assertThat(store.load(id).toCompletableFuture().join().version())
                .isZero();
    }

    private static SessionEntry entry(long sequence, String text) {
        return new SessionEntry(
                sequence,
                RunId.of("run_1"),
                AgentMessage.user(MessageId.of("msg_" + sequence), text),
                Instant.EPOCH,
                Map.of());
    }

    private static void assertRejected(
            Runnable operation, String reasonCode) {
        assertThatThrownBy(operation::run)
                .isInstanceOf(CompletionException.class)
                .cause()
                .isInstanceOf(SessionAppendRejectedException.class)
                .satisfies(failure -> assertThat(
                        ((SessionAppendRejectedException) failure)
                                .reasonCode())
                        .isEqualTo(reasonCode));
    }
}
