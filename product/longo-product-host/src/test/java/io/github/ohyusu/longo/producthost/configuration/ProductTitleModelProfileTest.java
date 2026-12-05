package io.github.ohyusu.longo.producthost.configuration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;

class ProductTitleModelProfileTest {
    @TempDir
    Path root;

    @Test
    void selectsFirstPartySmallModelsAndDisablesDeepSeekReasoning() throws Exception {
        ProductHostConfiguration deepSeek = configuration("deepseek", "deepseek-v4-pro", "DEEPSEEK_API_KEY");
        ProductHostConfiguration deepSeekTitle = ProductModelCatalog.titleGenerationConfiguration(deepSeek);
        assertThat(deepSeekTitle.model()).isEqualTo("deepseek-flash");
        assertThat(deepSeekTitle.deepSeekEffort().orElseThrow().configurationValue()).isEqualTo("off");
        assertThat(deepSeekTitle.maxOutputTokens()).isEqualTo(64);
        assertThat(deepSeekTitle.outputBudgetMode()).isEqualTo(ProductModelProfile.OutputBudgetMode.FIXED);

        ProductHostConfiguration openAi = configuration("openai", "gpt-5.6-sol", "OPENAI_API_KEY");
        ProductHostConfiguration openAiTitle = ProductModelCatalog.titleGenerationConfiguration(openAi);
        assertThat(openAiTitle.model()).isEqualTo("gpt-5.6-luna");
        assertThat(openAiTitle.maxOutputTokens()).isEqualTo(64);
    }

    @Test
    void keepsCustomEndpointModelIdentityWhileBoundingItsTitleBudget() throws Exception {
        Map<String, String> values = base("deepseek", "private-reasoner", "DEEPSEEK_API_KEY");
        values.put("LONGO_BASE_URL", "https://models.example.test/v1");
        ProductHostConfiguration title =
                ProductModelCatalog.titleGenerationConfiguration(ProductHostConfiguration.fromEnvironment(values, root));

        assertThat(title.model()).isEqualTo("private-reasoner");
        assertThat(title.deepSeekEffort().orElseThrow().configurationValue()).isEqualTo("off");
        assertThat(title.maxOutputTokens()).isEqualTo(64);
    }

    @Test
    void explicitOfficialDeepSeekEndpointStillUsesTheFlashTitleModel() throws Exception {
        Map<String, String> values = base("deepseek", "deepseek-v4-pro", "DEEPSEEK_API_KEY");
        values.put("LONGO_BASE_URL", "https://api.deepseek.com/v1");
        ProductHostConfiguration title =
                ProductModelCatalog.titleGenerationConfiguration(ProductHostConfiguration.fromEnvironment(values, root));

        assertThat(title.model()).isEqualTo("deepseek-flash");
        assertThat(title.deepSeekEffort().orElseThrow().configurationValue()).isEqualTo("off");
    }

    private ProductHostConfiguration configuration(String provider, String model, String credential) throws Exception {
        return ProductHostConfiguration.fromEnvironment(base(provider, model, credential), root);
    }

    private Map<String, String> base(String provider, String model, String credential) throws Exception {
        Path workspace = root.resolve("workspace-" + provider);
        Files.createDirectories(workspace);
        LinkedHashMap<String, String> values = new LinkedHashMap<>();
        values.put("LONGO_PROVIDER", provider);
        values.put("LONGO_MODEL", model);
        values.put(credential, "fixture-secret");
        values.put("LONGO_WORKSPACE", workspace.toString());
        values.put("LONGO_SESSION_DIRECTORY", root.resolve("sessions-" + provider).toString());
        values.put("LONGO_PRODUCT_STATE_FILE", root.resolve("state-" + provider + "/ui.json").toString());
        return values;
    }
}
