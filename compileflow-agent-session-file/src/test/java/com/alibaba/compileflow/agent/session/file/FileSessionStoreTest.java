package com.alibaba.compileflow.agent.session.file;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.SessionId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.session.SessionConflictException;
import com.alibaba.compileflow.agent.api.session.SessionAppendRejectedException;
import com.alibaba.compileflow.agent.api.session.SessionEntry;
import com.alibaba.compileflow.agent.api.session.SessionSnapshot;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileSessionStoreTest {

    private static final Instant NOW = Instant.parse("2026-08-01T00:00:00Z");

    @TempDir
    Path directory;

    @Test
    void rejectsAConfiguredSnapshotLimitThatCouldExhaustLocalMemory() {
        assertThatThrownBy(() -> new FileSessionStore(
                directory, 64L * 1024 * 1024 + 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("64 MiB");
    }

    @Test
    void rejectsOversizedAppendBeforeReplacingTheSnapshot() {
        SessionId sessionId = SessionId.of("bounded-file-session");
        FileSessionStore store = new FileSessionStore(directory, 1_024);

        assertThatThrownBy(() -> store.append(
                sessionId,
                0,
                List.of(new SessionEntry(
                        1,
                        RunId.of("run_large"),
                        AgentMessage.user(
                                MessageId.of("message_large"),
                                "x".repeat(2_000)),
                        NOW,
                        Map.of())))
                .toCompletableFuture().join())
                .hasCauseInstanceOf(SessionAppendRejectedException.class);
        assertThat(store.load(sessionId).toCompletableFuture().join().version())
                .isZero();
    }

    @Test
    void roundTripsCompleteMessageShapeAcrossStoreInstances() {
        SessionId sessionId = SessionId.of("session/with-sensitive-id");
        ToolCall call = new ToolCall(
                ToolCallId.of("call_1"), "lookup", "{\"id\":\"A-1\"}");
        AgentMessage message = new AgentMessage(
                MessageId.of("message_1"),
                com.alibaba.compileflow.agent.api.message.MessageRole.ASSISTANT,
                "checking",
                List.of(call),
                Optional.empty(),
                Map.of("provider", "test"));
        SessionEntry entry = new SessionEntry(
                1,
                RunId.of("run_1"),
                message,
                NOW,
                Map.of("kind", "assistant"));

        new FileSessionStore(directory).append(
                sessionId, 0, List.of(entry)).toCompletableFuture().join();
        SessionSnapshot loaded = new FileSessionStore(directory)
                .load(sessionId).toCompletableFuture().join();

        assertThat(loaded.version()).isEqualTo(1);
        assertThat(loaded.entries()).containsExactly(entry);
        assertThat(directory.resolve("session")).doesNotExist();
        assertThat(dataFiles())
                .singleElement()
                .satisfies(path -> assertThat(path.getFileName().toString())
                        .matches("[0-9a-f]{64}\\.jsonl"));
    }

    @Test
    void roundTripsCanonicalStructuredToolJsonLosslessly() {
        SessionId sessionId = SessionId.of("structured-tool-result");
        AgentMessage message = AgentMessage.toolStructured(
                MessageId.of("message_tool"),
                ToolCallId.of("call_1"),
                "Order is paid",
                "{\"status\":\"PAID\",\"amount\":12.50}",
                Map.of("tool.name", "lookup"));
        SessionEntry entry = new SessionEntry(
                1, RunId.of("run_1"), message, NOW, Map.of());

        new FileSessionStore(directory).append(
                sessionId, 0, List.of(entry)).toCompletableFuture().join();
        SessionSnapshot loaded = new FileSessionStore(directory)
                .load(sessionId).toCompletableFuture().join();

        assertThat(loaded.entries()).containsExactly(entry);
        assertThat(loaded.entries().get(0).message().structuredJson())
                .contains("{\"status\":\"PAID\",\"amount\":12.50}");
        assertThat(readOnlyDataFile())
                .contains("\"schema\":\"compileflow-agent-session-entry/2\"")
                .contains("\"structuredJson\":");
    }

    @Test
    void stillReadsVersionOneEntriesWithoutStructuredJson() throws IOException {
        SessionId sessionId = SessionId.of("legacy-v1");
        SessionEntry entry = entry(1, "legacy");
        FileSessionStore store = new FileSessionStore(directory);
        store.append(sessionId, 0, List.of(entry))
                .toCompletableFuture().join();
        Path data = dataFiles().get(0);
        String versionOne = Files.readString(data)
                .replace(
                        "compileflow-agent-session-entry/2",
                        "compileflow-agent-session-entry/1")
                .replace(",\"structuredJson\":null", "");
        Files.writeString(data, versionOne);

        assertThat(store.load(sessionId).toCompletableFuture().join().entries())
                .containsExactly(entry);
    }

    @Test
    void optimisticAppendAllowsExactlyOneConcurrentWriter() throws Exception {
        SessionId sessionId = SessionId.of("shared");
        FileSessionStore firstStore = new FileSessionStore(directory);
        FileSessionStore secondStore = new FileSessionStore(directory);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        var executor = Executors.newFixedThreadPool(2);
        try {
            var first = executor.submit(() -> appendAfterBarrier(
                    firstStore, sessionId, entry(1, "first"), ready, start));
            var second = executor.submit(() -> appendAfterBarrier(
                    secondStore, sessionId, entry(1, "second"), ready, start));
            assertThat(ready.await(1, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<Object> outcomes = List.of(first.get(), second.get());
            assertThat(outcomes)
                    .filteredOn(SessionSnapshot.class::isInstance)
                    .hasSize(1);
            assertThat(outcomes)
                    .filteredOn(SessionConflictException.class::isInstance)
                    .hasSize(1);
            assertThat(firstStore.load(sessionId).toCompletableFuture().join()
                    .version()).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void failsClosedOnCorruptOrPartialJsonl() throws IOException {
        SessionId sessionId = SessionId.of("corrupt");
        FileSessionStore store = new FileSessionStore(directory);
        store.append(sessionId, 0, List.of(entry(1, "valid")))
                .toCompletableFuture().join();
        Path data = dataFiles().get(0);
        Files.writeString(data, "{\"schema\":\"partial");

        assertThatThrownBy(() -> store.load(sessionId)
                .toCompletableFuture().join())
                .hasCauseInstanceOf(FileSessionStoreException.class);
    }

    @Test
    void rejectsSequenceNumbersOutsideTheExactLongRange() throws IOException {
        SessionId sessionId = SessionId.of("oversized-sequence");
        FileSessionStore store = new FileSessionStore(directory);
        store.append(sessionId, 0, List.of(entry(1, "valid")))
                .toCompletableFuture().join();
        Path data = dataFiles().get(0);
        String original = Files.readString(data);
        String oversized = original.replace(
                "\"sequence\":1",
                "\"sequence\":18446744073709551617");
        assertThat(oversized).isNotEqualTo(original);
        Files.writeString(data, oversized);

        assertThatThrownBy(() -> store.load(sessionId)
                .toCompletableFuture().join())
                .hasCauseInstanceOf(FileSessionStoreException.class);
    }

    @Test
    void rejectsUnknownVersionedFieldsInsteadOfSilentlyIgnoringTypos()
            throws IOException {
        SessionId sessionId = SessionId.of("unknown-field");
        FileSessionStore store = new FileSessionStore(directory);
        store.append(sessionId, 0, List.of(entry(1, "valid")))
                .toCompletableFuture().join();
        Path data = dataFiles().get(0);
        String original = Files.readString(data);
        Files.writeString(data, original.replace(
                "\"sequence\":1",
                "\"sequnce\":1,\"sequence\":1"));

        assertThatThrownBy(() -> store.load(sessionId)
                .toCompletableFuture().join())
                .hasCauseInstanceOf(FileSessionStoreException.class)
                .hasMessageContaining("Unknown entry property");
    }

    @Test
    void versionTwoRequiresNullableFieldsAndBoundsJsonNesting()
            throws IOException {
        SessionId sessionId = SessionId.of("strict-v2");
        FileSessionStore store = new FileSessionStore(directory);
        store.append(sessionId, 0, List.of(entry(1, "valid")))
                .toCompletableFuture().join();
        Path data = dataFiles().get(0);
        String original = Files.readString(data);

        String missingResponseId = original.replace(
                ",\"inResponseTo\":null", "");
        assertThat(missingResponseId).isNotEqualTo(original);
        Files.writeString(data, missingResponseId);
        assertThatThrownBy(() -> store.load(sessionId)
                .toCompletableFuture().join())
                .hasCauseInstanceOf(FileSessionStoreException.class);

        String missingStructuredJson = original.replace(
                ",\"structuredJson\":null", "");
        assertThat(missingStructuredJson).isNotEqualTo(original);
        Files.writeString(data, missingStructuredJson);
        assertThatThrownBy(() -> store.load(sessionId)
                .toCompletableFuture().join())
                .hasCauseInstanceOf(FileSessionStoreException.class);

        String nested = "[".repeat(20) + "null" + "]".repeat(20);
        String excessiveNesting = original.replace(
                "\"structuredJson\":null",
                "\"structuredJson\":" + nested);
        assertThat(excessiveNesting).isNotEqualTo(original);
        Files.writeString(data, excessiveNesting);
        assertThatThrownBy(() -> store.load(sessionId)
                .toCompletableFuture().join())
                .hasCauseInstanceOf(FileSessionStoreException.class);
    }

    private Object appendAfterBarrier(
            FileSessionStore store,
            SessionId sessionId,
            SessionEntry entry,
            CountDownLatch ready,
            CountDownLatch start) throws Exception {
        ready.countDown();
        start.await(1, TimeUnit.SECONDS);
        try {
            return store.append(sessionId, 0, List.of(entry))
                    .toCompletableFuture().join();
        } catch (java.util.concurrent.CompletionException failure) {
            return failure.getCause();
        }
    }

    private static SessionEntry entry(long sequence, String text) {
        return new SessionEntry(
                sequence,
                RunId.of("run_" + text),
                AgentMessage.user(MessageId.of("message_" + text), text),
                NOW,
                Map.of());
    }

    private List<Path> dataFiles() {
        try (var paths = Files.list(directory)) {
            return paths.filter(path ->
                            path.getFileName().toString().endsWith(".jsonl"))
                    .toList();
        } catch (IOException io) {
            throw new RuntimeException(io);
        }
    }

    private String readOnlyDataFile() {
        try {
            return Files.readString(dataFiles().get(0));
        } catch (IOException io) {
            throw new RuntimeException(io);
        }
    }
}
