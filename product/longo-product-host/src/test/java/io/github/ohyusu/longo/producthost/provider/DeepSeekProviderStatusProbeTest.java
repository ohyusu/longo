package io.github.ohyusu.longo.producthost.provider;

import java.net.URI;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

class DeepSeekProviderStatusProbeTest {
    private static final String CREDENTIAL = "provider-status-secret-canary";
    @TempDir
    Path workspace;

    @Test
    void deadlineIncludesBodiesThatStallAfterImmediateHeaders() throws Exception {
        try (MockWebServer provider = new MockWebServer()) {
            provider.enqueue(json(200, "{\"object\":\"list\",\"data\":[]}").setBodyDelay(3, TimeUnit.SECONDS));
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-flash",
                            "DEEPSEEK_API_KEY", CREDENTIAL, "LONGO_BASE_URL", provider
                                .url("/v1")
                                .toString(), "LONGO_WORKSPACE", workspace.toString(),
                            "LONGO_MODEL_TIMEOUT_SECONDS", "1"), workspace);
            long started = System.nanoTime();
            assertThat(DeepSeekProviderStatusProbe.check(configuration).status())
                .isEqualTo(AppProtocol.ProviderConnectionStatus.UNREACHABLE);
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(2_500);
        }
    }

    @Test
    void checksAuthenticationAndExactModelWithoutGeneratingTokens() throws Exception {
        try (MockWebServer provider = new MockWebServer()) {
            provider.enqueue(
                    json(200,
                            """
                    {"object":"list","data":[
                      {"id":"deepseek-flash","object":"model","owned_by":"deepseek"},
                      {"id":"deepseek-v4-pro","object":"model","owned_by":"deepseek"}
                    ]}
                    """));

            AppProtocol.ProviderStatusResult result =
                    DeepSeekProviderStatusProbe.check(configuration(provider, "deepseek-flash"));

            assertThat(result.provider()).isEqualTo("deepseek");
            assertThat(result.model()).isEqualTo("deepseek-flash");
            assertThat(result.status()).isEqualTo(AppProtocol.ProviderConnectionStatus.READY);
            RecordedRequest request = provider.takeRequest(5, TimeUnit.SECONDS);
            assertThat(request).isNotNull();
            assertThat(request.getMethod()).isEqualTo("GET");
            assertThat(request.getPath()).isEqualTo("/v1/models");
            assertThat(request.getHeader("Authorization")).isEqualTo("Bearer " + CREDENTIAL);
            assertThat(request.getBodySize()).isZero();
            assertThat(result.toString()).doesNotContain(CREDENTIAL);
        }
    }

    @Test
    void treatsTheRetainedV4FlashAliasAsCurrentFlashOnlyForTheOfficialCatalog() {
        Set<String> currentOfficialModels = Set.of("deepseek-flash", "deepseek-v4-pro");

        assertThat(DeepSeekProviderStatusProbe.modelAvailable(currentOfficialModels, "deepseek-v4-flash", true)).isTrue();
        assertThat(DeepSeekProviderStatusProbe.modelAvailable(currentOfficialModels, "deepseek-v4-flash", false)).isFalse();
        assertThat(DeepSeekProviderStatusProbe.modelAvailable(currentOfficialModels, "custom-model", true)).isFalse();
    }

    @Test
    void checksOpenAiThroughTheSameZeroTokenModelDirectoryBoundary() throws Exception {
        try (MockWebServer provider = new MockWebServer()) {
            provider.enqueue(
                    json(200,
                            """
                    {"object":"list","data":[
                      {"id":"gpt-5.6-terra","object":"model","owned_by":"openai"}
                    ]}
                    """));

            AppProtocol.ProviderStatusResult result =
                    DeepSeekProviderStatusProbe.check(openAiConfiguration(provider, "gpt-5.6-terra"));

            assertThat(result.provider()).isEqualTo("openai");
            assertThat(result.model()).isEqualTo("gpt-5.6-terra");
            assertThat(result.status()).isEqualTo(AppProtocol.ProviderConnectionStatus.READY);
            RecordedRequest request = provider.takeRequest(5, TimeUnit.SECONDS);
            assertThat(request).isNotNull();
            assertThat(request.getMethod()).isEqualTo("GET");
            assertThat(request.getPath()).isEqualTo("/v1/models");
            assertThat(request.getHeader("Authorization")).isEqualTo("Bearer " + CREDENTIAL);
            assertThat(request.getBodySize()).isZero();
        }
    }

    @Test
    void checksAConfiguredOpenAiCompatibleModelDirectoryWithoutUsingTheOfficialCredential() throws Exception {
        try (MockWebServer provider = new MockWebServer()) {
            provider.enqueue(json(200, """
                    {"object":"list","data":[{"id":"gateway-model"}]}
                    """));

            AppProtocol.ProviderStatusResult result =
                    DeepSeekProviderStatusProbe.check(openAiCompatibleConfiguration(provider, "gateway-model"));

            assertThat(result.provider()).isEqualTo("openai-compatible");
            assertThat(result.status()).isEqualTo(AppProtocol.ProviderConnectionStatus.READY);
            RecordedRequest request = provider.takeRequest(5, TimeUnit.SECONDS);
            assertThat(request).isNotNull();
            assertThat(request.getPath()).isEqualTo("/v1/models");
            assertThat(request.getHeader("Authorization")).isEqualTo("Bearer " + CREDENTIAL);
        }
    }

    @Test
    void rejectsUnrelatedOrErrorObjectsOnTheFilesEndpoint() throws Exception {
        try (MockWebServer provider = new MockWebServer()) {
            for (String body : new String[]{"{}", "{\"error\":{}}", "{\"object\":\"list\",\"data\":{}}"}) {
                provider.enqueue(json(200, body));
                var result = DeepSeekProviderStatusProbe.check(zhipuConfiguration(provider, "glm-5.2"));
                assertThat(result.status()).isEqualTo(AppProtocol.ProviderConnectionStatus.INVALID_RESPONSE);
            }
        }
    }

    @Test
    void checksZhipuThroughItsDocumentedZeroGenerationCredentialBoundary() throws Exception {
        try (MockWebServer provider = new MockWebServer()) {
            provider.enqueue(json(200, """
                    {"object":"list","data":[]}
                    """));

            AppProtocol.ProviderStatusResult result =
                    DeepSeekProviderStatusProbe.check(zhipuConfiguration(provider, "glm-5.2"));

            assertThat(result.provider()).isEqualTo("zhipu");
            assertThat(result.model()).isEqualTo("glm-5.2");
            assertThat(result.status()).isEqualTo(AppProtocol.ProviderConnectionStatus.READY);
            RecordedRequest request = provider.takeRequest(5, TimeUnit.SECONDS);
            assertThat(request).isNotNull();
            assertThat(request.getPath()).isEqualTo("/v1/files");
            assertThat(request.getHeader("Authorization")).isEqualTo("Bearer " + CREDENTIAL);
            assertThat(request.getBodySize()).isZero();
        }
    }

    @Test
    void classifiesCredentialAndAvailabilityFailuresWithoutReturningProviderBodies() throws Exception {
        try (MockWebServer provider = new MockWebServer()) {
            provider.enqueue(json(401, "{\"error\":{\"message\":\"secret provider detail\"}}"));
            provider.enqueue(json(403, "{\"error\":{\"message\":\"project permission detail\"}}"));
            provider.enqueue(
                    json(200,
                            """
                    {"object":"list","data":[
                      {"id":"deepseek-v4-pro","object":"model","owned_by":"deepseek"}
                    ]}
                    """));
            provider.enqueue(json(503, "{\"error\":\"maintenance detail\"}"));
            provider.enqueue(json(200, "{not-json"));

            assertThat(DeepSeekProviderStatusProbe.check(configuration(provider, "deepseek-v4-flash")).status())
                .isEqualTo(AppProtocol.ProviderConnectionStatus.UNAUTHENTICATED);
            assertThat(DeepSeekProviderStatusProbe.check(configuration(provider, "deepseek-v4-flash")).status())
                .isEqualTo(AppProtocol.ProviderConnectionStatus.PERMISSION_DENIED);
            assertThat(DeepSeekProviderStatusProbe.check(configuration(provider, "deepseek-v4-flash")).status())
                .isEqualTo(AppProtocol.ProviderConnectionStatus.MODEL_UNAVAILABLE);
            assertThat(DeepSeekProviderStatusProbe.check(configuration(provider, "deepseek-v4-flash")).status())
                .isEqualTo(AppProtocol.ProviderConnectionStatus.PROVIDER_UNAVAILABLE);
            AppProtocol.ProviderStatusResult invalid =
                    DeepSeekProviderStatusProbe.check(configuration(provider, "deepseek-v4-flash"));
            assertThat(invalid.status()).isEqualTo(AppProtocol.ProviderConnectionStatus.INVALID_RESPONSE);
            assertThat(invalid.toString())
                .doesNotContain("secret provider detail", "project permission detail", "maintenance detail");
        }
    }

    @Test
    void derivesTheDirectoryEndpointFromBaseAndFullChatUris() {
        assertThat(DeepSeekProviderStatusProbe.modelsEndpoint(URI.create("https://api.deepseek.com")))
            .hasToString("https://api.deepseek.com/models");
        assertThat(DeepSeekProviderStatusProbe.modelsEndpoint(URI.create(
                "https://gateway.example/v1/chat/completions")))
            .hasToString("https://gateway.example/v1/models");
    }

    private ProductHostConfiguration configuration(MockWebServer provider, String model) {
        return ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "deepseek",
                        "LONGO_MODEL", model, "DEEPSEEK_API_KEY", CREDENTIAL, "LONGO_BASE_URL",
                        provider.url("/v1").toString(), "LONGO_WORKSPACE", workspace.toString(),
                        "LONGO_SESSION_DIRECTORY", workspace.resolve("sessions").toString()), workspace);
    }

    private ProductHostConfiguration openAiConfiguration(MockWebServer provider, String model) {
        return ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "openai",
                        "LONGO_MODEL", model, "OPENAI_API_KEY", CREDENTIAL, "LONGO_BASE_URL",
                        provider.url("/v1").toString(), "LONGO_WORKSPACE", workspace.toString(),
                        "LONGO_SESSION_DIRECTORY", workspace.resolve("sessions").toString()), workspace);
    }

    private ProductHostConfiguration zhipuConfiguration(MockWebServer provider, String model) {
        return ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "zhipu",
                        "LONGO_MODEL", model, "ZHIPU_API_KEY", CREDENTIAL, "LONGO_BASE_URL",
                        provider.url("/v1").toString(), "LONGO_WORKSPACE", workspace.toString(),
                        "LONGO_SESSION_DIRECTORY", workspace.resolve("sessions").toString()), workspace);
    }

    private ProductHostConfiguration openAiCompatibleConfiguration(MockWebServer provider, String model) {
        return ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "openai-compatible",
                        "LONGO_MODEL", model, "OPENAI_COMPATIBLE_API_KEY", CREDENTIAL,
                        "LONGO_BASE_URL", provider.url("/v1").toString(), "LONGO_WORKSPACE",
                        workspace.toString(), "LONGO_SESSION_DIRECTORY",
                        workspace.resolve("sessions").toString()), workspace);
    }

    private static MockResponse json(int status, String body) {
        return new MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body);
    }
}
