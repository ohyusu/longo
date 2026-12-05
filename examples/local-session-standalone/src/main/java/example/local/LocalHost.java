package example.local;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** A consumer-owned model and Tool, borrowed by the actual shared Harness. No alternate runner. */
final class LocalHost implements AutoCloseable, SessionScenario.Oracle {
    final HarnessAgent agent;
    private final AtomicInteger models = new AtomicInteger(), tools = new AtomicInteger(), ids = new AtomicInteger();
    private final CountDownLatch firstEntered = new CountDownLatch(1);
    private final CompletableFuture<ModelResponse> firstResult = new CompletableFuture<>();
    private final Map<String, List<List<MessageContent>>> observed = new ConcurrentHashMap<>();
    private volatile ModelResponse firstProposal;

    LocalHost() {
        AgentModel model = new AgentModel() {
            @Override public String id() { return "independent-shared-provider"; }
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> events) {
                models.incrementAndGet();
                List<AgentMessage> users = request.messages().stream().filter(m -> m.role() == MessageRole.USER).toList();
                SessionScenario.require(!users.isEmpty(), "Provider received no original user input");
                String marker = marker(users.get(users.size() - 1).content());
                observed.putIfAbsent(marker, users.stream().map(AgentMessage::content).toList());
                SessionScenario.require(!marker.equals("QUEUED"), "Cancelled queued input reached provider");
                if (marker.equals("FAILED_STREAM")) {
                    streamProposal(events);
                    return CompletableFuture.failedFuture(new IllegalStateException("Controlled failure after provisional output"));
                }
                var last = request.messages().get(request.messages().size() - 1);
                if (last.role() == MessageRole.USER) {
                    var proposal = ModelResponse.completed(AgentMessage.assistant(nextMessageId(), "", List.of(new ToolCall(
                            ToolCallId.of("call_" + ids.incrementAndGet()), "lookup", "{\"marker\":\"" + marker + "\"}"))));
                    if (marker.equals("FIRST")) {
                        SessionScenario.require(firstProposal == null, "Original gated model call repeated");
                        streamProposal(events);
                        firstProposal = proposal;
                        firstEntered.countDown();
                        return firstResult;
                    }
                    return CompletableFuture.completedFuture(proposal);
                }
                SessionScenario.require(last.role() == MessageRole.TOOL, "Tool result did not retain its native role");
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(nextMessageId(),
                        SessionScenario.answer(marker), List.of())));
            }
        };
        Tool read = new Tool(ToolSpec.builder("lookup").description("Read a controlled fixture value")
                .inputSchema("{\"type\":\"object\",\"properties\":{\"marker\":{\"type\":\"string\"}},\"required\":[\"marker\"],\"additionalProperties\":false}")
                .build(), EffectKind.READ_ONLY, Duration.ofSeconds(10), (invocation, context) -> {
                    tools.incrementAndGet();
                    String input = invocation.input().raw();
                    String marker = Set.of("FIRST", "SECOND", "HISTORY").stream()
                            .filter(value -> input.equals("{\"marker\":\"" + value + "\"}")).findFirst().orElseThrow();
                    SessionScenario.require(invocation.context().equals(Map.of("request-tag", marker)), "Original typed metadata changed");
                    return CompletableFuture.completedFuture(ToolResult.successStructured("tool:" + marker, input));
                });
        agent = HarnessAgent.of(Agent.builder().id("independent-local").version("1")
                .instructions("Use the original lookup result before answering").model(model).tool(read).build(),
                AgentHarness.builder().build());
    }
    private MessageId nextMessageId() { return MessageId.of("message_" + ids.incrementAndGet()); }
    private static void streamProposal(Consumer<ModelStreamEvent> events) {
        events.accept(new ModelStreamEvent.OutputTextDelta("provisional-only"));
        events.accept(new ModelStreamEvent.ToolCallDelta(0, "unadopted-call", "lookup", "{\"marker\":\"GHOST\"}", true));
    }
    static String marker(List<MessageContent> parts) {
        return parts.stream().filter(MessageContent.Text.class::isInstance).map(MessageContent.Text.class::cast)
                .map(MessageContent.Text::value).filter(value -> !value.isEmpty()).findFirst().orElseThrow();
    }
    @Override public void awaitHeld() throws Exception {
        SessionScenario.require(firstEntered.await(15, TimeUnit.SECONDS), "Original model gate never entered");
    }
    @Override public void releaseHeld() { firstResult.complete(Objects.requireNonNull(firstProposal)); }
    @Override public int modelCalls() { return models.get(); }
    @Override public int toolCalls() { return tools.get(); }
    @Override public List<List<MessageContent>> inputs(String marker) { return observed.getOrDefault(marker, List.of()); }
    @Override public void close() {
        if (firstProposal != null) firstResult.complete(firstProposal);
        agent.close();
    }
}
