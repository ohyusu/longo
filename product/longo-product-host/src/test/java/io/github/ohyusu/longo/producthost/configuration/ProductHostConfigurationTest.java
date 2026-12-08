package io.github.ohyusu.longo.producthost.configuration;

import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import java.net.URI;

import io.github.ohyusu.longo.code.CodeVerificationGuidance;
import io.github.ohyusu.longo.producthost.provider.ProductModelFactory;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.deepseek.DeepSeekReasoningEffort;
import io.github.ohyusu.longo.producthost.context.ToolResultCompactionProjector;
import io.github.ohyusu.longo.producthost.context.RequestShapeProjector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.EnumSource;
import io.github.ohyusu.longo.appserver.task.ProductHostStartupDiagnostic;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductHostConfigurationTest {
    @TempDir
    Path workspace;

    @ParameterizedTest
    @EnumSource(ProductHostConfiguration.Provider.class)
    void missingProviderCredentialsNameOnlyTheRequiredSetting(ProductHostConfiguration.Provider provider) {
        var environment = Map.of("LONGO_PROVIDER", provider.id(), "LONGO_MODEL", "private-model-value");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isExactlyInstanceOf(ProductHostStartupDiagnostic.class)
            .hasMessage(provider.apiKeyEnvironment() + " is required");
    }

    @Test
    void admitsOnlyAnExplicitDesktopMissingCredentialState() {
        Map<String, String> environment = new HashMap<>(Map.of("LONGO_PROVIDER", "deepseek",
                "LONGO_MODEL", "deepseek-v4-flash", "LONGO_CREDENTIAL_STATE", "missing-v1",
                "LONGO_DESKTOP_LAUNCH", "1"));

        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(environment, workspace);

        assertThat(configuration.credentialConfigured()).isFalse();
        assertThat(configuration.toString()).contains("credentialConfigured=false");

        environment.remove("LONGO_DESKTOP_LAUNCH");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("restricted to Desktop");

        environment.put("LONGO_DESKTOP_LAUNCH", "1");
        environment.put("DEEPSEEK_API_KEY", "must-not-be-accepted");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("cannot include DEEPSEEK_API_KEY");
    }

    @Test
    void parsesAnExplicitRuntimeGenerationAndRejectsInvalidValues() {
        Map<String, String> environment = new HashMap<>(Map.of("LONGO_PROVIDER", "openai",
                "LONGO_MODEL", "gpt-product", "OPENAI_API_KEY", "secret",
                "LONGO_RUNTIME_GENERATION", "43"));

        assertThat(ProductHostConfiguration.fromEnvironment(environment, workspace).runtimeGeneration()).isEqualTo(43L);

        environment.put("LONGO_RUNTIME_GENERATION", "0");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must be positive");

        environment.put("LONGO_RUNTIME_GENERATION", "next");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("positive integer");
    }

    @Test
    void parsesBoundedOpenAiConfigurationWithoutRenderingTheSecret() throws Exception {
        Map<String, String> environment = new HashMap<>();
        environment.put("LONGO_PROVIDER", "openai");
        environment.put("LONGO_MODEL", "gpt-product");
        environment.put("OPENAI_API_KEY", "secret-product-key");
        environment.put("LONGO_BASE_URL", "https://models.example/v1");
        environment.put("LONGO_WORKSPACE", workspace.toString());
        environment.put("LONGO_MODEL_TIMEOUT_SECONDS", "90");
        environment.put("LONGO_COMMAND_TIMEOUT_SECONDS", "300");
        environment.put("LONGO_MAX_OUTPUT_TOKENS", "4096");

        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(environment, workspace);

        assertThat(configuration.provider()).isEqualTo(ProductHostConfiguration.Provider.OPENAI);
        assertThat(configuration.model()).isEqualTo("gpt-product");
        assertThat(configuration.apiKey()).isEqualTo("secret-product-key");
        assertThat(configuration.workspace()).isEqualTo(workspace.toRealPath());
        assertThat(configuration.sessionDirectory()).isAbsolute();
        assertThat(configuration.artifactDirectory()).isEmpty();
        assertThat(configuration.modelTimeout()).isEqualTo(Duration.ofSeconds(90));
        assertThat(configuration.commandTimeout()).isEqualTo(Duration.ofSeconds(300));
        assertThat(configuration.maxOutputTokens()).isEqualTo(4096);
        assertThat(configuration.reasoningEffort()).isEqualTo("medium");
        assertThat(configuration.toString()).contains("apiKey=<redacted>").doesNotContain("secret-product-key");

        environment.put("LONGO_OPENAI_REASONING_EFFORT", "xhigh");
        assertThat(ProductHostConfiguration.fromEnvironment(environment, workspace).reasoningEffort()).isEqualTo(
                "xhigh");
        environment.put("LONGO_OPENAI_REASONING_EFFORT", "minimal");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("OPENAI_REASONING_EFFORT");
        environment.put("LONGO_OPENAI_REASONING_EFFORT", "turbo");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("OPENAI_REASONING_EFFORT");
    }

    @Test
    void defaultsCompatibleReasoningOnlyForKnownGptModels() {
        Map<String, String> environment = new HashMap<>(Map.of("LONGO_PROVIDER", "openai-compatible",
                "LONGO_MODEL", "vendor-chat", "LONGO_BASE_URL", "https://gateway.example/v1",
                "OPENAI_COMPATIBLE_API_KEY", "secret"));

        assertThat(ProductHostConfiguration.fromEnvironment(environment, workspace).reasoningEffort()).isEmpty();

        environment.put("LONGO_MODEL", "gpt-5.6-sol");
        assertThat(ProductHostConfiguration.fromEnvironment(environment, workspace).reasoningEffort()).isEqualTo(
                "medium");

        environment.put("LONGO_MODEL", "vendor-reasoner");
        environment.put("LONGO_OPENAI_REASONING_EFFORT", "high");
        assertThat(ProductHostConfiguration.fromEnvironment(environment, workspace).reasoningEffort()).isEqualTo("high");
    }

    @Test
    void rejectsAStoredCompatibleSessionWhenItsEndpointIsNoLongerConfigured() throws Exception {
        Path project = Files.createDirectory(workspace.resolve("project"));
        Path sessions = workspace.resolve("compatible-sessions");
        ProductHostConfiguration original = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai-compatible", "LONGO_MODEL", "vendor-chat",
                "OPENAI_COMPATIBLE_API_KEY", "compatible-secret",
                "LONGO_BASE_URL", "https://gateway.example/v1",
                "LONGO_SESSION_DIRECTORY", sessions.toString()), project);
        var session = SessionId.of("compatible-session");
        new ProductSessionStore(
                sessions, project, original.modelProfile()).prepare(session);

        ProductHostConfiguration restarted = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-flash",
                "DEEPSEEK_API_KEY", "deepseek-secret", "OPENAI_COMPATIBLE_API_KEY", "compatible-secret",
                "LONGO_SESSION_DIRECTORY", sessions.toString()), project);
        ProductModelProfile retained = new ProductSessionStore(
                sessions, project, restarted.modelProfile()).prepareForRun(
                        session, CodeRunIntent.NORMAL);

        assertThat(retained).isEqualTo(original.modelProfile());
        assertThatThrownBy(() -> restarted.forModelProfile(retained))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("LONGO_BASE_URL is required for openai-compatible");
    }

    @Test
    void preservesTheExplicitCompatibleEndpointForTheBoundSession() {
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai-compatible", "LONGO_MODEL", "vendor-chat",
                "OPENAI_COMPATIBLE_API_KEY", "compatible-secret",
                "LONGO_BASE_URL", "https://gateway.example/v1"), workspace);
        ProductModelProfile profile = ProductModelProfile.parse(
                "openai-compatible", "vendor-other", "", 4_096, "FIXED");

        ProductHostConfiguration selected = configuration.forModelProfile(profile).forWorkspace(workspace);

        assertThat(selected.modelProfile()).isEqualTo(profile);
        assertThat(selected.baseUrl()).contains(URI.create("https://gateway.example/v1"));
        assertThat(selected.apiKey()).isEqualTo("compatible-secret");
    }

    @Test
    void doesNotReuseACompatibleEndpointForADifferentProvider() {
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai-compatible", "LONGO_MODEL", "vendor-chat",
                "OPENAI_COMPATIBLE_API_KEY", "compatible-secret", "OPENAI_API_KEY", "openai-secret",
                "LONGO_BASE_URL", "https://gateway.example/v1"), workspace);
        ProductModelProfile profile = ProductModelProfile.parse("openai", "gpt-product", "medium", 4_096, "FIXED");

        ProductHostConfiguration selected = configuration.forModelProfile(profile);

        assertThat(selected.modelProfile()).isEqualTo(profile);
        assertThat(selected.baseUrl()).isEmpty();
        assertThat(selected.apiKey()).isEqualTo("openai-secret");
    }

    @Test
    void resolvesExplicitOrXdgSessionStorageWithoutCreatingIt() {
        Path explicit = workspace.resolve("explicit-sessions");
        Map<String, String> environment = new HashMap<>(Map.of("LONGO_PROVIDER", "openai",
                "LONGO_MODEL", "gpt-product", "OPENAI_API_KEY", "secret",
                "LONGO_SESSION_DIRECTORY", explicit.toString()));

        ProductHostConfiguration configured = ProductHostConfiguration.fromEnvironment(environment, workspace);
        assertThat(configured.sessionDirectory()).isEqualTo(explicit);
        assertThat(explicit).doesNotExist();

        environment.remove("LONGO_SESSION_DIRECTORY");
        environment.put("XDG_STATE_HOME", workspace.resolve("state").toString());
        ProductHostConfiguration xdg = ProductHostConfiguration.fromEnvironment(environment, workspace);
        assertThat(xdg.sessionDirectory()).isEqualTo(workspace.resolve("state/longo/sessions"));

        environment.put("XDG_STATE_HOME", "relative-state");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("absolute");
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    void defaultsToLongoHomeStateWithoutCreatingIt() throws Exception {
        Path home = Files.createDirectory(workspace.resolve("home")).toRealPath();
        String previous = System.getProperty("user.home");
        try {
            System.setProperty("user.home", home.toString());
            Map<String, String> environment = Map.of(
                    "LONGO_PROVIDER", "openai", "LONGO_MODEL", "gpt-product", "OPENAI_API_KEY", "secret");
            ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(environment, workspace);
            assertThat(configuration.sessionDirectory()).isEqualTo(home.resolve(".longo/sessions"));
            assertThat(configuration.productStateFile()).isEqualTo(home.resolve(".longo/code/ui-v2.json"));
            assertThat(home.resolve(".longo")).doesNotExist();
        } finally {
            if (previous == null) {
                System.clearProperty("user.home");
            } else {
                System.setProperty("user.home", previous);
            }
        }
    }

    @Test
    void rejectsSessionStorageSymlinks() throws Exception {
        Path state = workspace.resolve("state");
        Path target = Files.createDirectory(workspace.resolve("link-target"));
        Path selectedParent = Files.createDirectories(state.resolve("longo"));
        Files.createSymbolicLink(selectedParent.resolve("sessions"), target);
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai", "LONGO_MODEL", "gpt-product", "OPENAI_API_KEY", "secret",
                "XDG_STATE_HOME", state.toString()), workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("must not be a symbolic link");
    }

    @Test
    void resolvesProductStateOutsideTheWorkspaceAndRejectsRelativePaths() {
        Path explicit = workspace.resolveSibling("compileflow-ui-state.json");
        Map<String, String> environment = new HashMap<>(Map.of("LONGO_PROVIDER", "openai",
                "LONGO_MODEL", "gpt-product", "OPENAI_API_KEY", "secret",
                "LONGO_PRODUCT_STATE_FILE", explicit.toString()));

        ProductHostConfiguration configured = ProductHostConfiguration.fromEnvironment(environment, workspace);
        assertThat(configured.productStateFile()).isEqualTo(explicit);
        assertThat(explicit).doesNotExist();

        environment.put("LONGO_PRODUCT_STATE_FILE", "ui.json");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("absolute");
    }

    @Test
    void acceptsOnlyAnExistingArtifactDirectoryOutsideTheWorkspace() throws Exception {
        Path project = Files.createDirectory(workspace.resolve("project"));
        Path artifacts = Files.createDirectory(workspace.resolve("artifacts"));
        Map<String, String> environment = new HashMap<>(Map.of("LONGO_PROVIDER", "openai",
                "LONGO_MODEL", "gpt-product", "OPENAI_API_KEY", "secret", "LONGO_WORKSPACE",
                project.toString(), "LONGO_ARTIFACT_DIRECTORY", artifacts.toString()));

        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(environment, project);

        assertThat(configuration.artifactDirectory()).contains(artifacts.toRealPath());

        Path inside = Files.createDirectory(project.resolve("artifacts"));
        environment.put("LONGO_ARTIFACT_DIRECTORY", inside.toString());
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, project))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("outside the workspace");

        environment.put("LONGO_ARTIFACT_DIRECTORY", workspace.resolve("missing").toString());
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, project))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("existing directory");
    }

    @Test
    void supportsAnthropicAndAllowsPlainHttpOnlyForLoopbackTests() {
        Map<String, String> environment = new HashMap<>();
        environment.put("LONGO_PROVIDER", "anthropic");
        environment.put("LONGO_MODEL", "claude-product");
        environment.put("ANTHROPIC_API_KEY", "anthropic-secret");
        environment.put("LONGO_BASE_URL", "http://127.0.0.1:8123/");

        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(environment, workspace);

        assertThat(configuration.provider()).isEqualTo(ProductHostConfiguration.Provider.ANTHROPIC);
        assertThat(configuration.baseUrl())
            .hasValueSatisfying(uri -> assertThat(uri.toString()).isEqualTo("http://127.0.0.1:8123/"));

        environment.put("LONGO_BASE_URL", "http://models.example/v1");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("HTTPS");
    }

    @Test
    void parsesDeepSeekAsAnIndependentProviderWithItsOwnCredential() {
        Map<String, String> environment = new HashMap<>(Map.of("LONGO_PROVIDER", "deepseek",
                "LONGO_MODEL", "deepseek-v4-pro", "DEEPSEEK_API_KEY", "deepseek-secret"));

        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(environment, workspace);

        assertThat(configuration.provider()).isEqualTo(ProductHostConfiguration.Provider.DEEPSEEK);
        assertThat(configuration.model()).isEqualTo("deepseek-v4-pro");
        assertThat(configuration.apiKey()).isEqualTo("deepseek-secret");
        assertThat(configuration.baseUrl()).isEmpty();
        assertThat(configuration.modelTimeout()).isEqualTo(Duration.ofSeconds(600));
        assertThat(configuration.maxOutputTokens()).isEqualTo(384_000);
        assertThat(configuration.automaticDeepSeekOutputBudget()).isTrue();
        assertThat(configuration.deepSeekEffort()).contains(DeepSeekReasoningEffort.AUTO);
        assertThat(configuration.experiments().contextProjection()).isEqualTo(
                ToolResultCompactionProjector.Mode.CAPACITY);
        assertThat(configuration.experiments().requestShape()).isEqualTo(RequestShapeProjector.Mode.CANONICAL);
        assertThat(configuration.experiments().readBatch()).isEqualTo(ReadBatchMode.SERIAL);
        assertThat(configuration.toString())
            .contains("provider=deepseek")
            .contains("reasoningEffort=auto")
            .contains("readBatch=serial-v1")
            .doesNotContain("deepseek-secret");

        environment.put("LONGO_MODEL", "deepseek-v4-flash");
        assertThat(ProductHostConfiguration.fromEnvironment(environment, workspace).model()).isEqualTo(
                "deepseek-v4-flash");

        environment.remove("DEEPSEEK_API_KEY");
        environment.put("OPENAI_API_KEY", "must-not-be-used-as-a-fallback");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("DEEPSEEK_API_KEY");
    }

    @ParameterizedTest
    @ValueSource(ints = {1_024, 8_192, 16_384, 384_000})
    void retainsFixedSessionBudgetWhenTheProcessDefaultIsProviderManaged(int limit) {
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_"
                        + "PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-flash", "DEEPSEEK_API_KEY",
                        "deepseek-secret"), workspace);
        ProductModelProfile session = ProductModelProfile.parse("deepseek", "deepseek-v4-flash", "high", limit, "FIXED");

        ProductHostConfiguration effective = configuration.forModelProfile(session);

        assertThat(effective.modelProfile()).isEqualTo(session);
        assertThat(effective.maxOutputTokens()).isEqualTo(limit);
        assertThat(effective.automaticDeepSeekOutputBudget()).isFalse();
        assertThat(effective.deepSeekEffort()).contains(DeepSeekReasoningEffort.HIGH);
    }

    @Test
    void retainsProviderManagedSessionBudgetWhenTheProcessDefaultIsFixed() {
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-flash",
                "DEEPSEEK_API_KEY", "fixture-secret", "LONGO_MAX_OUTPUT_TOKENS", "8192"), workspace);
        ProductModelProfile session = ProductModelProfile.parse("deepseek", "deepseek-flash", "high", 384_000,
                "PROVIDER_MANAGED");

        ProductHostConfiguration effective = configuration.forModelProfile(session).forWorkspace(workspace);

        assertThat(effective.modelProfile()).isEqualTo(session);
        assertThat(effective.automaticDeepSeekOutputBudget()).isTrue();
    }

    @Test
    void rejectsProviderManagedModeAtUnsupportedProviderAndEndpointBoundaries() {
        ProductHostConfiguration openAi = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "openai", "LONGO_MODEL", "gpt-product",
                "OPENAI_API_KEY", "fixture-secret"), workspace);
        ProductModelProfile unsupported = ProductModelProfile.parse("openai", "gpt-product", "medium", 8_192,
                "PROVIDER_MANAGED");
        assertThatThrownBy(() -> openAi.forModelProfile(unsupported))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Provider-managed output budget requires the official DeepSeek endpoint");

        ProductHostConfiguration gateway = ProductHostConfiguration.fromEnvironment(Map.of(
                "LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "private-model",
                "DEEPSEEK_API_KEY", "fixture-secret", "LONGO_BASE_URL", "https://models.example.test/v1"), workspace);
        ProductModelProfile managed = ProductModelProfile.parse("deepseek", "private-model", "high", 384_000,
                "PROVIDER_MANAGED");
        assertThatThrownBy(() -> gateway.forModelProfile(managed))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Provider-managed output budget requires the official DeepSeek endpoint");
    }

    @Test
    void parsesZhipuAsAnIndependentProviderWithItsOwnCredential() {
        Map<String, String> environment = new HashMap<>(Map.of("LONGO_PROVIDER", "zhipu",
                "LONGO_MODEL", "glm-5.2", "ZHIPU_API_KEY", "zhipu-secret"));

        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(environment, workspace);

        assertThat(configuration.provider()).isEqualTo(ProductHostConfiguration.Provider.ZHIPU);
        assertThat(configuration.model()).isEqualTo("glm-5.2");
        assertThat(configuration.apiKey()).isEqualTo("zhipu-secret");
        assertThat(configuration.toString()).contains("provider=zhipu").doesNotContain("zhipu-secret");

        environment.remove("ZHIPU_API_KEY");
        environment.put("OPENAI_API_KEY", "must-not-be-used-as-a-fallback");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("ZHIPU_API_KEY");
    }

    @Test
    void rejectsRetiredContextProjectionAndKeepsBudgetAwareArmExplicit() {
        Map<String, String> deepSeek = new HashMap<>(Map.of("LONGO_PROVIDER", "deepseek",
                "LONGO_MODEL", "deepseek-v4-flash", "DEEPSEEK_API_KEY", "secret",
                "LONGO_CONTEXT_PROJECTION", "stable-tool-results-v1"));

        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(deepSeek, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("capacity-v1 or budget-aware-v1");

        deepSeek.put("LONGO_CONTEXT_PROJECTION", "budget-aware-v1");
        assertThat(ProductHostConfiguration.fromEnvironment(deepSeek, workspace).experiments().contextProjection())
            .isEqualTo(ToolResultCompactionProjector.Mode.BUDGET_AWARE);

        deepSeek.put("LONGO_CONTEXT_PROJECTION", "unknown");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(deepSeek, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("budget-aware-v1");
    }

    @Test
    void keepsStableTaskPrefixBehindAnIndependentProductExperimentArm() {
        Map<String, String> environment = new HashMap<>(Map.of("LONGO_PROVIDER", "deepseek",
                "LONGO_MODEL", "deepseek-v4-flash", "DEEPSEEK_API_KEY", "secret",
                "LONGO_REQUEST_SHAPE", "stable-task-prefix-v1"));

        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(environment, workspace);

        assertThat(configuration.experiments().requestShape()).isEqualTo(RequestShapeProjector.Mode.STABLE_TASK_PREFIX);
        assertThat(configuration.toString()).contains("requestShape=stable-task-prefix-v1");

        environment.put("LONGO_REQUEST_SHAPE", "unknown");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("canonical-v1 or stable-task-prefix-v1");
    }

    @Test
    void keepsReadBatchSchedulingBehindAnIndependentProductExperimentArm() {
        Map<String, String> environment = new HashMap<>(Map.of("LONGO_PROVIDER", "deepseek",
                "LONGO_MODEL", "deepseek-v4-flash", "DEEPSEEK_API_KEY", "secret",
                "LONGO_READ_BATCH", "serial-v1"));

        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(environment, workspace);

        assertThat(configuration.experiments().readBatch()).isEqualTo(ReadBatchMode.SERIAL);
        assertThat(configuration.experiments().readBatch().maxToolConcurrency()).isEqualTo(1);
        assertThat(configuration.experiments().readBatch().parallelReadOnlyTools()).isEmpty();
        assertThat(configuration.toString()).contains("readBatch=serial-v1");

        environment.put("LONGO_READ_BATCH", "parallel-read-batch-v1");
        ReadBatchMode parallel =
                ProductHostConfiguration.fromEnvironment(environment, workspace).experiments().readBatch();
        assertThat(parallel).isEqualTo(ReadBatchMode.PARALLEL);
        assertThat(parallel.maxToolConcurrency()).isEqualTo(4);
        assertThat(parallel.parallelReadOnlyTools())
            .containsExactlyInAnyOrder("read_file", "read_files", "list_files", "search_files");

        environment.put("LONGO_READ_BATCH", "unknown");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("serial-v1 or parallel-read-batch-v1");
    }

    @Test
    void keepsProductScopeVerificationGuidanceAsTheDefaultAndFreezesTheBaselineArm() {
        Map<String, String> environment = new HashMap<>(Map.of("LONGO_PROVIDER", "deepseek",
                "LONGO_MODEL", "deepseek-v4-flash", "DEEPSEEK_API_KEY", "secret"));

        ProductHostConfiguration candidate = ProductHostConfiguration.fromEnvironment(environment, workspace);

        assertThat(candidate.experiments().verificationGuidance()).isEqualTo(CodeVerificationGuidance.PRODUCT_SCOPE);
        assertThat(candidate.toString()).contains("verificationGuidance=product-scope-v2");

        environment.put("LONGO_VERIFICATION_GUIDANCE", "accepted-evidence-v1");
        assertThat(ProductHostConfiguration
            .fromEnvironment(environment, workspace)
            .experiments()
            .verificationGuidance())
            .isEqualTo(CodeVerificationGuidance.ACCEPTED_EVIDENCE);

        environment.put("LONGO_VERIFICATION_GUIDANCE", "evidence-convergence-v3");
        assertThat(ProductHostConfiguration
            .fromEnvironment(environment, workspace)
            .experiments()
            .verificationGuidance())
            .isEqualTo(CodeVerificationGuidance.EVIDENCE_CONVERGENCE);

        environment.put("LONGO_VERIFICATION_GUIDANCE", "evidence-convergence-v4");
        assertThat(ProductHostConfiguration
            .fromEnvironment(environment, workspace)
            .experiments()
            .verificationGuidance())
            .isEqualTo(CodeVerificationGuidance.EVIDENCE_CONVERGENCE_STRICT);

        environment.put("LONGO_VERIFICATION_GUIDANCE", "unknown");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("evidence-convergence-v3, or evidence-convergence-v4");
    }

    @Test
    void keepsModelVisibleCompletionProtocolOutOfProductConfiguration() {
        Map<String, String> environment = new HashMap<>(Map.of("LONGO_PROVIDER", "deepseek",
                "LONGO_MODEL", "deepseek-v4-flash", "DEEPSEEK_API_KEY", "secret"));

        assertThat(ProductHostConfiguration.fromEnvironment(environment, workspace).toString())
            .doesNotContain("completion=", "explicit-submit-v1");
    }

    @Test
    void admitsOnlyProviderPacksDeclaredByTheTrustedProductLauncher() {
        Map<String, String> environment = new HashMap<>(Map.of("LONGO_AVAILABLE_PROVIDERS", "deepseek",
                "LONGO_PROVIDER", "deepseek", "LONGO_MODEL", "deepseek-v4-pro",
                "DEEPSEEK_API_KEY", "secret"));
        assertThat(ProductHostConfiguration.fromEnvironment(environment, workspace).provider())
            .isEqualTo(ProductHostConfiguration.Provider.DEEPSEEK);

        environment.put("LONGO_PROVIDER", "openai");
        environment.put("OPENAI_API_KEY", "must-not-be-read");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Provider pack is not installed: openai")
            .hasCauseInstanceOf(ProductHostStartupDiagnostic.class);

        environment.put("LONGO_AVAILABLE_PROVIDERS", "deepseek,deepseek");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("duplicate");
    }

    @Test
    void boundsDeepSeekReasoningAndRejectsProviderSpecificLeakage() {
        Map<String, String> deepSeek = new HashMap<>(Map.of("LONGO_PROVIDER", "deepseek",
                "LONGO_MODEL", "deepseek-v4-pro", "DEEPSEEK_API_KEY", "secret",
                "LONGO_DEEPSEEK_REASONING_EFFORT", "high", "LONGO_MAX_OUTPUT_TOKENS", "384000"));

        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(deepSeek, workspace);
        assertThat(configuration.deepSeekEffort()).contains(DeepSeekReasoningEffort.HIGH);
        assertThat(configuration.automaticDeepSeekOutputBudget()).isFalse();

        deepSeek.put("LONGO_MAX_OUTPUT_TOKENS", "384001");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(deepSeek, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("384000");

        deepSeek.put("LONGO_MAX_OUTPUT_TOKENS", "384000");
        deepSeek.put("LONGO_DEEPSEEK_REASONING_EFFORT", "auto");
        assertThat(ProductHostConfiguration.fromEnvironment(deepSeek, workspace).deepSeekEffort())
            .contains(DeepSeekReasoningEffort.AUTO);
        deepSeek.put("LONGO_DEEPSEEK_REASONING_EFFORT", "low");
        assertThat(ProductHostConfiguration.fromEnvironment(deepSeek, workspace).deepSeekEffort())
            .contains(DeepSeekReasoningEffort.LOW);
        deepSeek.put("LONGO_DEEPSEEK_REASONING_EFFORT", "off");
        assertThat(ProductHostConfiguration.fromEnvironment(deepSeek, workspace).deepSeekEffort())
            .contains(DeepSeekReasoningEffort.OFF);
        deepSeek.put("LONGO_DEEPSEEK_REASONING_EFFORT", "medium");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(deepSeek, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("auto, off, low, high or max");

        Map<String, String> openAi = new HashMap<>(Map.of("LONGO_PROVIDER", "openai",
                "LONGO_MODEL", "gpt-product", "OPENAI_API_KEY", "secret",
                "LONGO_DEEPSEEK_REASONING_EFFORT", "max"));
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(openAi, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("requires the deepseek provider");
    }

    @Test
    void failsClosedForMissingCredentialsAndUnboundedValues() {
        Map<String, String> environment =
                new HashMap<>(Map.of("LONGO_PROVIDER", "openai", "LONGO_MODEL", "gpt-product"));
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("OPENAI_API_KEY");

        environment.put("OPENAI_API_KEY", "secret");
        environment.put("LONGO_MODEL_TIMEOUT_SECONDS", "601");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("LONGO_MODEL_TIMEOUT_SECONDS");
    }

    @Test
    void keepsOptionalProviderPacksOutOfTheNativeDeepSeekHost() {
        Map<String, String> openAi = new HashMap<>(Map.of("LONGO_PROVIDER", "openai",
                "LONGO_MODEL", "gpt-product", "OPENAI_API_KEY", "secret"));
        Map<String, String> deepSeek = new HashMap<>(Map.of("LONGO_PROVIDER", "deepseek",
                "LONGO_MODEL", "deepseek-v4-pro", "DEEPSEEK_API_KEY", "secret"));

        assertThatThrownBy(() -> ProductModelFactory.create(ProductHostConfiguration.fromEnvironment(openAi, workspace)))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Provider pack is not installed: openai")
            .hasCauseInstanceOf(ProductHostStartupDiagnostic.class);
        try (ProductModelHandle deepSeekModel =
                ProductModelFactory.create(ProductHostConfiguration.fromEnvironment(deepSeek, workspace))) {
            assertThat(deepSeekModel.model().id()).isEqualTo("deepseek:deepseek-v4-pro:thinking-auto");
        }
    }

    @Test
    void requiresAnExplicitCompleteContainerCommandBoundary() {
        Map<String, String> environment = new HashMap<>(Map.of("LONGO_PROVIDER", "openai",
                "LONGO_MODEL", "gpt-product", "OPENAI_API_KEY", "secret",
                "LONGO_COMMAND_CONTAINER_RUNTIME", workspace.resolve("podman").toString()));

        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("RUNTIME, IMAGE and PLATFORM together");

        environment.put("LONGO_COMMAND_CONTAINER_IMAGE",
                "registry.example/java-evaluator@sha256:" + "a".repeat(64));
        environment.put("LONGO_COMMAND_CONTAINER_PLATFORM", "linux/amd64");
        environment.put("LONGO_COMMAND_CONTAINER_WORKSPACE_PATH", "/testbed");
        ProductHostConfiguration configuration = ProductHostConfiguration.fromEnvironment(environment, workspace);

        assertThat(configuration.commandContainer()).hasValueSatisfying(container -> {
            assertThat(container.runtime()).isEqualTo(workspace.resolve("podman"));
            assertThat(container.platform()).isEqualTo("linux/amd64");
            assertThat(container.workspacePath()).isEqualTo("/testbed");
            assertThat(container.image()).endsWith("@sha256:" + "a".repeat(64));
        });
        assertThat(configuration.toString())
            .contains("commandBoundary=oci-container[linux/amd64]")
            .doesNotContain("registry.example");

        assertThat(configuration.commandContainer().orElseThrow().resources().pids()).isEqualTo(1024);
        environment.put("LONGO_COMMAND_CONTAINER_CPUS", "2");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("CPUS, MEMORY and PIDS together");
        environment.put("LONGO_COMMAND_CONTAINER_MEMORY", "2g");
        environment.put("LONGO_COMMAND_CONTAINER_PIDS", "256");
        var resources = ProductHostConfiguration
            .fromEnvironment(environment, workspace)
            .commandContainer()
            .orElseThrow()
            .resources();
        assertThat(resources.cpus()).isEqualTo("2");
        assertThat(resources.memory()).isEqualTo("2g");
        assertThat(resources.pids()).isEqualTo(256);

        environment.put("LONGO_COMMAND_CONTAINER_WORKSPACE_PATH", "/etc");
        assertThatThrownBy(() -> ProductHostConfiguration.fromEnvironment(environment, workspace))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("/workspace or /testbed");
    }
}
