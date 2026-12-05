package io.github.ohyusu.longo.producthost.context;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class ResourceContextProjectionTest {
    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void metersResourcesAndKeepsTheirExactPayloadWhenTextResultsAreCompacted(boolean embedded, boolean structured) {
        List<AgentMessage> canonical = history(embedded, structured);
        AgentMessage resource = canonical.get(3);
        var descriptor =
                ((ToolResultPayload.Resource) resource.toolResultPayload().orElseThrow().parts().get(1)).descriptor();
        AgentMessage userResource = AgentMessage
            .builder(MessageId.of("resource-reference"), MessageRole.USER)
            .content(List.of(MessageContent.resource(descriptor)))
            .build();

        assertThat(ToolResultCompactionProjector.providerTokens(resource))
            .isGreaterThan(ToolResultCompactionProjector.providerTokens(userResource));
        String hash = ToolResultCompactionProjector.conversationSha256(canonical);
        var projector = new ToolResultCompactionProjector(1_000, 500, 1, 16);

        List<AgentMessage> projected = projector.project(canonical, context(canonical)).toCompletableFuture().join();

        AgentTranscript.effectiveModelContext(projected);
        assertThat(projected).contains(resource);
        assertThat(projected.get(3)).isSameAs(resource);
        assertThat(projected).anyMatch(message -> "true".equals(message.metadata().get("context.projected")));
        assertThat(ToolResultCompactionProjector.conversationSha256(canonical)).isEqualTo(hash);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void checkpointsTextExchangesWithoutDroppingAnUnrecoverableResource(boolean embedded, boolean structured) {
        List<AgentMessage> canonical = history(embedded, structured);
        var projector = new ToolExchangeCheckpointProjector(8_000L, 5_000L);

        List<AgentMessage> projected = projector.project(canonical, context(canonical)).toCompletableFuture().join();

        AgentTranscript.effectiveModelContext(projected);
        assertThat(projected).contains(canonical.get(2), canonical.get(3), canonical.get(4));
        assertThat(projected).anyMatch(message -> message.role() == MessageRole.CONTEXT);
        assertThat(projected.size()).isLessThan(canonical.size());
    }

    private static List<AgentMessage> history(boolean embedded, boolean structured) {
        ResourceDescriptor descriptor = embedded
                ? ResourceDescriptor.embedded("image/png", new byte[3_072])
                : new ResourceDescriptor.Reference(URI.create("https://example.invalid/screenshot.png"), "image/png",
                        Optional.empty(), Optional.empty());
        ToolResultPayload payload = ToolResultPayload.of(List.of(new ToolResultPayload.Text(
                                "Screenshot evidence " + "x".repeat(4_000)), new ToolResultPayload.Resource(descriptor)),
                structured ? Optional.of("{\"description\":\"" + "x".repeat(4_000) + "\"}") : Optional.empty());
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system(MessageId.of("system"), "system"));
        messages.add(AgentMessage.user(MessageId.of("user"), "Fix the layout based on the screenshot"));
        append(messages, 0, payload);
        for (int index = 1; index < 17; index++) {
            append(messages, index, ToolResultPayload.text("file contents " + "x".repeat(4_000)));
        }
        return List.copyOf(messages);
    }

    private static void append(List<AgentMessage> messages, int index, ToolResultPayload payload) {
        ToolCallId call = ToolCallId.of("call-" + index);
        ToolCallId companion = ToolCallId.of("companion-call");
        List<ToolCall> calls = new ArrayList<>();
        calls.add(new ToolCall(call, "read_file", "{}"));
        if (index == 0) {
            calls.add(new ToolCall(companion, "read_file", "{}"));
        }
        messages.add(AgentMessage.assistant(MessageId.of("assistant-" + index), "", calls));
        messages.add(AgentMessage.tool(MessageId.of("tool-" + index), call, payload,
                new ToolResultFact("read_file", ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, ""),
                Map.of()));
        if (index == 0) {
            messages.add(AgentMessage.tool(MessageId.of("companion-tool"), companion, "Companion result",
                    new ToolResultFact("read_file", ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, ""),
                    Map.of()));
        }
    }

    private static HarnessStepContext context(List<AgentMessage> canonical) {
        return HarnessStepContext
            .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(60))
            .conversation(canonical)
            .build();
    }
}
