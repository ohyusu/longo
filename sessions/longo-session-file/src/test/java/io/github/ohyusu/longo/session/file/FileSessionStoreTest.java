package io.github.ohyusu.longo.session.file;

import io.github.ohyusu.longo.api.message.MessageRole;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.concurrent.CompletionException;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.harness.session.SessionConflictException;
import io.github.ohyusu.longo.harness.session.SessionAppendRejectedException;
import io.github.ohyusu.longo.harness.session.SessionCommit;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionPage;
import io.github.ohyusu.longo.harness.session.SessionStore;
import io.github.ohyusu.longo.harness.session.SessionStoreConformanceCorpus;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.net.URI;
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

class FileSessionStoreTest extends SessionStoreConformanceCorpus {
    private static final Instant NOW = Instant.parse("2026-08-01T00:00:00Z");
    @TempDir
    Path directory;

    @Override
    protected SessionStore newStore() {
        return new FileSessionStore(directory);
    }

    @Test
    void acceptsF5TokenDensityWithinTheCompleteByteAndFieldDomain() {
        var metadata = new LinkedHashMap<String, String>();
        for (int i = 0; i < 128; i++) {
            metadata.put("k" + i, "v");
        }
        var calls = new ArrayList<ToolCall>();
        for (int i = 0; i < 4_096; i++) {
            calls.add(new ToolCall(ToolCallId.of("call-" + i), "tool", "{}", metadata));
        }
        SessionId id = SessionId.of("token-budget");
        var store = new FileSessionStore(directory);
        SessionEntry original =
                new SessionEntry(1, RunId.of("r"), AgentMessage.user(MessageId.of("input"), "input"), NOW, Map.of());
        store.append(id, 0, List.of(original)).toCompletableFuture().join();
        SessionEntry excessive = new SessionEntry(2, RunId.of("r"),
                AgentMessage.assistant(MessageId.of("tool-intents"), "", calls), NOW, Map.of());
        store.append(id, 1, List.of(excessive)).toCompletableFuture().join();
        assertThat(load(new FileSessionStore(directory), id).entries()).containsExactly(original, excessive);
    }

    @Test
    void embeddedResourceBoundaryRemainsReadableAndAppendableAfterReopen() {
        for (int size : new int[] {3 * 1_024 * 1_024, 3 * 1_024 * 1_024 + 1, 4 * 1_024 * 1_024, 16 * 1_024 * 1_024}) {
            byte[] bytes = new byte[size];
            bytes[0] = 1;
            bytes[size - 1] = 2;
            ResourceDescriptor.Embedded resource = ResourceDescriptor.embedded("application/octet-stream", bytes);
            SessionId sessionId = SessionId.of("resource-" + size);
            AgentMessage message =
                    AgentMessage.user(MessageId.of("resource"), List.of(MessageContent.resource(resource)));
            SessionEntry first = new SessionEntry(1, RunId.of("run-resource"), message, NOW, Map.of());
            new FileSessionStore(directory).append(sessionId, 0, List.of(first)).toCompletableFuture().join();
            FileSessionStore reopened = new FileSessionStore(directory);
            assertThat(load(reopened, sessionId).entries()).containsExactly(first);
            SessionEntry next = new SessionEntry(2, RunId.of("run-resource"),
                    AgentMessage.user(MessageId.of("next"), "next"), NOW, Map.of());
            reopened.append(sessionId, 1, List.of(next)).toCompletableFuture().join();
            assertThat(load(new FileSessionStore(directory), sessionId).entries()).containsExactly(first, next);
        }
    }

    @Test
    void roundTripsProductionContentAcrossStoreInstances() {
        SessionId sessionId = SessionId.of("resource-content");
        ResourceDescriptor.Reference reference = new ResourceDescriptor.Reference(URI.create(
                        "https://assets.example.test/input.pdf"), "application/pdf", Optional.of(NOW.plusSeconds(60)),
                Optional.of("input.pdf"));
        AgentMessage message = AgentMessage.user(MessageId.of("message_resource"),
                List.of(MessageContent.text("before"),
                        MessageContent.resource(ResourceDescriptor.embedded("image/png", new byte[] {1, 2, 3})),
                        MessageContent.text("after"), MessageContent.resource(reference),
                        MessageContent.resource(
                                new ResourceDescriptor.ProviderOwned("openai", "file_1", "application/pdf",
                                        Optional.empty()))));
        SessionEntry entry = new SessionEntry(1, RunId.of("run_resource"), message, NOW, Map.of());

        new FileSessionStore(directory).append(sessionId, 0, List.of(entry)).toCompletableFuture().join();

        assertThat(load(new FileSessionStore(directory), sessionId).entries()).containsExactly(entry);
        assertThat(readOnlyDataFile()).doesNotContain("sha256", "sizeBytes");
    }

    @Test
    void rejectsAConfiguredSnapshotLimitThatCouldExhaustLocalMemory() {
        assertThatThrownBy(() -> new FileSessionStore(directory, 64L * 1024 * 1024 + 1))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("64 MiB");
    }

    @Test
    void rejectsOversizedAppendBeforeReplacingTheSnapshot() {
        SessionId sessionId = SessionId.of("bounded-file-session");
        FileSessionStore store = new FileSessionStore(directory, 1_024);

        assertThatThrownBy(() -> store
            .append(sessionId, 0,
                    List.of(
                            new SessionEntry(1, RunId.of("run_large"),
                                    AgentMessage.user(MessageId.of("message_large"), "x".repeat(2_000)), NOW, Map.of())))
            .toCompletableFuture()
            .join())
            .hasCauseInstanceOf(SessionAppendRejectedException.class);
        assertThat(store.head(sessionId).toCompletableFuture().join().version()).isZero();
    }

    @Test
    void rejectsASymbolicLinkAtTheSessionLockBoundary() throws IOException {
        SessionId sessionId = SessionId.of("symlinked-lock");
        FileSessionStore store = new FileSessionStore(directory);
        store.append(sessionId, 0, List.of(entry(1, "initial"))).toCompletableFuture().join();
        Path lock = lockFiles().get(0);
        Path unrelated = directory.resolve("unrelated.txt");
        Files.writeString(unrelated, "must remain untouched");
        Files.delete(lock);
        Files.createSymbolicLink(lock, unrelated);

        assertThatThrownBy(() -> store.page(SessionCursor.start(sessionId), 1).toCompletableFuture().join())
            .hasCauseInstanceOf(FileSessionStoreException.class);
        assertThat(Files.readString(unrelated)).isEqualTo("must remain untouched");
    }

    @Test
    void roundTripsCompleteMessageShapeAcrossStoreInstances() {
        SessionId sessionId = SessionId.of("session/with-sensitive-id");
        ToolCall call =
                new ToolCall(ToolCallId.of("call_1"), "lookup", "{\"id\":\"A-1\"}",
                        Map.of("provider.call", "tool-use-1"));
        AgentMessage message = AgentMessage
            .builder(MessageId.of("message_1"), MessageRole.ASSISTANT)
            .text("checking")
            .toolCalls(List.of(call))
            .metadata(Map.of("provider", "test"))
            .build();
        SessionEntry entry = new SessionEntry(1, RunId.of("run_1"), message, NOW, Map.of("kind", "assistant"));

        new FileSessionStore(directory).append(sessionId, 0, List.of(entry)).toCompletableFuture().join();
        SessionPage loaded = load(new FileSessionStore(directory), sessionId);

        assertThat(loaded.head().version()).isEqualTo(1);
        assertThat(loaded.entries()).containsExactly(entry);
        assertThat(directory.resolve("session")).doesNotExist();
        assertThat(dataFiles())
            .singleElement()
            .satisfies(path -> assertThat(path.getFileName().toString()).matches("[0-9a-f]{64}\\.jsonl"));
    }

    @Test
    void roundTripsCanonicalStructuredToolJsonLosslessly() {
        SessionId sessionId = SessionId.of("structured-tool-result");
        AgentMessage message = AgentMessage.toolStructured(MessageId.of("message_tool"), ToolCallId.of("call_1"),
                "Order is paid", "{\"status\":\"PAID\",\"amount\":12.50}",
                ToolResultFact.from("lookup", ToolResult.success("Order is paid")), Map.of());
        SessionEntry entry = new SessionEntry(1, RunId.of("run_1"), message, NOW, Map.of());

        new FileSessionStore(directory).append(sessionId, 0, List.of(entry)).toCompletableFuture().join();
        SessionPage loaded = load(new FileSessionStore(directory), sessionId);

        assertThat(loaded.entries()).containsExactly(entry);
        assertThat(loaded.entries().get(0).message().toolResultPayload().orElseThrow().structuredJson())
            .contains("{\"status\":\"PAID\",\"amount\":12.50}");
        assertThat(readOnlyDataFile())
            .contains("\"schema\":\"compileflow-agent-session-entry/5\"")
            .contains("\"structuredJson\":");
    }

    @Test
    void roundTripsProviderContinuationWithoutRenderingIt() {
        SessionId sessionId = SessionId.of("provider-continuation");
        String privatePayload = "private-reasoning-state";
        ProviderContinuation continuation = new ProviderContinuation("deepseek", Optional.of("deepseek-v4-pro"),
                "deepseek.reasoning-content/1", privatePayload);
        AgentMessage message = AgentMessage.assistantWithContinuation(MessageId.of("message_reasoning"), "",
                List.of(new ToolCall(ToolCallId.of("call_reasoning"), "lookup", "{}", Map.of("provider.index", "0"))),
                continuation);
        SessionEntry entry = new SessionEntry(1, RunId.of("run_reasoning"), message, NOW, Map.of());

        new FileSessionStore(directory).append(sessionId, 0, List.of(entry)).toCompletableFuture().join();
        SessionPage loaded = load(new FileSessionStore(directory), sessionId);

        assertThat(loaded.entries()).containsExactly(entry);
        assertThat(loaded.entries().get(0).message().requireTextOnly()).isEmpty();
        assertThat(loaded.entries().get(0).message().metadata()).isEmpty();
        assertThat(loaded.entries().get(0).message().providerContinuation()).contains(continuation);
        assertThat(continuation.toString()).doesNotContain(privatePayload).contains("<redacted:");
        assertThat(readOnlyDataFile())
            .contains("\"schema\":\"compileflow-agent-session-entry/5\"")
            .contains("\"providerContinuation\":")
            .contains(privatePayload);
    }

    @Test
    void cursorKeepsOneSnapshotAcrossStoreInstancesWhileAppendsContinue() {
        SessionId sessionId = SessionId.of("paged-snapshot");
        FileSessionStore firstStore = new FileSessionStore(directory);
        FileSessionStore secondStore = new FileSessionStore(directory);
        firstStore.append(sessionId, 0, List.of(entry(1, "one"), entry(2, "two"))).toCompletableFuture().join();

        SessionPage first = firstStore.page(SessionCursor.start(sessionId), 1).toCompletableFuture().join();
        secondStore.append(sessionId, 2, List.of(entry(3, "three"))).toCompletableFuture().join();
        SessionPage second = firstStore.page(first.nextCursor().orElseThrow(), 1).toCompletableFuture().join();

        assertThat(first.head().version()).isEqualTo(2);
        assertThat(second.head()).isEqualTo(first.head());
        assertThat(second.entries())
            .extracting(value -> value.message().requireTextOnly())
            .containsExactly("two");
        assertThat(second.complete()).isTrue();
        assertThat(secondStore.head(sessionId).toCompletableFuture().join().version()).isEqualTo(3);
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
            var first =
                    executor.submit(() -> appendAfterBarrier(firstStore, sessionId, entry(1, "first"), ready, start));
            var second =
                    executor.submit(() -> appendAfterBarrier(secondStore, sessionId, entry(1, "second"), ready, start));
            assertThat(ready.await(1, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            List<Object> outcomes = List.of(first.get(), second.get());
            assertThat(outcomes).filteredOn(SessionCommit.class::isInstance).hasSize(1);
            assertThat(outcomes).filteredOn(SessionConflictException.class::isInstance).hasSize(1);
            assertThat(firstStore.head(sessionId).toCompletableFuture().join().version()).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void failsClosedOnCorruptOrPartialJsonl() throws IOException {
        SessionId sessionId = SessionId.of("corrupt");
        FileSessionStore store = new FileSessionStore(directory);
        store.append(sessionId, 0, List.of(entry(1, "valid"))).toCompletableFuture().join();
        Path data = dataFiles().get(0);
        Files.writeString(data, "{\"schema\":\"partial");

        assertThatThrownBy(() -> store.page(SessionCursor.start(sessionId), 1).toCompletableFuture().join())
            .hasCauseInstanceOf(FileSessionStoreException.class);
    }

    @Test
    void rejectsRetiredSchemasInsteadOfGuessingAMigration() throws IOException {
        SessionId sessionId = SessionId.of("retired-schema");
        FileSessionStore store = new FileSessionStore(directory);
        store.append(sessionId, 0, List.of(entry(1, "valid"))).toCompletableFuture().join();
        Path data = dataFiles().get(0);
        String current = Files.readString(data);
        String retired = current.replace("compileflow-agent-session-entry/5", "compileflow-agent-session-entry/3");
        assertThat(retired).isNotEqualTo(current);
        Files.writeString(data, retired);

        assertThatThrownBy(() -> store.page(SessionCursor.start(sessionId), 1).toCompletableFuture().join())
            .hasCauseInstanceOf(FileSessionStoreException.class)
            .satisfies(failure -> assertThat(((FileSessionStoreException) failure.getCause()).code())
                .isEqualTo("session.unsupported-schema"));
    }

    @Test
    void rejectsUnknownToolInputKindInsteadOfCoercingIt() throws IOException {
        SessionId sessionId = SessionId.of("unknown-tool-input-kind");
        ToolCall call = new ToolCall(ToolCallId.of("call_1"), "lookup", "{}", Map.of());
        AgentMessage assistant = AgentMessage.assistant(MessageId.of("message_1"), "", List.of(call));
        FileSessionStore store = new FileSessionStore(directory);
        store
            .append(sessionId, 0, List.of(new SessionEntry(1, RunId.of("run_1"), assistant, NOW, Map.of())))
            .toCompletableFuture()
            .join();
        Path data = dataFiles().get(0);
        String current = Files.readString(data);
        String unknown = current.replace("\"inputKind\":\"JSON\"", "\"inputKind\":\"YAML\"");
        assertThat(unknown).isNotEqualTo(current);
        Files.writeString(data, unknown);

        assertThatThrownBy(() -> store.page(SessionCursor.start(sessionId), 1).toCompletableFuture().join())
            .hasCauseInstanceOf(FileSessionStoreException.class)
            .satisfies(failure -> assertThat(((FileSessionStoreException) failure.getCause()).code())
                .isEqualTo("session.decode-failed"));
    }

    @Test
    void rejectsSequenceNumbersOutsideTheExactLongRange() throws IOException {
        SessionId sessionId = SessionId.of("oversized-sequence");
        FileSessionStore store = new FileSessionStore(directory);
        store.append(sessionId, 0, List.of(entry(1, "valid"))).toCompletableFuture().join();
        Path data = dataFiles().get(0);
        String original = Files.readString(data);
        String oversized = original.replace("\"sequence\":1", "\"sequence\":18446744073709551617");
        assertThat(oversized).isNotEqualTo(original);
        Files.writeString(data, oversized);

        assertThatThrownBy(() -> store.page(SessionCursor.start(sessionId), 1).toCompletableFuture().join())
            .hasCauseInstanceOf(FileSessionStoreException.class);
    }

    @Test
    void rejectsUnknownVersionedFieldsInsteadOfSilentlyIgnoringTypos() throws IOException {
        SessionId sessionId = SessionId.of("unknown-field");
        FileSessionStore store = new FileSessionStore(directory);
        store.append(sessionId, 0, List.of(entry(1, "valid"))).toCompletableFuture().join();
        Path data = dataFiles().get(0);
        String original = Files.readString(data);
        Files.writeString(data, original.replace("\"sequence\":1", "\"sequnce\":1,\"sequence\":1"));

        assertThatThrownBy(() -> store.page(SessionCursor.start(sessionId), 1).toCompletableFuture().join())
            .hasCauseInstanceOf(FileSessionStoreException.class)
            .satisfies(failure -> assertThat(((FileSessionStoreException) failure.getCause()).code())
                .isEqualTo("session.decode-failed"));
    }

    @Test
    void f5SchemaRequiresNullableFieldsAndBoundsJsonNesting() throws IOException {
        SessionId sessionId = SessionId.of("strict-v5");
        FileSessionStore store = new FileSessionStore(directory);
        store.append(sessionId, 0, List.of(entry(1, "valid"))).toCompletableFuture().join();
        Path data = dataFiles().get(0);
        String original = Files.readString(data);

        String missingResponseId = original.replace(",\"inResponseTo\":null", "");
        assertThat(missingResponseId).isNotEqualTo(original);
        Files.writeString(data, missingResponseId);
        assertThatThrownBy(() -> store.page(SessionCursor.start(sessionId), 1).toCompletableFuture().join())
            .hasCauseInstanceOf(FileSessionStoreException.class);

        String missingToolResultPayload = original.replace(",\"toolResultPayload\":null", "");
        assertThat(missingToolResultPayload).isNotEqualTo(original);
        Files.writeString(data, missingToolResultPayload);
        assertThatThrownBy(() -> store.page(SessionCursor.start(sessionId), 1).toCompletableFuture().join())
            .hasCauseInstanceOf(FileSessionStoreException.class);

        String missingProviderContinuation = original.replace(",\"providerContinuation\":null", "");
        assertThat(missingProviderContinuation).isNotEqualTo(original);
        Files.writeString(data, missingProviderContinuation);
        assertThatThrownBy(() -> store.page(SessionCursor.start(sessionId), 1).toCompletableFuture().join())
            .hasCauseInstanceOf(FileSessionStoreException.class);

        String nested = "[".repeat(20) + "null" + "]".repeat(20);
        String excessiveNesting = original.replace("\"toolResultPayload\":null", "\"toolResultPayload\":" + nested);
        assertThat(excessiveNesting).isNotEqualTo(original);
        Files.writeString(data, excessiveNesting);
        assertThatThrownBy(() -> store.page(SessionCursor.start(sessionId), 1).toCompletableFuture().join())
            .hasCauseInstanceOf(FileSessionStoreException.class);
    }

    private Object appendAfterBarrier(FileSessionStore store, SessionId sessionId, SessionEntry entry,
            CountDownLatch ready, CountDownLatch start) throws Exception {
        ready.countDown();
        start.await(1, TimeUnit.SECONDS);
        try {
            return store.append(sessionId, 0, List.of(entry)).toCompletableFuture().join();
        } catch (CompletionException failure) {
            return failure.getCause();
        }
    }

    private static SessionPage load(FileSessionStore store, SessionId sessionId) {
        SessionPage page =
                store
            .page(SessionCursor.start(sessionId), SessionStore.MAX_PAGE_ENTRIES)
            .toCompletableFuture()
            .join();
        if (!page.complete()) {
            throw new IllegalStateException("test session exceeded one page");
        }
        return page;
    }

    private static SessionEntry entry(long sequence, String text) {
        return new SessionEntry(sequence, RunId.of("run_" + text),
                AgentMessage.user(MessageId.of("message_" + text), text), NOW, Map.of());
    }

    private List<Path> dataFiles() {
        try (var paths = Files.list(directory)) {
            return paths
                .filter(path -> path.getFileName().toString().endsWith(".jsonl"))
                .toList();
        } catch (IOException io) {
            throw new RuntimeException(io);
        }
    }

    private List<Path> lockFiles() {
        try (var paths = Files.list(directory)) {
            return paths
                .filter(path -> path.getFileName().toString().endsWith(".lock"))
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
