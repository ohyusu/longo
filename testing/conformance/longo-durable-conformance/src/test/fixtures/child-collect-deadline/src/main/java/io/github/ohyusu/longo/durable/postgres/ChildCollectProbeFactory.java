package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.content.MessageContent;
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

/** Independent consumer application. Its only substitute is the deterministic model provider. */
public final class ChildCollectProbeFactory implements ManagedReadApplicationFactory {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Credential CREDENTIAL = new Credential("collect-probe", "in-process-model");
    private final Controls controls;

    public ChildCollectProbeFactory(Controls controls) { this.controls = Objects.requireNonNull(controls); }
    @Override public String definitionSchema() { return "example.child-collect-probe/1"; }

    static byte[] definition(String role) {
        return InternalMaterialCodec.encode(Map.of("schema", "example.child-collect-probe/1", "role", role), 4096).bytes();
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
                (invocation, context) -> {
                    if (!controls.unknownSecond || !description.metadata().get("role").equals("target")
                            || controls.unknownToolCalls.incrementAndGet() != 1)
                        throw new AssertionError("Unexpected original READ tool invocation");
                    return CompletableFuture.completedFuture(new ToolResult(ToolResult.Outcome.UNKNOWN,
                            ToolResult.Disposition.STOP, "SECOND_CHILD_UNKNOWN", "fixture.unknown", Map.of()));
                });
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
                boolean second = controls.multiple && request.messages().stream()
                        .flatMap(message -> message.content().stream())
                        .anyMatch(part -> part instanceof MessageContent.Text text && text.value().equals("SECOND_CHILD"));
                controls.childCalls.incrementAndGet();
                AtomicInteger calls = second ? controls.secondChildCalls : controls.firstChildCalls;
                if (calls.incrementAndGet() != 1)
                    return CompletableFuture.failedFuture(new AssertionError("Original child provider was redispatched"));
                (second ? controls.secondChildEntered : controls.childEntered).complete(context.runId().value());
                return second ? controls.secondChildReply : controls.childReply;
            }
            int count = controls.parentCalls.incrementAndGet();
            if (count == 1) {
                controls.parentEntered.complete(context.runId().value());
                return controls.collectReply;
            }
            if (count == 2) {
                controls.afterCollect.complete(request);
                return controls.finishReply;
            }
            return CompletableFuture.failedFuture(new AssertionError("Unexpected parent provider turn " + count));
        }
    }

    static final class Controls {
        volatile boolean multiple, unknownSecond;
        final AtomicInteger parentCalls = new AtomicInteger(), childCalls = new AtomicInteger(),
                firstChildCalls = new AtomicInteger(), secondChildCalls = new AtomicInteger(),
                unknownToolCalls = new AtomicInteger();
        final CompletableFuture<String> parentEntered = new CompletableFuture<>(), childEntered = new CompletableFuture<>();
        final CompletableFuture<String> secondChildEntered = new CompletableFuture<>();
        final CompletableFuture<ModelResponse> secondChildReply = new CompletableFuture<>();
        final CompletableFuture<ModelRequest> afterCollect = new CompletableFuture<>();
        final CompletableFuture<ModelResponse> collectReply = new CompletableFuture<>(),
                childReply = new CompletableFuture<>(), finishReply = new CompletableFuture<>();

        void collect(CommandRef work, long goal) {
            String input = new String(InternalMaterialCodec.encode(Map.of("workCommand",
                    Map.of("scope", work.scope(), "commandId", work.commandId()),
                    "goalRevision", Long.toString(goal)), 4096).bytes(), java.nio.charset.StandardCharsets.UTF_8);
            var call = AgentObservationCodec.decodeToolCall(Map.of("id", "original-collect", "toolName", "child_collect",
                    "inputKind", "JSON", "input", input, "metadata", Map.of()));
            collectReply.complete(ModelResponse.completed(AgentMessage.assistant(
                    MessageId.of("parent-collect"), "", List.of(call))));
        }
        void collectBoth(CommandRef first, CommandRef second) {
            var works = List.of(first, second);
            var calls = java.util.stream.IntStream.range(0, works.size()).mapToObj(index -> {
                CommandRef work = works.get(index);
                String input = new String(InternalMaterialCodec.encode(Map.of("workCommand",
                        Map.of("scope", work.scope(), "commandId", work.commandId()),
                        "goalRevision", "1"), 4096).bytes(), java.nio.charset.StandardCharsets.UTF_8);
                return AgentObservationCodec.decodeToolCall(Map.of("id", index == 0 ? "original-collect" : "second-collect",
                        "toolName", "child_collect", "inputKind", "JSON", "input", input, "metadata", Map.of()));
            }).toList();
            collectReply.complete(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("parent-collect"), "", calls)));
        }
        void deliverSecond() {
            secondChildReply.complete(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("second-child-answer"), "SECOND_CHILD_DELIVERY", List.of())));
        }
        void deliverUnknownSecond() {
            unknownSecond = true;
            var call = AgentObservationCodec.decodeToolCall(Map.of("id", "second-read", "toolName", "read_original",
                    "inputKind", "JSON", "input", "{}", "metadata", Map.of()));
            secondChildReply.complete(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("second-child-unknown"), "", List.of(call))));
        }
        void deliverChild() {
            childReply.complete(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("child-answer"), "ORIGINAL_CHILD_DELIVERY", List.of())));
        }
        void finishParent() {
            finishReply.complete(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("parent-done"), "PARENT_DONE", List.of())));
        }
        void release() {
            deliverChild(); deliverSecond(); finishParent();
            collectReply.completeExceptionally(new IllegalStateException("Probe closing"));
        }
    }
}
