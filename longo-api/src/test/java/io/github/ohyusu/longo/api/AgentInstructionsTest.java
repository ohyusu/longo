package io.github.ohyusu.longo.api;

import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentInstructionsTest {
    @Test
    void preservesOriginalWhitespaceAndLineEndings() {
        String instructions = " \t\r\n\u2003回答\uD83D\uDE80\n  \t\r\n";

        assertThat(agent(instructions).instructions()).isEqualTo(instructions);
    }

    @Test
    void rejectsNullAndBlankInstructions() {
        assertThatThrownBy(() -> agent(null)).isInstanceOf(NullPointerException.class);
        for (String blank : new String[] {"", " ", "\t\r\n", "\u2003\u2002"}) {
            assertThatThrownBy(() -> agent(blank))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("instructions must not be blank");
        }
    }

    @Test
    void acceptsOriginalLengthAtTheLimitIncludingWhitespaceAndSurrogatePairs() {
        String instructions = " ".repeat(1_048_573) + "\uD83D\uDE80\n";

        assertThat(agent(instructions).instructions()).hasSize(1_048_576);
    }

    @Test
    void rejectsOriginalLengthAboveTheLimitEvenWhenTrimmedContentIsShort() {
        String instructions = " ".repeat(524_288) + "x" + " ".repeat(524_288);

        assertThatThrownBy(() -> agent(instructions))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessage("instructions must be at most 1048576 characters");
    }

    @Test
    void definitionIdentityIncludesTheFinalLineFeed() {
        assertThat(AgentDefinitionDigests.agent(agent("Answer\n"))).isNotEqualTo(AgentDefinitionDigests.agent(
                agent("Answer")));
    }

    private static Agent agent(String instructions) {
        AgentModel model = new AgentModel() {
            @Override
            public String id() {
                return "model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                throw new AssertionError("definition construction must not call the model");
            }
        };
        return Agent.builder().id("instructions-agent").instructions(instructions).model(model).build();
    }
}
