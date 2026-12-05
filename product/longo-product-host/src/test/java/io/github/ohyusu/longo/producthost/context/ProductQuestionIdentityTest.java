package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.appserver.task.CodeQuestionProvider;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.assertj.core.api.Assertions.assertThat;

@Timeout(5)
class ProductQuestionIdentityTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-11-16T00:00:00Z"), ZoneOffset.UTC);
    private static final RunId RUN = RunId.of("question-run");
    private static final TurnId TURN = TurnId.of("question-turn");

    @Test
    void acceptsTheFullLegalToolCallIdentityRange() throws Exception {
        for (int length : List.of(1, 151, 152, 160)) {
            var request = invoke(RUN, TURN, "q".repeat(length));
            assertThat(request.interactionId().length()).as("call length %s", length).isBetween(1, 160);
        }
        assertThat(invoke(RUN, TURN, "问".repeat(160)).interactionId().length()).isBetween(1, 160);
    }

    @Test
    void replayingTheExactInvocationKeepsItsInteractionIdentity() throws Exception {
        String callId = "q".repeat(160);
        var first = invoke(RUN, TURN, callId);
        var replay = invoke(RUN, TURN, callId);
        assertThat(replay.interactionId()).isEqualTo(first.interactionId());
    }

    @Test
    void differentCallsTurnsAndRunsRemainDistinct() throws Exception {
        var identities = List.of(
                invoke(RUN, TURN, "same-provider-call").interactionId(),
                invoke(RunId.of("another-run"), TURN, "same-provider-call").interactionId(),
                invoke(RUN, TurnId.of("another-turn"), "same-provider-call").interactionId(),
                invoke(RUN, TURN, "another-provider-call").interactionId());
        assertThat(identities).doesNotHaveDuplicates();
        String prefix = "q".repeat(159);
        assertThat(invoke(RUN, TURN, prefix + "a").interactionId())
            .isNotEqualTo(invoke(RUN, TURN, prefix + "b").interactionId());
    }

    @Test
    void questionFailureDoesNotExposePrivateExceptionContent() throws Exception {
        String privateContent = "PRIVATE_QUESTION_TOKEN /private/host/config";
        var failure = new java.util.concurrent.CompletionException(
                new IllegalStateException(privateContent));
        var provider = new ProductQuestionToolProvider(
                request -> CompletableFuture.failedFuture(failure), CLOCK);
        var context = HarnessStepContext
            .builder(AgentId.of("questions"), RUN, TURN, CLOCK.instant().plusSeconds(60))
            .build();
        var tool = provider.tools(context).toCompletableFuture().get(1, TimeUnit.SECONDS).get(0);
        var invocation = new ToolInvocation(RUN, TURN, ToolCallId.of("private-failure"), "ask_user",
                ToolInput.json("{\"question\":\"Which option?\"}"), Map.of());

        var result = tool.handler().execute(invocation,
                new ToolExecutionContext(context.deadline(), context.cancellationToken()))
            .toCompletableFuture().get(1, TimeUnit.SECONDS);

        assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
        assertThat(result.disposition()).isEqualTo(ToolResult.Disposition.CONTINUE);
        assertThat(result.errorCode()).isEqualTo("question.unanswered");
        assertThat(result.payload().requireTextOnly())
            .isEqualTo("The user question was not answered because the interaction closed or became unavailable.")
            .doesNotContain(privateContent);
    }

    private static CodeQuestionProvider.Request invoke(RunId runId, TurnId turnId, String callId) throws Exception {
        AtomicReference<CodeQuestionProvider.Request> issued = new AtomicReference<>();
        var provider = new ProductQuestionToolProvider(request -> {
            assertThat(issued.compareAndSet(null, request)).isTrue();
            return CompletableFuture.completedFuture(new CodeQuestionProvider.Answer("Keep 3 attempts", CLOCK.instant()));
        }, CLOCK);
        var context = HarnessStepContext
            .builder(AgentId.of("questions"), runId, turnId, CLOCK.instant().plusSeconds(60))
            .build();
        var tool = provider.tools(context).toCompletableFuture().get(1, TimeUnit.SECONDS).get(0);
        ToolCallId exactCallId = ToolCallId.of(callId);
        var invocation = new ToolInvocation(runId, turnId, exactCallId, "ask_user",
                ToolInput.json("{\"question\":\"Which retry policy?\",\"options\":[\"Keep 3 attempts\"],\"allowFreeText\":false}"),
                Map.of());
        var result = tool.handler().execute(invocation,
                new ToolExecutionContext(context.deadline(), context.cancellationToken()))
            .toCompletableFuture().get(1, TimeUnit.SECONDS);
        assertThat(result.outcome()).as("legal call length %s, error %s", callId.length(), result.errorCode())
            .isEqualTo(ToolResult.Outcome.SUCCEEDED);
        assertThat(result.payload().requireTextOnly()).isEqualTo("{\"answer\":\"Keep 3 attempts\"}");
        var request = issued.get();
        assertThat(request).isNotNull();
        assertThat(request.runId()).isEqualTo(runId);
        assertThat(request.turnId()).isEqualTo(turnId);
        assertThat(request.toolCallId()).isEqualTo(exactCallId);
        return request;
    }
}
