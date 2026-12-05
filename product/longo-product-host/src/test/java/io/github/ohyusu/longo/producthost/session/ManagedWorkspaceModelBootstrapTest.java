package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.durable.material.CredentialRef;
import io.github.ohyusu.longo.durable.material.ScopeContext;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductModelOptionsContributor;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Published selection and offline Provider construction; no database, listener, qualification or model call. */
class ManagedWorkspaceModelBootstrapTest {
    @TempDir Path temporary;
    private static final CredentialRef CREDENTIAL = new CredentialRef("model-authority", "model-key");
    private static final String RUNTIME_ID = "opaque-runtime-model";

    @Test void specificationTwoCanonicallyPreservesOpaqueIdentityAndSeparateProviderSelector() {
        var spec = spec(model("deepseek", RUNTIME_ID, "deepseek-flash", "https://api.deepseek.com/v1",
                Map.of("reasoningEffort", "off", "maxOutputTokens", "1024"), 30_000));
        var decoded = ManagedWorkspaceReleaseSpec.read(spec.bytes());
        assertEquals(spec, decoded);
        assertEquals("cfa.workspace-release-spec/2", ManagedWorkspaceReleaseSpec.SCHEMA);
        assertEquals(RUNTIME_ID, decoded.model().modelId());
        assertEquals("deepseek-flash", decoded.model().providerModelId());
        assertNotEquals(decoded.model().modelId(), decoded.model().providerModelId());
        assertArrayEquals(spec.bytes(), decoded.bytes());
    }

    @Test void oldSchemaMissingSelectorAndAmbiguousWhitespaceFailWithoutInference() {
        var value = model("deepseek", RUNTIME_ID, "deepseek-flash", "https://api.deepseek.com/v1", Map.of(), 30_000);
        String encoded = new String(spec(value).bytes(), StandardCharsets.UTF_8);
        var old = assertThrows(IllegalArgumentException.class, () -> ManagedWorkspaceReleaseSpec.read(
                encoded.replace("cfa.workspace-release-spec/2", "cfa.workspace-release-spec/1").getBytes(StandardCharsets.UTF_8)));
        assertTrue(old.getMessage().contains("explicit providerModelId requires /2"));
        String absent = encoded.replace("\"providerModelId\":\"deepseek-flash\",", "");
        assertNotEquals(encoded, absent);
        assertThrows(IllegalArgumentException.class, () -> ManagedWorkspaceReleaseSpec.read(absent.getBytes(StandardCharsets.UTF_8)));
        assertThrows(IllegalArgumentException.class, () -> model("deepseek", RUNTIME_ID, " deepseek-flash ",
                "https://api.deepseek.com/v1", Map.of(), 30_000));
    }

    @Test void eachReleaseUsesItsOwnSelectorEffortBudgetAndWindowInsteadOfCurrentProductProfile() throws Exception {
        var config = configuration();
        var first = model("deepseek", "opaque-one", "deepseek-flash", "https://one.example/v1",
                Map.of("reasoningEffort", "off", "maxOutputTokens", "1024"), 30_000);
        var second = model("deepseek", "opaque-two", "deepseek-v4-pro", "https://two.example/v1",
                Map.of("reasoningEffort", "high", "maxOutputTokens", "2048"), 45_000);
        var a = ManagedWorkspaceServiceBootstrap.modelConfiguration(config, first);
        var b = ManagedWorkspaceServiceBootstrap.modelConfiguration(config, second);
        assertEquals("deepseek-flash", a.model()); assertEquals("deepseek-v4-pro", b.model());
        assertEquals("off", a.reasoningEffort()); assertEquals("high", b.reasoningEffort());
        assertEquals(1024, a.maxOutputTokens()); assertEquals(2048, b.maxOutputTokens());
        assertEquals(Duration.ofSeconds(30), a.modelTimeout()); assertEquals(Duration.ofSeconds(45), b.modelTimeout());
        assertEquals(URI.create(first.endpointUri()), a.baseUrl().orElseThrow());
        assertEquals(URI.create(second.endpointUri()), b.baseUrl().orElseThrow());
        assertNotEquals(config.product.modelProfile().model(), a.model());
        assertNotEquals(config.product.modelProfile().model(), b.model());
    }

    @Test void existingProviderConfigurationsRetainExactSelectionOptionsAndExplicitEndpoints() throws Exception {
        var config = configuration();
        for (String provider : List.of("deepseek", "openai", "openai-compatible", "anthropic")) {
            String selector = switch(provider) {
                case "deepseek" -> "deepseek-flash";
                case "anthropic" -> "claude-fixture-version";
                default -> "gpt-fixture-version";
            };
            Map<String, String> options = provider.equals("anthropic") ? Map.of("maxOutputTokens", "3072")
                    : Map.of("maxOutputTokens", "3072", "reasoningEffort", "high");
            String endpoint = switch(provider) {
                case "deepseek" -> "https://api.deepseek.com/v1";
                case "openai" -> "https://api.openai.com/v1";
                case "anthropic" -> "https://api.anthropic.com";
                default -> "https://gateway.example/v1";
            };
            var value = model(provider, RUNTIME_ID, selector, endpoint, options, 57_000);
            var actual = ManagedWorkspaceServiceBootstrap.modelConfiguration(config, value);
            assertEquals(provider, actual.provider().id()); assertEquals(selector, actual.model());
            assertEquals(URI.create(endpoint), actual.baseUrl().orElseThrow(), "Published endpoint must never be silently omitted");
            assertEquals(3072, actual.maxOutputTokens()); assertEquals(Duration.ofSeconds(57), actual.modelTimeout());
            assertEquals(provider.equals("anthropic") ? "" : "high", actual.reasoningEffort());
            assertEquals("model-secret", actual.apiKey());
        }
    }

    @Test void fractionalWindowAndUnsupportedProviderReasoningRemainRejected() throws Exception {
        var config = configuration();
        assertThrows(IllegalArgumentException.class, () -> ManagedWorkspaceServiceBootstrap.modelConfiguration(config,
                model("deepseek", RUNTIME_ID, "deepseek-flash", "https://api.deepseek.com/v1", Map.of(), 30_001)));
        assertThrows(IllegalArgumentException.class, () -> ManagedWorkspaceServiceBootstrap.modelConfiguration(config,
                model("anthropic", RUNTIME_ID, "claude-fixture-version", "https://api.anthropic.com",
                        Map.of("reasoningEffort", "high"), 30_000)));
    }

    @Test void actualDeepSeekFactoryProducesPublishedRuntimeIdentityAndRetainsOfficialProfiles() throws Exception {
        var config = configuration();
        var declared = model("deepseek", "deepseek:deepseek-flash:thinking-off", "deepseek-flash",
                "https://api.deepseek.com/v1", Map.of("reasoningEffort", "off", "maxOutputTokens", "1024"), 30_000);
        try (var handle = ManagedWorkspaceServiceBootstrap.model(config, declared)) {
            assertEquals(declared.modelId(), handle.model().id());
            assertNotEquals(declared.providerModelId(), handle.model().id());
            assertEquals(1_000_000L, handle.capabilityProfile().contextWindowTokens());
            assertTrue(handle.pricingProfile().isPresent());
        }
    }

    @Test void customEndpointDoesNotInheritOfficialDeepSeekProfiles() throws Exception {
        var config = configuration();
        var declared = model("deepseek", "deepseek:deepseek-flash:thinking-off", "deepseek-flash",
                "https://gateway.example/v1", Map.of("reasoningEffort", "off", "maxOutputTokens", "1024"), 30_000);
        try (var handle = ManagedWorkspaceServiceBootstrap.model(config, declared)) {
            assertEquals(declared.modelId(), handle.model().id());
            assertFalse(handle.capabilityProfile().hasKnownContextWindow());
            assertTrue(handle.pricingProfile().isEmpty());
        }
    }

    @Test void publishedRequestOptionsRemainExactAndDoNotReplaceModelSelection() throws Exception {
        var config = configuration();
        var declared = model("deepseek", "deepseek:deepseek-flash:thinking-off", "deepseek-flash",
                "https://gateway.example/v1", Map.of("reasoningEffort", "off", "maxOutputTokens", "1024"), 30_000);
        try (var handle = ManagedWorkspaceServiceBootstrap.model(config, declared)) {
            var selected = new ResolvedModel(ContributionIdentity.of("fixture", "1"), handle.model());
            var step = HarnessStepContext.builder(AgentId.of("fixture"), RunId.of("run"), TurnId.of("turn"),
                    Instant.now().plusSeconds(30)).build();
            var deepseek = ProductModelOptionsContributor.published(declared.providerId(), declared.options());
            assertEquals(Map.of("maxTokens", 1024), deepseek.contribute(selected, Map.of(), step).toCompletableFuture().join());
            var openai = ProductModelOptionsContributor.published("openai", Map.of("maxOutputTokens", "2048", "reasoningEffort", "high"));
            assertEquals(Map.of("maxTokens", 2048, "reasoningEffort", "high"), openai.contribute(selected, Map.of(), step).toCompletableFuture().join());
            assertThrows(IllegalArgumentException.class, () -> openai.contribute(selected, Map.of("reasoningEffort", "low"), step));
            assertEquals(declared.modelId(), handle.model().id());
        }
    }

    private ManagedWorkspaceServiceConfiguration configuration() throws Exception {
        var helper = new ManagedWorkspaceServiceConfigurationTest(); helper.temporary = temporary;
        return new ManagedWorkspaceServiceConfiguration(helper.fixture().file());
    }

    private static ManagedWorkspaceReleaseSpec.Model model(String provider, String runtimeId, String selector,
            String endpoint, Map<String, String> options, long window) {
        return new ManagedWorkspaceReleaseSpec.Model(provider, runtimeId, selector, endpoint,
                "model-endpoint", "model-account", CREDENTIAL, options, window);
    }

    private static ManagedWorkspaceReleaseSpec spec(ManagedWorkspaceReleaseSpec.Model model) {
        return new ManagedWorkspaceReleaseSpec("2", "Read original files", new ScopeContext("source", "tenant", "coding"),
                "sha256:" + "a".repeat(64), model, 120_000, 30_000, false, false);
    }
}
