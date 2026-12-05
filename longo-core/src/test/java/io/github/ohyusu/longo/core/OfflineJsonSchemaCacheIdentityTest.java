package io.github.ohyusu.longo.core;

import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class OfflineJsonSchemaCacheIdentityTest {
    @Test
    void compiledSchemaCachePreservesExactJavaTextIdentity() {
        JsonOutputSchema surrogate = JsonOutputSchema.of("surrogate",
                "{\"const\":\"" + (char) 0xD800 + "\"}");
        JsonOutputSchema questionMark = JsonOutputSchema.of("question_mark", "{\"const\":\"?\"}");
        String questionMarkValue = "\"?\"";

        OfflineJsonSchemaValidator cold = new OfflineJsonSchemaValidator();
        assertThatCode(() -> cold.validateOutputSchema(questionMark)).doesNotThrowAnyException();
        assertThat(cold.validateOutput(questionMark, questionMarkValue).valid()).isTrue();

        OfflineJsonSchemaValidator warmed = new OfflineJsonSchemaValidator();
        // Establish that this accepted Java String has genuinely different schema semantics.
        assertThatCode(() -> warmed.validateOutputSchema(surrogate)).doesNotThrowAnyException();
        assertThat(warmed.validateOutput(surrogate, questionMarkValue).valid()).isFalse();

        // Warming one schema must not change another exact schema's validation result.
        assertThatCode(() -> warmed.validateOutputSchema(questionMark)).doesNotThrowAnyException();
        assertThat(warmed.validateOutput(questionMark, questionMarkValue).valid()).isTrue();
        assertThat(warmed.validateOutput(surrogate, questionMarkValue).valid()).isFalse();
    }
}
