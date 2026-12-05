package io.github.ohyusu.longo.example.harness;

import java.time.Duration;
import java.util.stream.Collectors;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import io.github.ohyusu.longo.harness.HarnessPresets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Offline runnable fixture; replace RecordedModel with an explicitly configured real provider.
 */
public final class EmbeddedOrderAgent {
    private EmbeddedOrderAgent() {
    }

    public static void main(String[] args) throws Exception {
        Agent definition = Agent
            .builder()
            .id("order-assistant")
            .version("1")
            .instructions("Use the order lookup and preserve its exact result.")
            .model(new RecordedModel())
            .tool(Tool
                .builder("lookupOrder")
                .description("Read order A-1")
                .inputSchema("{\"type\":\"object\",\"additionalProperties\":false}")
                .effect(EffectKind.READ_ONLY)
                .synchronous((invocation, context) -> ToolResult.success("Order A-1 is paid."))
                .build())
            .build();
        try (HarnessAgent harness =
                HarnessAgent.of(definition, AgentHarness.builder().build(), HarnessPresets.businessReadOnly())) {
            SessionAccess access = harness.sessionAccess();
            ParentScopeRef parent = ParentScopeRef.of(await(access.creationScope()).scope());
            var created = accepted(await(access.createSession(parent, CreateSessionRequest.defaults(), CommandKey.of("orders"))));
            try (SessionHandle session = access.session(created.result().sessionRef())) {
                int turnNumber = 0;
                for (String input : List.of("Check order A-1", "Please check it again")) {
                    // Retain the key before sending. An uncertain reply never causes a new-key retry.
                    var receipt = accepted(await(session.submit(SubmitRequest.text(input), CommandKey.of("turn-" + ++turnNumber))));
                    TurnResponse result = SessionReads.awaitTerminal(session, receipt.result().turnRef(), Duration.ofSeconds(10));
                    if (result.turn().progress().termination().orElseThrow().reason() != TurnView.Termination.Reason.COMPLETED)
                        throw new IllegalStateException("Turn did not complete");
                    System.out.println(finalText(session, result));
                }
                System.out.println(
                        "scope=PROCESS_LOCAL; verification=NOT_REQUESTED; turns=" + await(session.snapshot()).collections().turns().count());
            }
        }
    }

    private static String finalText(SessionHandle session, TurnResponse result) throws Exception {
        var messages = SessionReads.messages(session, result, Duration.ofSeconds(10));
        if (messages.isEmpty()) throw new IllegalStateException("No message output was published");
        // This READ-only fixture chooses its last message for display, not as verification evidence.
        return messages.get(messages.size() - 1).message().content().stream().map(part -> {
            if (part instanceof MessageContent.Text value) return value.value();
            throw new IllegalStateException("This example expects text output");
        }).collect(Collectors.joining());
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(CommandReply<R> reply) {
        if (reply instanceof CommandReply.Accepted<R> accepted) return accepted;
        throw new IllegalStateException("Command not confirmed; retain original scope/key: " + reply);
    }

    private static final class RecordedModel implements AgentModel {
        @Override
        public String id() {
            return "offline-recorded-order-model";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> events) {
            var last = request.messages().get(request.messages().size() - 1);
            AgentMessage reply = last.role() == MessageRole.TOOL
                    ? AgentMessage.assistant(MessageId.of(UUID.randomUUID().toString()),
                            last.toolResultPayload().orElseThrow().requireTextOnly(), List.of())
                    : AgentMessage.assistant(MessageId.of(UUID.randomUUID().toString()), "",
                            List.of(new ToolCall(ToolCallId.of(UUID.randomUUID().toString()), "lookupOrder", "{}")));
            return CompletableFuture.completedFuture(ModelResponse.completed(reply));
        }
    }
}
