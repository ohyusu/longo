package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.producthost.session.ProductConversationCompactionState;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CompactionCompositionTest {
    @ParameterizedTest
    @ValueSource(ints = {0, 3})
    void summarizesAnAlreadyCheckpointedSurfaceAndReusesItAfterProjectorRestart(int extraContextCount) {
        List<AgentMessage> canonical = history();
        HarnessStepContext context = context(canonical);
        String originalHash = ToolResultCompactionProjector.conversationSha256(canonical);
        ToolExchangeCheckpointProjector exchanges = new ToolExchangeCheckpointProjector(8000L, 5000L);
        List<AgentMessage> visible = new ArrayList<>(exchanges
            .project(canonical, context)
            .toCompletableFuture()
            .join());
        for (int index = 0; index < extraContextCount; index++) {
            visible.add(2,
                    AgentMessage.context(MessageId.of("guidance-" + index), "Keep workspace constraints", Map.of()));
        }
        assertThat(visible.size()).isLessThan(canonical.size() / 2);
        long tokens = ToolResultCompactionProjector.estimatedProviderTokens(visible);
        var state = RevisionedProjectionStateStore.inMemory(ProductConversationCompactionState::revision);
        ScriptedModel model = new ScriptedModel("summary")
            .enqueue(ModelResponse.completed(AgentMessage.assistant(MessageId.of("summary"),
                    "Earlier exploration is complete. Continue the latest task.", List.of())));
        ConversationCompactionProjector projector =
                new ConversationCompactionProjector(tokens - 1, tokens - 100, 1, model, state, ignored -> {});

        List<AgentMessage> projected = projector.project(visible, context).toCompletableFuture().join();

        AgentTranscript.effectiveModelContext(projected);
        assertThat(projected).containsAll(visible
            .stream()
            .filter(message -> message.role() == MessageRole.CONTEXT)
            .toList());
        assertThat(projected)
            .noneMatch(message -> state.load().orElseThrow().omittedMessageIds().contains(message.id().value()));
        assertThat(model.requests())
            .singleElement()
            .satisfies(request -> {
                AgentTranscript.effectiveModelContext(request.messages());
                assertThat(request.messages())
                    .anyMatch(message -> message.requireTextOnly().contains("deterministic history checkpoint"));
                assertThat(request.messages()).noneMatch(message -> message.id().value().equals("latest-user"));
            });
        assertThat(state.load().orElseThrow().omittedMessageIds().size()).isGreaterThan(visible.size());
        assertThat(projected).anyMatch(message -> message.id().value().equals("latest-user"));
        assertThat(projected).anyMatch(message -> message.id().value().equals("latest-assistant"));
        assertThat(projected).containsAll(canonical.subList(canonical.size() - 4, canonical.size()));
        assertThat(ToolResultCompactionProjector.conversationSha256(canonical)).isEqualTo(originalHash);

        ScriptedModel noMoreCalls = new ScriptedModel("must-not-summarize-again");
        var restored =
                new ConversationCompactionProjector(tokens - 1, tokens - 100, 1, noMoreCalls, state, ignored -> {});
        assertThat(restored.project(visible, context).toCompletableFuture().join()).isEqualTo(projected);
        assertThat(noMoreCalls.requests()).isEmpty();

        assertThatThrownBy(() -> restored.project(projected, context))
            .isInstanceOf(ModelExecutionException.class)
            .hasMessageContaining("no longer matches the Provider-visible history");
        assertThat(noMoreCalls.requests()).isEmpty();
    }

    private static List<AgentMessage> history() {
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system(MessageId.of("system"), "system"));
        messages.add(AgentMessage.user(MessageId.of("old-user"), "Inspect the workspace"));
        for (int index = 0; index < 40; index++) {
            ToolCallId id = ToolCallId.of("call-" + index);
            messages.add(AgentMessage.assistant(MessageId.of("assistant-" + index), "",
                    List.of(new ToolCall(id, "read_file", "{\"path\":\"src/Main.java\"}"))));
            messages.add(AgentMessage.tool(MessageId.of("tool-" + index), id, "x".repeat(1000),
                    new ToolResultFact("read_file", ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, ""),
                    Map.of()));
        }
        messages.add(AgentMessage.assistant(MessageId.of("old-answer"), "Exploration complete", List.of()));
        messages.add(AgentMessage.user(MessageId.of("latest-user"), "Now fix the bug"));
        ToolCallId latestCall = ToolCallId.of("latest-call");
        messages.add(AgentMessage.assistant(MessageId.of("latest-assistant"), "I will preserve the latest task",
                List.of(new ToolCall(latestCall, "read_file", "{}"))));
        messages.add(AgentMessage.tool(MessageId.of("latest-tool"), latestCall, "Latest workspace facts",
                new ToolResultFact("read_file", ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, ""),
                Map.of()));
        messages.add(AgentMessage.assistant(MessageId.of("latest-answer"), "Continue from these facts", List.of()));
        return List.copyOf(messages);
    }

    private static HarnessStepContext context(List<AgentMessage> canonical) {
        return HarnessStepContext
            .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(60))
            .conversation(canonical)
            .build();
    }
}
