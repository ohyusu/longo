package io.github.ohyusu.longo.api.model;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ModelCapabilitiesTest {
    @Test
    void namedFactoriesExpressAllFourExactCapabilitySets() {
        assertThat(ModelCapabilities.minimal()).isEqualTo(new ModelCapabilities(false, false));
        assertThat(ModelCapabilities.toolCallingModel()).isEqualTo(new ModelCapabilities(true, false));
        assertThat(ModelCapabilities.structuredOutputModel()).isEqualTo(new ModelCapabilities(false, true));
        assertThat(ModelCapabilities.toolCallingAndStructuredOutputModel())
                .isEqualTo(new ModelCapabilities(true, true));
    }
}
