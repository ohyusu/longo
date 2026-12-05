package io.github.ohyusu.longo.api;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.identity.AgentDefinitionDigests;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class AgentDefinitionNumericIdentityTest {
    @Test
    void legalExtremeScalesRemainExactInActualAgentDefinitions() {
        assertThat(identity(new BigDecimal(BigInteger.TEN, Integer.MIN_VALUE)))
            .isEqualTo(identity(new BigDecimal(BigInteger.valueOf(100), Integer.MIN_VALUE + 1)));
        assertThat(identity(new BigDecimal(BigInteger.TEN, Integer.MAX_VALUE)))
            .isEqualTo(identity(new BigDecimal(BigInteger.ONE, Integer.MAX_VALUE - 1)));
        assertThat(identity(new BigDecimal(BigInteger.ONE, Integer.MIN_VALUE)))
            .isNotEqualTo(identity(new BigDecimal(BigInteger.TEN, Integer.MIN_VALUE)));
        assertThat(identity(new BigDecimal(BigInteger.ONE, Integer.MAX_VALUE)))
            .isNotEqualTo(identity(new BigDecimal(BigInteger.TEN, Integer.MAX_VALUE)));
        for (Number zero :
                List.of(0, -0.0f, -0.0d, new BigDecimal(BigInteger.ZERO, Integer.MIN_VALUE),
                        new BigDecimal(BigInteger.ZERO, Integer.MAX_VALUE))) {
            assertThat(identity(zero)).isEqualTo(identity(0));
        }
    }

    @Test
    void equalNumbersAcrossSupportedTypesShareOneIdentityWithoutLosingLargeIntegerPrecision() {
        for (Number value : List.of((byte) 1, (short) 1, 1, 1L, BigInteger.ONE, new BigDecimal("1.000"), 1.0f, 1.0d)) {
            assertThat(identity(value)).isEqualTo(identity(1));
        }
        for (Number value : List.of(-10, -10L, BigInteger.TEN.negate(), new BigDecimal("-10.00"), -10.0f, -10.0d)) {
            assertThat(identity(value)).isEqualTo(identity(-10));
        }
        assertThat(identity(0.1f)).isEqualTo(identity(0.1d)).isEqualTo(identity(new BigDecimal("0.10")));
        BigInteger beyondDoublePrecision = BigInteger.ONE.shiftLeft(53).add(BigInteger.ONE);
        assertThat(identity(beyondDoublePrecision)).isEqualTo(identity(new BigDecimal(beyondDoublePrecision)));
        assertThat(identity(beyondDoublePrecision)).isNotEqualTo(
                identity(beyondDoublePrecision.subtract(BigInteger.ONE)));
    }

    @Test
    void hugeExponentsAreHashedWithoutExpandingTheirPlainDecimalRepresentation() {
        assertThat(identity(new BigDecimal("1E+1000000")))
            .hasSize(64)
            .isEqualTo(identity(new BigDecimal("10E+999999")))
            .isNotEqualTo(identity(new BigDecimal("1E+1000001")));
        assertThat(identity(new BigDecimal("1E-1000000"))).hasSize(64).isEqualTo(
                identity(new BigDecimal("10E-1000001")));
    }

    private static String identity(Number number) {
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
                    Consumer<ModelStreamEvent> sink) {
                throw new AssertionError("Definition hashing must not invoke the model");
            }
        };
        return AgentDefinitionDigests.agent(Agent
            .builder()
            .id("agent")
            .version("1")
            .instructions("answer")
            .model(model)
            .modelOptions(Map.of("number", number))
            .build());
    }
}
