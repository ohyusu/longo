package io.github.ohyusu.longo.session.file;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.session.SessionAgentRunner;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import io.github.ohyusu.longo.harness.session.SessionEntry;
import io.github.ohyusu.longo.harness.session.SessionAppendRejectedException;
import io.github.ohyusu.longo.harness.session.SessionCursor;
import io.github.ohyusu.longo.harness.session.SessionId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import static io.github.ohyusu.longo.session.file.FileSessionFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

class FileSessionStoreIdentityContractTest {
    @TempDir
    Path directory;


    @ParameterizedTest
    @CsvSource({"2, true", "3, true", "4, true", "8, true", "3, false"})
    void completedOccurrencesRemainReadableAcrossRunsAndHistoryBudgets(int nextBudget, boolean reuse) throws Exception {
        var session = SessionId.of("bounded-tool-occurrences");
        var providerCalls = new AtomicInteger();
        var toolCalls = new AtomicInteger();
        var requests = new CopyOnWriteArrayList<ModelRequest>();
        var model = new AgentModel() {
            public String id() { return "bounded-tool-occurrences"; }
            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }
            public CompletionStage<ModelResponse> generate(
                    ModelRequest request,
                    ModelCallContext context,
                    Consumer<ModelStreamEvent> events) {
                requests.add(request);
                int number = providerCalls.incrementAndGet();
                String callId = reuse && number <= 2 ? "same_provider_call" : "provider_call_" + number;
                var call = new ToolCall(
                        ToolCallId.of(callId), "finish", "{}");
                var message = AgentMessage.assistant(
                        MessageId.of("provider_" + number), "", List.of(call));
                return CompletableFuture.completedFuture(
                        ModelResponse.completed(message));
            }
        };
        var finish = Tool.builder("finish")
                .description("Explicit read-only completion")
                .effect(EffectKind.READ_ONLY).completesRun()
                .synchronous((invocation, context) -> ToolResult.success(
                        "answer_" + toolCalls.incrementAndGet())).build();
        var agent = Agent.builder().id("occurrence-fixture")
                .instructions("Complete through finish.").model(model).tool(finish).build();
        var store = new FileSessionStore(directory);
        try (var runner = new SessionAgentRunner(session, store,
                AgentRunnerOptions.defaults())) {
            for (int number = 1; number <= 2; number++) {
                var result = runner.start(agent, occurrenceRequest(number, 3)).result().toCompletableFuture()
                        .get(5, TimeUnit.SECONDS);
                assertThat(result.termination()).isEqualTo(
                        RunTermination.COMPLETED);
            }
        }
        List<SessionEntry> original = store.page(SessionCursor.start(session), 100).toCompletableFuture().join().entries();
        assertThat(original).hasSize(8);
        assertThat(original.stream().map(entry -> entry.message().id()).distinct().count()).isEqualTo(8);
        assertThat(requests.get(1).messages().stream().flatMap(message -> message.toolCalls().stream())).isEmpty();
        assertThat(original.get(1).runId()).isNotEqualTo(original.get(5).runId());
        if (reuse) assertThat(original.get(1).message().toolCalls().get(0).id())
                .isEqualTo(original.get(5).message().toolCalls().get(0).id());

        var reopened = new FileSessionStore(directory);
        try (var runner = new SessionAgentRunner(session, reopened,
                AgentRunnerOptions.defaults())) {
            var result = runner.start(agent, occurrenceRequest(3, nextBudget)).result().toCompletableFuture()
                    .get(5, TimeUnit.SECONDS);
            assertThat(result.termination()).isEqualTo(
                    RunTermination.COMPLETED);
            assertThat(result.text()).isEqualTo("answer_3");
        }
        assertThat(providerCalls.get()).isEqualTo(3);
        assertThat(toolCalls.get()).isEqualTo(3);
        assertThat(requests.get(2).messages()).hasSize(nextBudget == 2 ? 2 : nextBudget == 8 ? 7 : 3);
        List<SessionEntry> retained = reopened.page(SessionCursor.start(session), 100).toCompletableFuture().join().entries();
        assertThat(retained).hasSize(12).startsWith(original.toArray(SessionEntry[]::new));
        assertThat(retained.stream().map(entry -> entry.message().id()).distinct().count()).isEqualTo(12);
    }

    private static AgentRequest occurrenceRequest(int number, int budget) {
        var message = AgentMessage.user(
                MessageId.of("input_" + number), "turn " + number);
        return new AgentRequest(List.of(message), Map.of(),
                RunLimits.builder().maxInputMessages(budget).build());
    }

    @Test
    void storageKeysMatchFixedUtf8AndRawUtf16BeVectors() {
        String[][] vectors = {{"?", "8a8de823d5ed3e12746a62ef169bcf372be0ca44f0a1236abc35df05d96928e1"},
                {"\uD800", "u16-6e6535d29be7bfac2971dc0853620d739dd43a62c41409d21d39ccb9b29e224b"},
                {"\uD801", "u16-124e73fb267d800aaba112bcfbb5598e4f5737edc9a394e8f7dc3fb8d3f70267"},
                {"\uDC00", "u16-34739425d55f591d570b36e6354822dbccd6453a78cbb9a61c05521248206762"},
                {"a\u0000b", "59b271ae1bbcb1d31d41929817f4b16fb439eb4f31520b5ad1d5ce98920a7138"},
                {"中", "a567bdaa11367f260f0708391f4d10766b5962f565d9e432f17981a3584fe1e2"},
                {"😀", "f0443a342c5ef54783a111b51ba56c938e474c32324d90c3a60c9c8e3a37e2d9"}};
        for (String[] vector : vectors) {
            assertThat(SessionStorageKey.of(SessionId.of(vector[0]))).isEqualTo(vector[1]);
            assertThat(independentKey(vector[0])).isEqualTo(vector[1]);
        }
        assertThat(exact("\uD800")).isEqualTo("{\"encoding\":\"utf16be\",\"data\":\"2AA=\"}");
        assertThat(exact("\uD801")).isEqualTo("{\"encoding\":\"utf16be\",\"data\":\"2AE=\"}");
        assertThat(exact("\uDC00")).isEqualTo("{\"encoding\":\"utf16be\",\"data\":\"3AA=\"}");
    }

    @Test
    void questionMarkAndMalformedSessionsCoexistInBothCreationOrders() throws Exception {
        SessionId question = SessionId.of("?");
        SessionId malformed = SessionId.of("\uD800");
        int order = 0;
        for (List<SessionId> ids : List.of(List.of(question, malformed), List.of(malformed, question))) {
            Path root = directory.resolve("order-" + order++);
            var store = new FileSessionStore(root);
            for (SessionId id : ids) {
                store.append(id, 0, List.of(entry(1, "shared", exact(id.value())))).toCompletableFuture().join();
            }
            for (SessionId id : ids) {
                assertThat(new FileSessionStore(root)
                    .page(SessionCursor.start(id), 1)
                    .toCompletableFuture()
                    .join()
                    .entries())
                    .containsExactly(entry(1, "shared", exact(id.value())));
                assertThat(data(root, id)).exists();
                assertThat(root.resolve(independentKey(id.value()) + ".lock")).exists();
            }
            assertThat(data(root, question)).isNotEqualTo(data(root, malformed));
        }
    }

    @Test
    void malformedAndUnicodeSessionValuesHaveIndependentJournalsAfterReopen() throws Exception {
        List<SessionId> ids = List.of(SessionId.of("?"), SessionId.of("\uD800"), SessionId.of("\uD801"),
                SessionId.of("\uDC00"), SessionId.of("a\u0000b"), SessionId.of("中"));
        var store = new FileSessionStore(directory);
        for (int i = 0; i < ids.size(); i++) {
            store.append(ids.get(i), 0, List.of(entry(1, "same", "value-" + i))).toCompletableFuture().join();
        }
        for (int i = 0; i < ids.size(); i++) {
            assertThat(new FileSessionStore(directory)
                .page(SessionCursor.start(ids.get(i)), 1)
                .toCompletableFuture()
                .join()
                .entries())
                .containsExactly(entry(1, "same", "value-" + i));
        }
        try (var files = Files.list(directory)) {
            assertThat(files
                .filter(path -> path.toString().endsWith(".jsonl"))
                .count()).isEqualTo(ids.size());
        }
    }

    @Test
    void exactMessageIdsRemainDistinctAndOnlyAnExactDuplicateIsRejected() throws Exception {
        var store = new FileSessionStore(directory);
        List<String> ids = List.of("?", "\uD800", "\uD801", "\uDC00", "a\u0000b", "中");
        var entries = new ArrayList<SessionEntry>();
        for (int i = 0; i < ids.size(); i++) {
            entries.add(entry(i + 1, ids.get(i), "text-" + i));
        }
        store.append(SESSION_ID, 0, entries).toCompletableFuture().join();
        assertThat(new FileSessionStore(directory)
            .page(SessionCursor.start(SESSION_ID), 100)
            .toCompletableFuture()
            .join()
            .entries())
            .containsExactlyElementsOf(entries);
        byte[] before = Files.readAllBytes(data(directory, SESSION_ID));
        for (String id : ids) {
            Throwable rejected = failure(() -> store
                .append(SESSION_ID, ids.size(), List.of(entry(ids.size() + 1, id, "duplicate")))
                .toCompletableFuture()
                .join());
            assertThat(rejected).isInstanceOf(SessionAppendRejectedException.class);
            assertThat(((SessionAppendRejectedException) rejected).reasonCode()).isEqualTo(
                    "session.duplicate-message-id");
            assertThat(Files.readAllBytes(data(directory, SESSION_ID))).isEqualTo(before);
        }
    }

    @Test
    void anEmptyDifferentIdentityRemainsUntouched() throws Exception {
        SessionId shadow = SessionId.of("?");
        SessionId malformed = SessionId.of("\uD800");
        write(directory, shadow, "");
        var store = new FileSessionStore(directory);
        assertThat(store.head(malformed).toCompletableFuture().join().version()).isZero();
        store.append(malformed, 0, List.of(entry(1, "m", "value"))).toCompletableFuture().join();
        assertThat(Files.size(data(directory, shadow))).isZero();
        assertThat(store.head(malformed).toCompletableFuture().join().version()).isEqualTo(1);
    }

    @Test
    void corruptDifferentIdentityCannotBlockAnExactMalformedSession() throws Exception {
        SessionId unrelated = SessionId.of("?");
        SessionId malformed = SessionId.of("\uD800");
        List<String> sources = List.of("{\"schema\":\"unknown\"}\n", "{partial\n",
                version5Record(SessionId.of("other"), 1, "m", "hello") + "\n",
                version5Record(unrelated, 1, "m", "hello") + "\n" + version5Record(unrelated, 2, "m", "duplicate") + "\n");
        int index = 0;
        for (String source : sources) {
            Path root = directory.resolve("independent-" + index++);
            write(root, unrelated, source);
            byte[] before = Files.readAllBytes(data(root, unrelated));
            var store = new FileSessionStore(root);
            assertThat(store.head(malformed).toCompletableFuture().join().version()).isZero();
            store.append(malformed, 0, List.of(entry(1, "m", "value"))).toCompletableFuture().join();
            assertThat(new FileSessionStore(root).head(malformed).toCompletableFuture().join().version()).isEqualTo(1);
            assertThat(Files.readAllBytes(data(root, unrelated))).isEqualTo(before);
            assertThat(root.resolve(independentKey(unrelated.value()) + ".lock")).doesNotExist();
            try (var files = Files.list(root)) {
                assertThat(files.filter(path -> path.toString().endsWith(".lock")).count()).isEqualTo(1);
            }
        }
    }

    @Test
    void aSymlinkForDifferentIdentityIsNeverAccessed() throws Exception {
        SessionId shadow = SessionId.of("?");
        SessionId malformed = SessionId.of("\uD800");
        Path outside = directory.resolve("unrelated");
        Files.writeString(outside, version5Record(shadow, 1, "m", "hello") + "\n");
        Files.createSymbolicLink(data(directory, shadow), outside);
        byte[] before = Files.readAllBytes(outside);
        var store = new FileSessionStore(directory);
        assertThat(store.head(malformed).toCompletableFuture().join().version()).isZero();
        store.append(malformed, 0, List.of(entry(1, "m", "value"))).toCompletableFuture().join();
        assertThat(store.head(malformed).toCompletableFuture().join().version()).isEqualTo(1);
        assertThat(Files.readAllBytes(outside)).isEqualTo(before);
    }
}
