package io.github.ohyusu.longo.api;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ModelRequestProjection;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.model.StructuredOutput;
import io.github.ohyusu.longo.api.schema.JsonSchemaDialect;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;

class JsonContentExactnessTest {
    private static final String RAW_JSON = " \t\n {\"type\":\"number\",\"minimum\":1e400}\r\n ";

    @Test
    void structuredOutputRetainsExactJsonWithinOriginalContentBounds() {
        assertRetainsContent(carriers().get(0));
    }

    @Test
    void finalSchemaRetainsExactJsonWithinOriginalContentBounds() {
        assertRetainsContent(carriers().get(1));
    }

    @Test
    void modelToolRetainsExactOutputSchemaWithinOriginalContentBounds() {
        assertRetainsContent(carriers().get(2));
    }

    @Test
    void toolSpecRetainsExactOutputSchemaThroughTheModelProjection() {
        assertRetainsContent(carriers().get(3));
        ToolSpec spec = spec(RAW_JSON);
        assertThat(ModelTool.from(spec).outputJsonSchema()).contains(RAW_JSON);
    }

    @Test
    void originalContentLimitCannotBeBypassedWithSurroundingWhitespace() {
        assertAll(carriers().stream().map(carrier -> (Executable) () -> {
            String oversized = " ".repeat(carrier.maxLength() - 1) + "{}";
            assertThatThrownBy(() -> carrier.retain().apply(oversized))
                .as(carrier.name())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must be at most " + carrier.maxLength() + " characters");
        }));
    }

    @Test
    void whitespaceOnlyContentRemainsRejected() {
        assertAll(carriers().stream().map(carrier -> (Executable) () ->
            assertThatThrownBy(() -> carrier.retain().apply(" \t\r\n "))
                .as(carrier.name())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must not be blank")));
    }

    @Test
    void exactSchemaWhitespaceRemainsPartOfTheModelRequestIdentity() throws Exception {
        var messages = List.of(AgentMessage.user(MessageId.of("user"), "hello"));
        var plainFinal = new ModelRequest(messages, List.of(), Map.of(),
                Optional.of(JsonOutputSchema.of("result", "{}")));
        var spacedFinal = new ModelRequest(messages, List.of(), Map.of(),
                Optional.of(JsonOutputSchema.of("result", " {} ")));
        assertThat(digest(spacedFinal)).isNotEqualTo(digest(plainFinal));

        var plainTool = new ModelRequest(messages, List.of(ModelTool.from(spec("{}"))), Map.of());
        var spacedTool = new ModelRequest(messages, List.of(ModelTool.from(spec(" {} "))), Map.of());
        assertThat(digest(spacedTool)).isNotEqualTo(digest(plainTool));
    }

    private static void assertRetainsContent(Carrier carrier) {
        assertThat(carrier.retain().apply(RAW_JSON)).as(carrier.name()).isEqualTo(RAW_JSON);
        String boundary = " ".repeat(carrier.maxLength() - 2) + "{}";
        assertThat(carrier.retain().apply(boundary)).as(carrier.name() + " at original limit")
            .isEqualTo(boundary);
    }

    private static List<Carrier> carriers() {
        return List.of(
                new Carrier("StructuredOutput.json", 4_194_304, json -> new StructuredOutput("result", json).json()),
                new Carrier("JsonOutputSchema.schema", 1_048_576, json -> JsonOutputSchema.of("result", json).schema()),
                new Carrier("ModelTool.outputJsonSchema", 1_048_576, json ->
                    new ModelTool("tool", "description", ToolInputContract.freeForm(), JsonSchemaDialect.DRAFT_2020_12,
                            Optional.of(json)).outputJsonSchema().orElseThrow()),
                new Carrier("ToolSpec.outputJsonSchema", 1_048_576, json -> spec(json).outputJsonSchema().orElseThrow()));
    }

    private static ToolSpec spec(String schema) {
        return ToolSpec.builder("tool").description("description").outputSchema(schema).build();
    }

    private static String digest(ModelRequest request) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        ModelRequestProjection.update(digest, request);
        return HexFormat.of().formatHex(digest.digest());
    }

    private record Carrier(String name, int maxLength, Function<String, String> retain) {
    }
}
