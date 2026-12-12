package io.github.ohyusu.longo.core;

import java.util.Optional;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.api.tool.ToolInput;
import org.junit.jupiter.api.Test;
import java.util.Random;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class OfflineJsonSchemaValidatorTest {
    private static final ToolSpec OBJECT_TOOL =
            ToolSpec.builder("lookup").description("Look up a value").inputSchema("{\"type\":\"object\"}").build();
    private final OfflineJsonSchemaValidator validator = new OfflineJsonSchemaValidator();

    @Test
    void schemaAndValueUseExactDecimalsAtAllThreeBoundaries() {
        decimal("maximum", "100", "100", "100.000000000000001");
        decimal("minimum", "-100", "-100", "-100.000000000000001");
        decimal("exclusiveMaximum", "1", "0.99999999999999999", "1");
        decimal("exclusiveMinimum", "1", "1.00000000000000001", "1");
        decimal("maximum", "0.99999999999999999", "9.9999999999999999e-1", "1");
        decimal("minimum", "9007199254740993", "9007199254740993", "9007199254740992.999");
        decimal("maximum", "9007199254740992", "9007199254740992", "9007199254740992.1");
    }

    private void decimal(String keyword, String threshold, String allowed, String denied) {
        String schema = "{\"type\":\"object\",\"properties\":{\"n\":{\"type\":\"number\",\""
                + keyword + "\":" + threshold + "}}}";
        var tool = ToolSpec.builder("write").description("Exact amounts").inputSchema(schema).outputSchema(schema).build();
        var output = new JsonOutputSchema("amount", "", schema);
        for (String value : new String[]{allowed, denied}) {
            String json = "{\"n\":" + value + "}";
            boolean valid = allowed.equals(value);
            assertThat(validator.validateToolArguments(tool, ToolInput.json(json)).valid()).as(json).isEqualTo(valid);
            assertThat(validator.validateToolResult(tool, Optional.of(json)).valid()).as(json).isEqualTo(valid);
            assertThat(validator.validateOutput(output, json).valid()).as(json).isEqualTo(valid);
        }
    }

    @Test
    void rejectsAmbiguousTrailingAndExcessivelyNestedJson() {
        String nested = "[".repeat(65) + "0" + "]".repeat(65);

        assertThat(validator.validateToolArguments(OBJECT_TOOL, ToolInput.json("{\"id\":1,\"id\":2}")).valid()).isFalse();
        assertThat(validator.validateToolArguments(OBJECT_TOOL, ToolInput.json("{} {}")).valid()).isFalse();
        assertThat(validator.validateToolArguments(OBJECT_TOOL, ToolInput.json(nested)).valid()).isFalse();
        assertThat(validator.validateToolArguments(OBJECT_TOOL, ToolInput.json("{\"id\":\"A-1\"}")).valid()).isTrue();
    }

    @Test
    void distinguishesIncompleteJsonFromASchemaMismatch() {
        ToolSpec requiredId = ToolSpec
            .builder("lookup")
            .description("Look up a value")
            .inputSchema("{\"type\":\"object\",\"required\":[\"id\"]}")
            .build();

        assertThat(validator.validateToolArguments(requiredId, ToolInput.json("{\"id\":\"partial")).explanation())
            .contains("malformed or incomplete JSON")
            .contains("smaller complete JSON document");
        assertThat(validator.validateToolArguments(requiredId, ToolInput.json("{}")).explanation())
            .contains("does not match the declared JSON Schema");
    }

    @Test
    void namesUnexpectedAndMissingRootFieldsSoTheModelCanSelfCorrect() {
        ToolSpec files = ToolSpec
            .builder("apply_patch")
            .description("Apply changes")
            .inputSchema(
                    """
                    {"type":"object","additionalProperties":false,"required":["files"],
                     "properties":{"files":{"type":"array"}}}
                    """)
            .build();

        assertThat(validator
            .validateToolArguments(files, ToolInput.json("{\"arguments\":\"{\\\"files\\\":[]}\"}"))
            .explanation())
            .contains("unexpected root field(s) 'arguments'", "missing required root field(s) 'files'");
    }

    @Test
    void deterministicMutationCorpusNeverEscapesTheTypedValidationBoundary() {
        Random random = new Random(0x5EEDC0DEL);
        char[] alphabet = "{}[],:\\\"0123456789truefalsenull xyz".toCharArray();

        for (int sample = 0; sample < 1_000; sample++) {
            int length = 1 + random.nextInt(512);
            StringBuilder candidate = new StringBuilder(length);
            for (int index = 0; index < length; index++) {
                candidate.append(alphabet[random.nextInt(alphabet.length)]);
            }
            assertThatCode(() -> validator.validateToolArguments(OBJECT_TOOL, ToolInput.json(candidate.toString())))
                .doesNotThrowAnyException();
        }
    }
}
