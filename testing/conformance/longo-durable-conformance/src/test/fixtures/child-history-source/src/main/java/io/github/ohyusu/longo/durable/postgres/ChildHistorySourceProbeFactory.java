package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import io.github.ohyusu.longo.service.application.ManagedReadApplicationFactory;
import java.net.URI;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import tools.jackson.databind.json.JsonMapper;

/** Independent JAR consumer; a deterministic model provider drives the committed child history boundary. */
public final class ChildHistorySourceProbeFactory implements ManagedReadApplicationFactory {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Credential CREDENTIAL = new Credential("collect-probe", "in-process-model");
    private final Controls controls;

    public ChildHistorySourceProbeFactory(Controls controls) { this.controls = Objects.requireNonNull(controls); }
    @Override public String definitionSchema() { return "example.child-history-source/1"; }

    static byte[] definition(String role) {
        return InternalMaterialCodec.encode(Map.of("schema", "example.child-history-source/1", "role", role), 4096).bytes();
    }

    @Override public Description describe(byte[] bytes) {
        var value = JSON.readTree(bytes);
        if (!value.propertyNames().equals(Set.of("schema", "role"))
                || !definitionSchema().equals(value.get("schema").stringValue())
                || !Set.of("parent", "target").contains(value.get("role").stringValue()))
            throw new IllegalArgumentException("Exact probe definition required");
        String role = value.get("role").stringValue();
        var spec = ToolSpec.builder("read_original")
                .description("Read the immutable application fixture definition.")
                .inputSchema("{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}")
                .outputSchema("{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"],\"additionalProperties\":false}")
                .build();
        return new Description("collect-probe-" + role, "v1", "Execute the original " + role + " task.",
                new Model("in-process-probe", "collect-probe:1", "fixture", ControlledModel.class,
                        URI.create("http://127.0.0.1:1/not-opened"), "owned-fixture", "fixture-account",
                        CREDENTIAL, Duration.ofSeconds(120), ModelCapabilities.toolCallingModel()),
                List.of(new ReadTool(spec, Duration.ofSeconds(5), "fixture-definition")),
                List.of(new Resource("fixture-definition", "Exact immutable probe definition")),
                Map.of(), Map.of("role", role), Optional.empty());
    }

    @Override public Instance open(byte[] bytes, Credentials credentials) {
        Description description = describe(bytes);
        if (credentials.resolve(CREDENTIAL).isBlank()) throw new IllegalArgumentException("Fixture credential missing");
        var model = new ControlledModel(description.metadata().get("role"), controls);
        var declared = description.tools().get(0);
        var tool = new Tool(declared.spec(), EffectKind.READ_ONLY, declared.timeout(),
                (invocation, context) -> { throw new AssertionError("Unused original READ tool was invoked"); });
        Agent agent = Agent.builder().id(description.agentId()).version(description.version())
                .instructions(description.instructions()).model(model).tools(List.of(tool))
                .modelOptions(description.modelOptions()).metadata(description.metadata()).build();
        return new Instance(agent, () -> {});
    }

    public static final class ControlledModel implements AgentModel {
        private final String role;
        private final Controls controls;
        public ControlledModel(String role, Controls controls) { this.role = role; this.controls = controls; }
        @Override public String id() { return "collect-probe:1"; }
        @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
        @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> sink) {
            context.cancellationToken().throwIfCancellationRequested();
            if (role.equals("target")) {
                if (controls.childCalls.incrementAndGet() != 1)
                    return CompletableFuture.failedFuture(new AssertionError("Child provider was redispatched"));
                controls.childEntered.complete(context.runId().value());
                return controls.childReply;
            }
            if (controls.parentEntered.isDone()
                    && !controls.parentEntered.getNow("").equals(context.runId().value())) {
                if (controls.forkCalls.incrementAndGet() != 1)
                    return CompletableFuture.failedFuture(new AssertionError("Fork provider was redispatched"));
                controls.forkMessages.complete(request.messages());
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("fork-answer"), "FORK_HISTORY_ACCEPTED", List.of())));
            }
            int count = controls.parentCalls.incrementAndGet();
            if (count == 1) {
                controls.parentEntered.complete(context.runId().value());
                return controls.collectReply;
            }
            return CompletableFuture.failedFuture(new AssertionError("Unexpected parent provider turn " + count));
        }
    }

    static final class Controls {
        final AtomicInteger parentCalls = new AtomicInteger(), childCalls = new AtomicInteger(), forkCalls = new AtomicInteger();
        final CompletableFuture<List<AgentMessage>> forkMessages = new CompletableFuture<>();
        final CompletableFuture<String> parentEntered = new CompletableFuture<>(), childEntered = new CompletableFuture<>();
        final CompletableFuture<ModelResponse> collectReply = new CompletableFuture<>(),
                childReply = new CompletableFuture<>();

        void collect(CommandRef work, long goal) {
            String input = new String(InternalMaterialCodec.encode(Map.of("workCommand",
                    Map.of("scope", work.scope(), "commandId", work.commandId()),
                    "goalRevision", Long.toString(goal)), 4096).bytes(), java.nio.charset.StandardCharsets.UTF_8);
            var call = AgentObservationCodec.decodeToolCall(Map.of("id", "original-collect", "toolName", "child_collect",
                    "inputKind", "JSON", "input", input, "metadata", Map.of()));
            collectReply.complete(ModelResponse.completed(AgentMessage.assistant(
                    MessageId.of("parent-collect"), "", List.of(call))));
        }
        void deliverChild() {
            childReply.complete(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("child-answer"), "ORIGINAL_CHILD_DELIVERY", List.of())));
        }
        void release() {
            deliverChild();
            collectReply.completeExceptionally(new IllegalStateException("Probe closing"));
        }
    }
}
