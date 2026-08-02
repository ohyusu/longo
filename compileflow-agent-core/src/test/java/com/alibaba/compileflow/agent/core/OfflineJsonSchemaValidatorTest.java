package com.alibaba.compileflow.agent.core;

import com.alibaba.compileflow.agent.api.tool.Effects;
import com.alibaba.compileflow.agent.api.tool.ToolSpec;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Random;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class OfflineJsonSchemaValidatorTest {

    private static final ToolSpec OBJECT_TOOL = new ToolSpec(
            "lookup",
            "Look up a value",
            "{\"type\":\"object\"}",
            Effects.pure(),
            Set.of(),
            Map.of());

    private final OfflineJsonSchemaValidator validator =
            new OfflineJsonSchemaValidator();

    @Test
    void rejectsAmbiguousTrailingAndExcessivelyNestedJson() {
        String nested = "[".repeat(65) + "0" + "]".repeat(65);

        assertThat(validator.validateToolArguments(
                OBJECT_TOOL, "{\"id\":1,\"id\":2}").valid()).isFalse();
        assertThat(validator.validateToolArguments(
                OBJECT_TOOL, "{} {}").valid()).isFalse();
        assertThat(validator.validateToolArguments(
                OBJECT_TOOL, nested).valid()).isFalse();
        assertThat(validator.validateToolArguments(
                OBJECT_TOOL, "{\"id\":\"A-1\"}").valid()).isTrue();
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
            assertThatCode(() -> validator.validateToolArguments(
                    OBJECT_TOOL, candidate.toString()))
                    .doesNotThrowAnyException();
        }
    }
}
