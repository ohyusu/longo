package io.github.ohyusu.longo.producthost.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.producthost.configuration.ProductConfigurationStore.ProductConfiguration;
import io.github.ohyusu.longo.producthost.configuration.ProductConfigurationStore.ProductConfigurationException;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProductConfigurationFieldOwnershipTest {
    @TempDir
    Path temporary;

    @Test
    void publicValidatorRejectsEndpointFieldsForEveryNonCompatibleProvider() {
        ProductConfigurationStore store = store();
        for (String provider : List.of("deepseek", "openai", "zhipu", "anthropic")) {
            for (ProductConfiguration candidate : List.of(
                    new ProductConfiguration(1, provider, "selected-model", null,
                            "https://gateway.example/v1", null),
                    new ProductConfiguration(1, provider, "selected-model", null, null, "responses"),
                    new ProductConfiguration(1, provider, "selected-model", null,
                            "https://gateway.example/v1", "responses"))) {
                assertThatThrownBy(() -> store.validated(candidate))
                        .as("%s must own or reject every supplied endpoint field", provider)
                        .isInstanceOf(ProductConfigurationException.class)
                        .hasMessageContaining("Custom endpoint fields require the openai-compatible provider");
            }
        }
    }

    @Test
    void commandWriteRejectsDiscardedEndpointWithoutReplacingTheSavedChoice() throws Exception {
        ProductConfigurationStore store = store();
        ProductConfiguration original = store.write(
                new ProductConfiguration(1, "deepseek", "deepseek-v4-pro", "high", null, null));
        byte[] originalBytes = Files.readAllBytes(store.path());

        CommandReport report = command("write", "--provider", "deepseek", "--model", "gateway-model",
                "--base-url", "https://gateway.example/v1", "--wire-api", "responses");

        assertThat(report.exitCode()).isEqualTo(2);
        assertThat(report.output()).isEmpty();
        assertThat(report.error()).contains("Custom endpoint fields require the openai-compatible provider");
        assertThat(Files.readAllBytes(store.path())).isEqualTo(originalBytes);
        assertThat(store.read()).contains(original);
    }

    @Test
    void commandValidateRejectsUnsupportedWireApiWithoutPublishingSuccess() {
        CommandReport report = command("validate", "--provider", "deepseek", "--model", "deepseek-flash",
                "--wire-api", "responses");

        assertThat(report.exitCode()).isEqualTo(2);
        assertThat(report.output()).isEmpty();
        assertThat(report.error()).contains("Custom endpoint fields require the openai-compatible provider");
        assertThat(Files.exists(store().path())).isFalse();
    }

    @Test
    void ordinaryDeepSeekAndCompatibleEndpointChoicesStillRoundTrip() {
        CommandReport nativeChoice = command("write", "--provider", "deepseek", "--model", "deepseek-flash",
                "--reasoning-effort", "high");
        assertThat(nativeChoice.exitCode()).isZero();
        assertThat(nativeChoice.error()).isEmpty();
        assertThat(store().read()).contains(
                new ProductConfiguration(1, "deepseek", "deepseek-flash", "high", null, null));

        CommandReport compatibleChoice = command("write", "--provider", "openai-compatible", "--model",
                "gateway-model", "--base-url", "https://gateway.example/v1/", "--wire-api", "responses");
        assertThat(compatibleChoice.exitCode()).isZero();
        assertThat(compatibleChoice.error()).isEmpty();
        assertThat(store().read()).contains(new ProductConfiguration(1, "openai-compatible", "gateway-model", null,
                "https://gateway.example/v1", "responses"));
    }

    private ProductConfigurationStore store() {
        return new ProductConfigurationStore(temporary.resolve("configuration/config.json"),
                Set.of("deepseek", "openai", "openai-compatible", "zhipu", "anthropic"));
    }

    private CommandReport command(String... arguments) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ByteArrayOutputStream error = new ByteArrayOutputStream();
        int code = ProductConfigurationMain.run(arguments,
                new PrintStream(output, true, StandardCharsets.UTF_8),
                new PrintStream(error, true, StandardCharsets.UTF_8),
                Map.of("LONGO_CONFIG_DIRECTORY", temporary.resolve("configuration").toString(),
                        "LONGO_AVAILABLE_PROVIDERS", "deepseek,openai,openai-compatible,zhipu,anthropic"));
        return new CommandReport(code, output.toString(StandardCharsets.UTF_8), error.toString(StandardCharsets.UTF_8));
    }

    private record CommandReport(int exitCode, String output, String error) {}
}
