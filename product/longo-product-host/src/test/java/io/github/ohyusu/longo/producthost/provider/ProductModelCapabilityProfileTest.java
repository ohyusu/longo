package io.github.ohyusu.longo.producthost.provider;

import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductModelCapabilityProfileTest {
    @Test
    void preservesUnknownInsteadOfGuessingModelLimits() {
        ProductModelCapabilityProfile profile = ProductModelCapabilityProfile.unknown();

        assertThat(profile.contextWindowTokens()).isZero();
        assertThat(profile.hasKnownContextWindow()).isFalse();
        assertThat(profile.promptCacheMode()).isEqualTo(ProductModelCapabilityProfile.PromptCacheMode.UNKNOWN);
        assertThat(profile.inputModalities()).containsExactly(ProductModelCapabilityProfile.InputModality.TEXT);
        assertThat(profile.toolInputModes()).containsExactly(ProductModelCapabilityProfile.ToolInputMode.JSON_SCHEMA);
        assertThat(profile.supportsLarkGrammarTools()).isFalse();
    }

    @Test
    void declaresKnownAutomaticPrefixModelsWithoutProviderBranchesInConsumers() {
        ProductModelCapabilityProfile profile = ProductModelCapabilityProfile.automaticPrefix(1_000_000);

        assertThat(profile.hasKnownContextWindow()).isTrue();
        assertThat(profile.contextWindowMode()).isEqualTo(ProductModelCapabilityProfile.ContextWindowMode.SHARED);
        assertThat(profile.promptCacheMode()).isEqualTo(ProductModelCapabilityProfile.PromptCacheMode.AUTOMATIC_PREFIX);
    }

    @Test
    void rejectsContradictoryUnknownShapes() {
        assertThatThrownBy(() -> new ProductModelCapabilityProfile(0,
                ProductModelCapabilityProfile.ContextWindowMode.SHARED,
                ProductModelCapabilityProfile.PromptCacheMode.UNKNOWN,
                Set.of(ProductModelCapabilityProfile.InputModality.TEXT),
                Set.of(ProductModelCapabilityProfile.ToolInputMode.JSON_SCHEMA)))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProductModelCapabilityProfile(1_000_000,
                ProductModelCapabilityProfile.ContextWindowMode.SHARED,
                ProductModelCapabilityProfile.PromptCacheMode.AUTOMATIC_PREFIX,
                Set.of(ProductModelCapabilityProfile.InputModality.IMAGE),
                Set.of(ProductModelCapabilityProfile.ToolInputMode.JSON_SCHEMA)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("text input");
        assertThatThrownBy(() -> new ProductModelCapabilityProfile(0,
                ProductModelCapabilityProfile.ContextWindowMode.UNKNOWN,
                ProductModelCapabilityProfile.PromptCacheMode.KEYED_PREFIX,
                Set.of(ProductModelCapabilityProfile.InputModality.TEXT),
                Set.of(ProductModelCapabilityProfile.ToolInputMode.JSON_SCHEMA,
                        ProductModelCapabilityProfile.ToolInputMode.LARK_GRAMMAR)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("freeform");
    }
}
