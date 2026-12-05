package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.protocol.decode.ChildWorkReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

class LocalChildRepeatedCollectionTest {
    @Test @Timeout(25)
    void earlierExactCollectionRemainsAdoptable() throws Exception { assertSelectedCollection(false, true); }

    @Test @Timeout(25)
    void laterExactCollectionRemainsAdoptable() throws Exception { assertSelectedCollection(false, false); }

    @Test @Timeout(25)
    void earlierParallelCollectionRemainsAdoptable() throws Exception { assertSelectedCollection(true, true); }

    @Test @Timeout(25)
    void laterParallelCollectionRemainsAdoptable() throws Exception { assertSelectedCollection(true, false); }

    private void assertSelectedCollection(boolean parallel, boolean keepFirst) throws Exception {
        String selectedCall = keepFirst ? "collect-first" : "collect-second";
        String omittedCall = keepFirst ? "collect-second" : "collect-first";
        var parentCalls = new AtomicInteger();
        var childCalls = new AtomicInteger();
        var work = new AtomicReference<CommandRef>();
        var originalFirst = new AtomicReference<AgentMessage>();
        var originalSecond = new AtomicReference<AgentMessage>();
        var providerInput = new CompletableFuture<ModelRequest>();
        var providerResult = new CompletableFuture<ModelResponse>();
        AgentModel childModel = new AgentModel() {
            public String id() { return "repeat-child"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                childCalls.incrementAndGet();
                return CompletableFuture.completedFuture(answer("child-answer", "original child answer"));
            }
        };
        try (var child = HarnessAgent.builder(Agent.builder().id("repeat-child").instructions("child").model(childModel).build(), AgentHarness.builder().build())
                .maxSessionUpdates(4)
                .maxSessionPauseCauses(4)
                .build()) {
            var childAccess = child.sessionAccess();
            var target = ChildSessionTarget.of("repeat-target", childAccess,
                    ParentScopeRef.of(get(childAccess.creationScope()).scope()), CreateSessionRequest.defaults(), RunLimits.defaults());
            AgentModel parentModel = new AgentModel() {
                public String id() { return "repeat-parent"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                    int call = parentCalls.incrementAndGet();
                    if (call == 1) {
                        String input = json(Map.of("destination", Map.of("kind", "NEW_SESSION", "target", ChildWorkCodec.target(target.ref())), "input", "goal"));
                        return CompletableFuture.completedFuture(tools("submit-proposal", new ToolCall(ToolCallId.of("submit-original"), "child_submit", input)));
                    }
                    if (call == 2) {
                        var submitted = request.messages().stream().filter(m -> m.role() == MessageRole.TOOL).findFirst().orElseThrow();
                        var observation = ChildWorkReader.read(submitted.toolResultPayload().orElseThrow().structuredJson().orElseThrow().getBytes(StandardCharsets.UTF_8));
                        work.set(observation.workCommand());
                        String input = json(Map.of("workCommand", ChildWorkCodec.command(work.get()), "goalRevision", "1"));
                        return CompletableFuture.completedFuture(tools("collect-proposal",
                                new ToolCall(ToolCallId.of("collect-first"), "child_collect", input),
                                new ToolCall(ToolCallId.of("collect-second"), "child_collect", input)));
                    }
                    providerInput.complete(request);
                    return providerResult;
                }
            };
            ContextProjector selectedCopy = new ContextProjector() {
                public ContributionIdentity identity() { return ContributionIdentity.of("keep-exact-duplicate-evidence", "v1"); }
                public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages, HarnessStepContext context) {
                    if (messages.stream().noneMatch(m -> isResult(m, "collect-second"))) return CompletableFuture.completedFuture(messages);
                    originalFirst.set(messages.stream().filter(m -> isResult(m, "collect-first")).findFirst().orElseThrow());
                    originalSecond.set(messages.stream().filter(m -> isResult(m, "collect-second")).findFirst().orElseThrow());
                    var projected = new ArrayList<AgentMessage>();
                    for (var message : messages) {
                        if (isResult(message, omittedCall)) continue;
                        if (message.id().value().equals("collect-proposal")) {
                            // Preserve the selected exact ToolCall and its unmodified original ToolResult.
                            // The public Harness projection remains causally closed.
                            projected.add(AgentMessage.assistant(message.id(), message.requireTextOnly(),
                                    message.toolCalls().stream().filter(c -> c.id().value().equals(selectedCall)).toList()));
                        } else projected.add(message);
                    }
                    return CompletableFuture.completedFuture(List.copyOf(projected));
                }
            };
            try (var owner = HarnessAgent.builder(Agent.builder().id("repeat-parent").instructions("parent").model(parentModel).build(), AgentHarness.builder().contextProjector(selectedCopy).build())
                .runnerOptions(AgentRunnerOptions.builder().maxToolConcurrency(2)
                            .parallelReadOnlyTools(parallel ? Set.of("child_collect") : Set.of()).build())
                .maxSessionUpdates(4)
                .maxSessionPauseCauses(4)
                .children(new ChildSessionOptions(List.of(target), 2, 4))
                .build()) {
                var access = owner.sessionAccess();
                var scope = ParentScopeRef.of(get(access.creationScope()).scope());
                var created = accepted(get(access.createSession(scope, CreateSessionRequest.defaults(), CommandKey.of("create"))));
                try (var parent = access.session(((CommandReceipt.SessionCreated) created.result()).sessionRef())) {
                    var submitted = accepted(get(parent.submit(SubmitRequest.text("parent goal"), CommandKey.of("parent"))));
                    var turn = ((CommandReceipt.TurnAccepted) submitted.result()).turnRef();
                    try {
                        var actual = providerInput.get(8, TimeUnit.SECONDS);
                        assertTrue(originalFirst.get().toolResult().orElseThrow().outcome() == ToolResult.Outcome.SUCCEEDED);
                        assertTrue(originalSecond.get().toolResult().orElseThrow().outcome() == ToolResult.Outcome.SUCCEEDED);
                        var exact = keepFirst ? originalFirst.get() : originalSecond.get();
                        assertTrue(actual.messages().contains(exact), "Provider must receive the exact selected original result");
                        assertFalse(actual.messages().stream().anyMatch(m -> isResult(m, omittedCall)));
                        var observation = get(parent.childWork(work.get()));
                        assertTrue(observation.adoption().isPresent(), "A later duplicate collect must not erase an earlier exact committed source selected by the real Step");
                        assertEquals(selectedCall, observation.adoption().orElseThrow().callId());
                        assertEquals(exact.id().value(), observation.adoption().orElseThrow().messageId());
                        assertEquals(3, parentCalls.get());
                        assertEquals(1, childCalls.get());
                    } finally {
                        get(parent.cancelTurn(turn, CommandKey.of("cleanup")));
                        providerResult.complete(answer("parent-answer", "finished"));
                    }
                }
            }
        }
    }

    private static boolean isResult(AgentMessage message, String call) {
        return message.role() == MessageRole.TOOL && message.inResponseTo().filter(id -> id.value().equals(call)).isPresent();
    }
    private static ModelResponse tools(String id, ToolCall... calls) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id), "", List.of(calls)));
    }
    private static ModelResponse answer(String id, String value) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(id), value, List.of()));
    }
    private static String json(Map<String, Object> value) {
        return new String(InternalMaterialCodec.encode(value, 1048576).bytes(), StandardCharsets.UTF_8);
    }
    private static <T> T get(CompletionStage<T> value) throws Exception { return value.toCompletableFuture().get(8, TimeUnit.SECONDS); }
    private static CommandReceipt accepted(CommandReply<?> value) {
        assertInstanceOf(CommandReply.Accepted.class, value);
        return ((CommandReply.Accepted<?>) value).receipt();
    }
}
