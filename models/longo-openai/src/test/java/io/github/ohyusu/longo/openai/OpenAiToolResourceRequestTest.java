package io.github.ohyusu.longo.openai;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import com.fasterxml.jackson.databind.JsonNode;
import com.openai.core.ObjectMappers;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class OpenAiToolResourceRequestTest {

    @ParameterizedTest
    @CsvSource({"false", "true"})
    void distinguishesAuthoritativeOutcomesWithIdenticalToolContent(boolean custom) {
        JsonNode succeeded = toolOutput(custom, ToolResult.success("same"));
        JsonNode failed = toolOutput(custom, ToolResult.failure("ERR", "same"));

        assertThat(failed).isNotEqualTo(succeeded);
        assertThat(succeeded.path("output").get(0).path("text").asText())
            .contains("\"outcome\":\"SUCCEEDED\"", "\"errorCode\":\"\"");
        assertThat(failed.path("output").get(0).path("text").asText())
            .contains("\"outcome\":\"KNOWN_FAILURE\"", "\"errorCode\":\"ERR\"");
        assertThat(succeeded.path("output").get(1).path("text").asText()).isEqualTo("same");
        assertThat(failed.path("output").get(1).path("text").asText()).isEqualTo("same");
    }

    private static JsonNode toolOutput(boolean custom, ToolResult result) {
        ToolCallId id = ToolCallId.of("same-call");
        ToolCall call = custom
                ? ToolCall.freeForm(id, "inspect", "input", Map.of())
                : new ToolCall(id, "inspect", "{}");
        AgentMessage tool = AgentMessage.tool(MessageId.of("same-tool"), id, result.payload(),
                ToolResultFact.from("inspect", result), Map.of("outcome", "SUCCEEDED", "errorCode", "ignored"));
        ModelRequest request = new ModelRequest(List.of(
                AgentMessage.user(MessageId.of("same-user"), "inspect"),
                AgentMessage.assistant(MessageId.of("same-assistant"), "", List.of(call)), tool),
                List.of(), Map.of());
        JsonNode body = ObjectMappers.jsonMapper()
            .valueToTree(OpenAiRequestMapper.map(request, "gpt-native", Instant.now(), "a".repeat(64))._body());
        assertThat(tool.toolResultPayload().orElseThrow().requireTextOnly()).isEqualTo("same");
        return body.path("input").get(2);
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void serializesTextImageAndStructuredJsonTogether(boolean custom, boolean embedded) {
        ToolCallId id = ToolCallId.of("inspect-call");
        ToolCall call =
                custom ? ToolCall.freeForm(id, "inspect", "screenshot", Map.of()) : new ToolCall(id, "inspect", "{}");
        String url = "https://example.invalid/screenshot.png";
        ResourceDescriptor image = embedded
                ? ResourceDescriptor.embedded("image/png", new byte[] {1, 2, 3})
                : new ResourceDescriptor.Reference(URI.create(url), "image/png", Optional.empty(), Optional.empty());
        String structured = "{\"width\":320}";
        ToolResultPayload payload = ToolResultPayload.of(List.of(new ToolResultPayload.Text("Screenshot evidence"),
                        new ToolResultPayload.Resource(image)), Optional.of(structured));
        ModelRequest request = new ModelRequest(List.of(AgentMessage.system(MessageId.of("system"), "Review the layout"),
                        AgentMessage.user(MessageId.of("user"), "Inspect the screenshot"),
                        AgentMessage.assistant(MessageId.of("assistant"), "", List.of(call)),
                        AgentMessage.tool(MessageId.of("tool"), id, payload,
                                new ToolResultFact("inspect", ToolResult.Outcome.SUCCEEDED,
                                        ToolResult.Disposition.CONTINUE, ""), Map.of())), List.of(), Map.of());

        JsonNode body = ObjectMappers
            .jsonMapper()
            .valueToTree(OpenAiRequestMapper.map(request, "gpt-native", Instant.now(), "a".repeat(64))._body());

        JsonNode outputItem = body.path("input").get(2);
        assertThat(outputItem.path("type").asText()).isEqualTo(
                custom ? "custom_tool_call_output" : "function_call_output");
        assertThat(outputItem.path("call_id").asText()).isEqualTo(id.value());
        JsonNode output = outputItem.path("output");
        assertThat(output.size()).isEqualTo(4);
        assertThat(output.get(0).path("type").asText()).isEqualTo("input_text");
        assertThat(output.get(0).path("text").asText())
            .startsWith("[CompileFlow tool result facts v1]\n")
            .contains("\"outcome\":\"SUCCEEDED\"");
        assertThat(output.get(1).path("type").asText()).isEqualTo("input_text");
        assertThat(output.get(1).path("text").asText()).isEqualTo("Screenshot evidence");
        assertThat(output.get(2).path("type").asText()).isEqualTo("input_image");
        assertThat(output.get(2).path("image_url").asText()).isEqualTo(embedded ? "data:image/png;base64,AQID" : url);
        assertThat(output.get(3).path("type").asText()).isEqualTo("input_text");
        assertThat(output.get(3).path("text").asText()).isEqualTo(structured);
    }
}
