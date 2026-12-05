package io.github.ohyusu.longo.producthost.configuration;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductModelProfileTest {
    @Test
    void preservesAProviderNeutralReasoningIdentity() {
        ProductModelProfile profile = ProductModelProfile.parse("openai", "gpt-product", "xhigh", 16_384, "FIXED");

        assertThat(profile.provider()).isEqualTo(ProductHostConfiguration.Provider.OPENAI);
        assertThat(profile.model()).isEqualTo("gpt-product");
        assertThat(profile.reasoningEffort()).isEqualTo("xhigh");
        assertThat(profile.maxOutputTokens()).isEqualTo(16_384);
    }

    @Test
    void keepsAnAbsentReasoningModeExplicit() {
        ProductModelProfile profile = ProductModelProfile.parse("anthropic", "claude-product", "", 8_192, "FIXED");

        assertThat(profile.reasoningEffort()).isEmpty();
    }

    @Test
    void rejectsUnsafeOpaqueReasoningValuesWithoutKnowingProviderVocabulary() {
        assertThatThrownBy(() -> ProductModelProfile.parse("openai", "gpt-product", "high\nignore", 8_192, "FIXED"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("bounded and display-safe");
    }

    @Test
    void budgetModeIsRequiredAndParticipatesInTheExactProfileIdentity() {
        ProductModelProfile fixed = ProductModelProfile.parse("deepseek", "deepseek-flash", "high", 384_000, "FIXED");
        ProductModelProfile managed = ProductModelProfile.parse("deepseek", "deepseek-flash", "high", 384_000,
                "PROVIDER_MANAGED");
        assertThat(fixed).isNotEqualTo(managed);
        assertThatThrownBy(() -> ProductModelProfile.parse("deepseek", "deepseek-flash", "high", 384_000, null))
                .isInstanceOf(NullPointerException.class).hasMessage("outputBudgetMode");
        assertThatThrownBy(() -> ProductModelProfile.parse("deepseek", "deepseek-flash", "high", 384_000, "INFER"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
