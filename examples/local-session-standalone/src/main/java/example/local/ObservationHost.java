package example.local;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Actual consumer-owned model/READ Tool shared by both Sessions; no alternative execution loop. */
final class ObservationHost implements AutoCloseable, ContinuousObservationScenario.Oracle {
    final HarnessAgent agent;
    private final AtomicInteger models = new AtomicInteger(), tools = new AtomicInteger(), ids = new AtomicInteger();
    private final ConcurrentMap<String, AtomicInteger> modelPhases = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Boolean> toolMarkers = new ConcurrentHashMap<>();
    private final CountDownLatch heldEntered = new CountDownLatch(1);
    private final CompletableFuture<ToolResult> heldResult = new CompletableFuture<>();

    ObservationHost() {
        AgentModel model = new AgentModel() {
            @Override public String id() { return "continuous-observation-provider"; }
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> events) {
                models.incrementAndGet();
                var users = request.messages().stream().filter(m -> m.role() == MessageRole.USER).toList();
                require(!users.isEmpty(), "Original user input missing");
                String marker = users.get(users.size() - 1).requireTextOnly();
                require(validMarker(marker), "Unexpected original input");
                int phase = modelPhases.computeIfAbsent(marker, unused -> new AtomicInteger()).incrementAndGet();
                var last = request.messages().get(request.messages().size() - 1);
                if (phase == 1) {
                    require(last.role() == MessageRole.USER, "First model request did not end with original user input");
                    return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(nextMessageId(), "",
                            List.of(new ToolCall(ToolCallId.of("call_" + ids.incrementAndGet()), "lookup", input(marker))))));
                }
                require(phase == 2 && last.role() == MessageRole.TOOL, "Model repeated or lost original Tool result");
                var payload = last.toolResultPayload().orElseThrow();
                require(payload.requireTextOnly().equals("observed:" + marker)
                        && payload.structuredJson().orElseThrow().equals(input(marker)), "Original Tool result changed before model consumption");
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(nextMessageId(), "answer:" + marker, List.of())));
            }
        };
        Tool read = new Tool(ToolSpec.builder("lookup").description("Read a controlled original value")
                .inputSchema("{\"type\":\"object\",\"properties\":{\"marker\":{\"type\":\"string\"}},\"required\":[\"marker\"],\"additionalProperties\":false}")
                .build(), EffectKind.READ_ONLY, Duration.ofSeconds(240), (invocation, context) -> {
                    String raw = invocation.input().raw();
                    String marker = marker(raw);
                    require(toolMarkers.putIfAbsent(marker, true) == null, "Read Tool executed twice for one submitted input");
                    tools.incrementAndGet();
                    if (marker.equals("HELD")) {
                        heldEntered.countDown();
                        return heldResult;
                    }
                    return CompletableFuture.completedFuture(result(marker));
                });
        agent = HarnessAgent.of(Agent.builder().id("continuous-observation").version("1")
                .instructions("Use the original lookup result before answering").model(model).tool(read).build(),
                AgentHarness.builder().build());
    }
    private MessageId nextMessageId() { return MessageId.of("message_" + ids.incrementAndGet()); }
    private static boolean validMarker(String value) {
        if (value.equals("HELD")) return true;
        for (int i = 1; i <= 40; i++) if (value.equals("TURN_" + i)) return true;
        return false;
    }
    private static String marker(String raw) {
        if (raw.equals(input("HELD"))) return "HELD";
        for (int i = 1; i <= 40; i++) if (raw.equals(input("TURN_" + i))) return "TURN_" + i;
        throw new IllegalStateException("Tool did not receive the exact proposed input");
    }
    private static String input(String marker) { return "{\"marker\":\"" + marker + "\"}"; }
    private static ToolResult result(String marker) { return ToolResult.successStructured("observed:" + marker, input(marker)); }
    @Override public void awaitHeld() throws Exception { require(heldEntered.await(15, TimeUnit.SECONDS), "Actual Tool handler did not enter"); }
    @Override public void releaseHeld() { heldResult.complete(result("HELD")); }
    @Override public int modelCalls() { return models.get(); }
    @Override public int toolCalls() { return tools.get(); }
    @Override public void close() { releaseHeld(); agent.close(); }
    private static void require(boolean value, String message) { ContinuousObservationScenario.require(value, message); }
}
