package io.github.ohyusu.longo.producthost.configuration;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.util.HashMap;
import java.util.Objects;
import io.github.ohyusu.longo.producthost.provider.ProductModelFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductModelCatalogTest {
    @TempDir
    Path root;

    @Test
    void equalCeilingsWithDifferentBudgetModesHaveDifferentPublishedIdentities() throws Exception {
        ProductModelCatalog managed = catalog(Map.of());
        ProductModelCatalog fixed = catalog(Map.of("LONGO_MAX_OUTPUT_TOKENS", "384000"));
        ProductModelProfile managedProfile = managed.resolve(managed.defaultProfileId());
        ProductModelProfile fixedProfile = fixed.resolve(fixed.defaultProfileId());

        assertThat(managedProfile.provider()).isEqualTo(fixedProfile.provider());
        assertThat(managedProfile.model()).isEqualTo(fixedProfile.model());
        assertThat(managedProfile.reasoningEffort()).isEqualTo(fixedProfile.reasoningEffort());
        assertThat(managedProfile.maxOutputTokens()).isEqualTo(fixedProfile.maxOutputTokens());
        assertThat(managedProfile.outputBudgetMode()).isEqualTo(ProductModelProfile.OutputBudgetMode.PROVIDER_MANAGED);
        assertThat(fixedProfile.outputBudgetMode()).isEqualTo(ProductModelProfile.OutputBudgetMode.FIXED);
        assertThat(managed.defaultProfileId()).isNotEqualTo(fixed.defaultProfileId());
    }

    @Test
    void anotherProvidersExplicitProcessBudgetDoesNotDefineTheDeepSeekDefault() throws Exception {
        ProductHostConfiguration process = configuration(Map.of("LONGO_PROVIDER", "openai",
                "LONGO_MODEL", "gpt-5.6-sol", "OPENAI_API_KEY", "fixture-openai",
                "LONGO_MAX_OUTPUT_TOKENS", "8192"));
        ProductModelCatalog catalog = ProductModelCatalog.from(process, ProductModelFactory::builtInCapabilityProfile);

        assertThat(catalog.protocolOptions()).filteredOn(option -> option.provider().equals("deepseek"))
                .isNotEmpty().allSatisfy(option -> {
                    ProductModelProfile profile = catalog.resolve(option.profileId());
                    assertThat(profile.maxOutputTokens()).isEqualTo(384_000);
                    assertThat(profile.outputBudgetMode()).isEqualTo(ProductModelProfile.OutputBudgetMode.PROVIDER_MANAGED);
                    assertThat(process.forModelProfile(profile).modelProfile()).isEqualTo(profile);
                });
        assertThat(catalog.resolve(catalog.defaultProfileId()).maxOutputTokens()).isEqualTo(8_192);
        assertThat(catalog.resolve(catalog.defaultProfileId()).outputBudgetMode()).isEqualTo(ProductModelProfile.OutputBudgetMode.FIXED);
    }

    @Test
    void unrelatedCredentialsDoNotRequireMissingOptionalProviderPacks() throws Exception {
        assertThat(ProductModelFactory.availableProviders())
            .contains(ProductHostConfiguration.Provider.DEEPSEEK)
            .doesNotContain(ProductHostConfiguration.Provider.OPENAI, ProductHostConfiguration.Provider.ZHIPU);
        ProductHostConfiguration nativeConfiguration = configuration(Map.of("OPENAI_API_KEY", "unrelated-fixture-key",
                "ZHIPU_API_KEY", "another-unrelated-fixture-key"));

        ProductModelCatalog catalog = ProductModelCatalog.from(nativeConfiguration);

        assertThat(catalog.protocolOptions()).allSatisfy(option -> assertThat(option.provider()).isEqualTo("deepseek"));
        assertThat(catalog.resolve(catalog.defaultProfileId()).provider())
            .isEqualTo(ProductHostConfiguration.Provider.DEEPSEEK);
        ProductHostConfiguration explicitlySelected = configuration(Map.of("LONGO_PROVIDER", "openai",
                "LONGO_MODEL", "gpt-5.6-sol", "OPENAI_API_KEY", "selected-fixture-key"));
        assertThatThrownBy(() -> ProductModelCatalog.from(explicitlySelected))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Provider pack is not installed: openai");
    }

    @Test
    void unknownDiscoveredDeepSeekModelDoesNotInventAReasoningContractOrBreakTheCatalog() throws Exception {
        Files.writeString(root.resolve("model-catalog.json"),
                """
                {"schemaVersion":3,"providers":{"deepseek":{"baseUrl":"", "fetchedAt":"2026-10-22T00:00:00Z",
                "models":["deepseek-v4-pro","deepseek-future-unknown"]}}}
                """);
        assertThat(catalog(Map.of()).protocolOptions())
            .extracting(option -> option.model())
            .contains("deepseek-v4-pro")
            .doesNotContain("deepseek-future-unknown");
    }

    @Test
    void incompatibleEndpointCacheCannotPublishAnotherGatewaysModels() throws Exception {
        Files.writeString(root.resolve("model-catalog.json"),
                """
                {"schemaVersion":3,"providers":{"openai-compatible":{"baseUrl":"https://other.example.invalid/v1",
                "fetchedAt":"2026-10-22T00:00:00Z","models":["private-other-model"]}}}
                """);
        ProductModelCatalog catalog = catalog(Map.of("LONGO_PROVIDER", "openai-compatible",
                "LONGO_MODEL", "my-selected-model", "LONGO_BASE_URL",
                "https://gateway.example.invalid/v1", "OPENAI_COMPATIBLE_API_KEY", "fixture-compatible-secret"));
        assertThat(catalog.protocolOptions())
            .filteredOn(option -> option.provider().equals("openai-compatible"))
            .extracting(option -> option.model())
            .containsExactly("my-selected-model");
    }

    @Test
    void publishesEverySupportedFlashAndProReasoningProfileForTheOfficialDeepSeekEndpoint() throws Exception {
        ProductModelCatalog catalog = catalog(Map.of());

        assertThat(catalog.protocolOptions())
            .extracting(option -> option.model() + ":" + option.reasoningEffort())
            .containsExactly("deepseek-flash:auto", "deepseek-flash:off", "deepseek-flash:low", "deepseek-flash:high",
                    "deepseek-flash:max", "deepseek-v4-pro:auto", "deepseek-v4-pro:off", "deepseek-v4-pro:low",
                    "deepseek-v4-pro:high", "deepseek-v4-pro:max");
        assertThat(catalog.protocolOptions())
            .extracting(option -> option.reasoningEffort() + ":" + option.maxOutputTokens())
            .containsExactly("auto:384000", "off:384000", "low:384000", "high:384000", "max:384000", "auto:384000",
                    "off:384000", "low:384000", "high:384000", "max:384000");
        assertThat(catalog.protocolOptions()).allSatisfy(option -> {
            assertThat(option.capabilities().contextWindowTokens()).isEqualTo(1_000_000L);
            assertThat(option.capabilities().promptCacheMode())
                .isEqualTo(
                        AppProtocol.ProductPromptCacheMode.AUTOMATIC_PREFIX);
            assertThat(option.pricing().available()).isTrue();
            assertThat(option.pricing().source()).startsWith("https://");
            assertThat(option.pricing().rateMode())
                .isEqualTo(
                        AppProtocol.ProductPricingMode.SCHEDULED_MAXIMUM);
        });
        assertThat(catalog.protocolOptions().get(0).pricing().inputPerMillion()).isEqualTo("0.30");
        assertThat(catalog.protocolOptions().get(1).pricing().inputPerMillion()).isEqualTo("0.30");
        assertThat(catalog.protocolOptions().get(3).pricing().inputPerMillion()).isEqualTo("0.30");
        assertThat(catalog.protocolOptions().get(5).pricing().inputPerMillion()).isEqualTo("1.32");
        assertThat(catalog.protocolOptions().get(9).pricing().inputPerMillion()).isEqualTo("1.32");
        assertThat(catalog.resolve(catalog.defaultProfileId()).model()).isEqualTo("deepseek-v4-pro");
        assertThatThrownBy(() -> catalog.resolve("client-invented"))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("not published");

        ProductModelCatalog flashDefault = catalog(Map.of("LONGO_MODEL", "deepseek-flash"));
        assertThat(flashDefault.protocolOptions())
            .extracting(option -> option.model() + ":" + option.reasoningEffort())
            .containsExactly("deepseek-flash:auto", "deepseek-flash:off", "deepseek-flash:low", "deepseek-flash:high",
                    "deepseek-flash:max", "deepseek-v4-pro:auto", "deepseek-v4-pro:off", "deepseek-v4-pro:low",
                    "deepseek-v4-pro:high", "deepseek-v4-pro:max");
        assertThat(flashDefault.resolve(flashDefault.defaultProfileId()))
            .extracting(ProductModelProfile::model, ProductModelProfile::reasoningEffort)
            .containsExactly("deepseek-flash", "auto");

        ProductModelCatalog configuredAlias = catalog(Map.of("LONGO_MODEL", "deepseek-v4-flash"));
        assertThat(configuredAlias.resolve(configuredAlias.defaultProfileId()))
            .extracting(ProductModelProfile::model, ProductModelProfile::reasoningEffort)
            .containsExactly("deepseek-v4-flash", "auto");
        assertThat(configuredAlias.protocolOptions()).filteredOn(option -> option.model().equals("deepseek-v4-flash"))
            .singleElement().satisfies(option -> {
                assertThat(option.reasoningEffort()).isEqualTo("auto");
                assertThat(option.pricing().inputPerMillion()).isEqualTo("0.30");
            });
    }

    @Test
    void discoveredAliasRetainsItsCurrentProviderReasoningContract() throws Exception {
        Files.writeString(root.resolve("model-catalog.json"),
                """
                {"schemaVersion":3,"providers":{"deepseek":{"baseUrl":"","fetchedAt":"2026-10-22T00:00:00Z",
                "models":["deepseek-v4-flash"]}}}
                """);
        ProductModelCatalog discovered = catalog(Map.of());

        assertThat(discovered.protocolOptions()).filteredOn(option -> option.model().equals("deepseek-v4-flash"))
            .extracting(option -> option.reasoningEffort())
            .containsExactly("auto", "off", "low", "high", "max");
        assertThat(discovered.protocolOptions()).hasSize(15);
        assertThat(discovered.resolve(discovered.defaultProfileId()).model()).isEqualTo("deepseek-v4-pro");
    }

    @Test
    void doesNotInventSiblingModelsForACustomCompatibleEndpoint() throws Exception {
        ProductModelCatalog catalog =
                catalog(Map.of("LONGO_BASE_URL", "https://models.example.invalid/v1/"));

        assertThat(catalog.protocolOptions())
            .extracting(option -> option.model())
            .containsExactly("deepseek-v4-pro");
        assertThat(catalog.protocolOptions().get(0).pricing().available()).isFalse();
        assertThat(catalog.protocolOptions().get(0).capabilities().contextWindowTokens()).isZero();
        assertThat(catalog.protocolOptions().get(0).capabilities().contextWindowMode())
            .isEqualTo(AppProtocol.ProductContextWindowMode.UNKNOWN);
        assertThat(catalog.protocolOptions().get(0).capabilities().promptCacheMode())
            .isEqualTo(AppProtocol.ProductPromptCacheMode.UNKNOWN);
        assertThat(catalog.protocolOptions().get(0).maxOutputTokens()).isEqualTo(256_000);
    }

    @Test
    void publishesSupportedOpenAiModelsForTheOfficialEndpoint() throws Exception {
        ProductModelCatalog catalog = catalog(Map.of("LONGO_PROVIDER", "openai", "LONGO_MODEL",
                "gpt-5.6-terra", "OPENAI_API_KEY", "fixture-openai-secret"));

        assertThat(catalog.protocolOptions())
            .extracting(option -> option.model() + ":" + option.reasoningEffort())
            .contains("gpt-5.6-terra:low", "gpt-5.6-terra:medium", "gpt-5.6-terra:high", "gpt-5.6-terra:xhigh",
                    "gpt-5.6-terra:max", "gpt-5.6-sol:medium", "gpt-5.6-luna:medium")
            .noneMatch(profile -> profile.endsWith(":none"));
        assertThat(catalog.resolve(catalog.defaultProfileId()))
            .extracting(ProductModelProfile::model, ProductModelProfile::reasoningEffort)
            .containsExactly("gpt-5.6-terra", "medium");
    }

    @Test
    void publishesDiscoveredModelsWithoutInventingUndocumentedReasoningCapabilities() throws Exception {
        Files.writeString(root.resolve("model-catalog.json"),
                """
                {"schemaVersion":3,"providers":{"openai":{"baseUrl":"","fetchedAt":"2026-08-28T00:00:00Z",
                "models":["gpt-5.6-terra","gpt-5.7-terra"]}}}
                """);
        ProductModelCatalog catalog = catalog(Map.of("LONGO_PROVIDER", "openai", "LONGO_MODEL",
                "gpt-5.7-terra", "OPENAI_API_KEY", "fixture-openai-secret"));

        assertThat(catalog.protocolOptions())
            .filteredOn(option -> option.model().equals("gpt-5.7-terra"))
            .extracting(option -> option.reasoningEffort())
            .containsExactly("medium");
        assertThat(catalog.resolve(catalog.defaultProfileId()))
            .extracting(ProductModelProfile::model, ProductModelProfile::reasoningEffort)
            .containsExactly("gpt-5.7-terra", "medium");
    }

    @Test
    void publishesEachConfiguredProviderWithoutTruncatingLaterCatalogs() throws Exception {
        ProductModelCatalog catalog = catalog(Map.of("LONGO_PROVIDER", "openai", "LONGO_MODEL",
                "gpt-5.6-sol", "OPENAI_API_KEY", "fixture-openai-secret", "ZHIPU_API_KEY", "fixture-zhipu-secret"));

        assertThat(catalog.protocolOptions())
            .extracting(option -> option.provider() + ":" + option.model())
            .contains("openai:gpt-5.6-sol", "deepseek:deepseek-flash", "deepseek:deepseek-v4-pro",
                    "zhipu:glm-5.2", "zhipu:glm-4.7-flash");
        assertThat(catalog.protocolOptions()).hasSize(27);
    }

    @Test
    void publishesOnlyDiscoveredCompatibleModelsWithFamilySpecificReasoningEfforts() throws Exception {
        Files.writeString(root.resolve("model-catalog.json"),
                """
                {"schemaVersion":3,"providers":{"openai-compatible":{"baseUrl":"https://gateway.example.invalid/v1","fetchedAt":"2026-08-30T00:00:00Z",
                "models":["gpt-5.6-terra","gpt-5.6-sol","gpt-5.6-luna","gpt-5.5"]}}}
                """);
        ProductModelCatalog catalog = catalog(Map.of("LONGO_PROVIDER", "openai-compatible",
                "LONGO_MODEL", "gpt-5.6-sol", "LONGO_BASE_URL",
                "https://gateway.example.invalid/v1", "OPENAI_COMPATIBLE_API_KEY", "fixture-compatible-secret"));

        assertThat(catalog.protocolOptions())
            .filteredOn(option -> option.provider().equals("openai-compatible"))
            .extracting(option -> option.model() + ":" + option.reasoningEffort())
            .containsExactly("gpt-5.6-sol:low", "gpt-5.6-sol:medium", "gpt-5.6-sol:high", "gpt-5.6-sol:xhigh",
                    "gpt-5.6-sol:max", "gpt-5.6-terra:low", "gpt-5.6-terra:medium", "gpt-5.6-terra:high",
                    "gpt-5.6-terra:xhigh", "gpt-5.6-terra:max", "gpt-5.6-luna:low", "gpt-5.6-luna:medium",
                    "gpt-5.6-luna:high", "gpt-5.6-luna:xhigh", "gpt-5.6-luna:max", "gpt-5.5:low", "gpt-5.5:medium",
                    "gpt-5.5:high", "gpt-5.5:xhigh");
        assertThat(catalog.resolve(catalog.defaultProfileId()))
            .extracting(ProductModelProfile::model, ProductModelProfile::reasoningEffort)
            .containsExactly("gpt-5.6-sol", "medium");
    }

    @Test
    void doesNotInventReasoningSupportForUnknownCompatibleModels() throws Exception {
        // Generated by the real Desktop discoverProductModels serializer with a fixture HTTP response.
        try (var fixture = getClass().getResourceAsStream("/desktop-model-catalog-v3.json")) {
            Files.copy(Objects.requireNonNull(fixture), root.resolve("model-catalog.json"));
        }
        ProductModelCatalog catalog = catalog(Map.of("LONGO_PROVIDER", "openai-compatible",
                "LONGO_MODEL", "vendor-reasoner", "LONGO_OPENAI_REASONING_EFFORT", "high",
                "LONGO_BASE_URL", "https://gateway.example.invalid/v1", "OPENAI_COMPATIBLE_API_KEY",
                "fixture-compatible-secret"));

        assertThat(catalog.protocolOptions())
            .filteredOn(option -> option.provider().equals("openai-compatible"))
            .extracting(option -> option.model() + ":" + option.reasoningEffort())
            .containsExactly("vendor-reasoner:high", "vendor-chat:");
    }

    @Test
    void rejectsAConfiguredEffortThatTheKnownOfficialModelDoesNotSupport() throws Exception {
        ProductHostConfiguration configuration = configuration(Map.of("LONGO_PROVIDER", "openai",
                "LONGO_MODEL", "gpt-5.6-sol", "LONGO_OPENAI_REASONING_EFFORT", "none",
                "OPENAI_API_KEY", "fixture-openai-secret"));

        assertThatThrownBy(() -> ProductModelCatalog.from(configuration, ProductModelFactory::builtInCapabilityProfile))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("not supported for model gpt-5.6-sol")
            .hasMessageContaining("low, medium, high, xhigh, max");
    }

    @Test
    void publishesSupportedZhipuModelsForTheOfficialEndpoint() throws Exception {
        ProductModelCatalog catalog = catalog(Map.of("LONGO_PROVIDER", "zhipu", "LONGO_MODEL",
                "glm-5.2", "ZHIPU_API_KEY", "fixture-zhipu-secret"));

        assertThat(catalog.protocolOptions())
            .extracting(option -> option.model() + ":" + option.reasoningEffort())
            .containsExactly("glm-5.2:", "glm-4.7-flash:", "deepseek-flash:auto", "deepseek-flash:off",
                    "deepseek-flash:low", "deepseek-flash:high", "deepseek-flash:max", "deepseek-v4-pro:auto",
                    "deepseek-v4-pro:off", "deepseek-v4-pro:low", "deepseek-v4-pro:high", "deepseek-v4-pro:max");
        assertThat(catalog.resolve(catalog.defaultProfileId()).model()).isEqualTo("glm-5.2");
    }

    private ProductHostConfiguration configuration(Map<String, String> additions) throws Exception {
        Path workspace = Files.createDirectories(root.resolve("workspace"));
        HashMap<String, String> environment = new HashMap<>(Map.of("LONGO_PROVIDER",
                "deepseek", "LONGO_MODEL", "deepseek-v4-pro", "DEEPSEEK_API_KEY", "fixture-secret",
                "LONGO_WORKSPACE", workspace.toString(), "LONGO_SESSION_DIRECTORY",
                root.resolve("sessions").toString(), "LONGO_PRODUCT_STATE_FILE",
                root.resolve("ui.json").toString()));
        environment.putAll(additions);
        return ProductHostConfiguration.fromEnvironment(environment, workspace);
    }

    private ProductModelCatalog catalog(Map<String, String> additions) throws Exception {
        return ProductModelCatalog.from(configuration(additions), ProductModelFactory::builtInCapabilityProfile);
    }
}
