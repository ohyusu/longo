package io.github.ohyusu.longo.producthost.configuration;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import io.github.ohyusu.longo.code.execution.OciResourceLimits;
import io.github.ohyusu.longo.code.execution.CommandRunner;
import io.github.ohyusu.longo.appserver.task.CodeApprovalPolicy;
import io.github.ohyusu.longo.appserver.task.CodeCollaborationMode;
import io.github.ohyusu.longo.appserver.task.ProductHostStartupDiagnostic;
import io.github.ohyusu.longo.deepseek.DeepSeekReasoningEffort;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile.OutputBudgetMode;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Strict environment-only configuration whose diagnostic form redacts credentials.
 */
public final class ProductHostConfiguration {
    private static final int MAX_SECRET_CHARACTERS = 16_384;
    private static final int MAX_MODEL_CHARACTERS = 256;
    private static final int DEFAULT_MODEL_TIMEOUT_SECONDS = 120;
    private static final int DEFAULT_DEEPSEEK_MODEL_TIMEOUT_SECONDS = 600;
    private static final int DEFAULT_COMMAND_TIMEOUT_SECONDS = 600;
    private static final int DEFAULT_MAX_OUTPUT_TOKENS = 8_192;
    private static final int DEFAULT_DEEPSEEK_MAX_OUTPUT_TOKENS = 384_000;
    private static final int DEFAULT_COMPATIBLE_DEEPSEEK_MAX_OUTPUT_TOKENS = 256_000;
    private static final DeepSeekReasoningEffort DEFAULT_DEEPSEEK_REASONING_EFFORT = DeepSeekReasoningEffort.AUTO;
    private static final String DEFAULT_OPENAI_REASONING_EFFORT = "medium";
    private static final String UNCONFIGURED_DESKTOP_CREDENTIAL = "desktop-credential-not-configured";

    public enum Provider {
        OPENAI("openai", "OPENAI_API_KEY"),
        OPENAI_COMPATIBLE("openai-compatible", "OPENAI_COMPATIBLE_API_KEY"),
        ZHIPU("zhipu", "ZHIPU_API_KEY"),
        DEEPSEEK("deepseek", "DEEPSEEK_API_KEY"),
        ANTHROPIC("anthropic", "ANTHROPIC_API_KEY");
        private final String id;
        private final String apiKeyEnvironment;

        Provider(String id, String apiKeyEnvironment) {
            this.id = id;
            this.apiKeyEnvironment = apiKeyEnvironment;
        }

        public String id() {
            return id;
        }

        public String apiKeyEnvironment() {
            return apiKeyEnvironment;
        }
    }

    private final Provider provider;
    private final String model;
    private final String apiKey;
    private final boolean credentialConfigured;
    private final Map<Provider, String> providerCredentials;
    private final Optional<URI> baseUrl;
    private final Path workspace;
    private final Path sessionDirectory;
    private final Path productStateFile;
    private final Optional<Path> artifactDirectory;
    private final Duration modelTimeout;
    private final Duration commandTimeout;
    private final int maxOutputTokens;
    private final OutputBudgetMode outputBudgetMode;
    private final long runtimeGeneration;
    private final Optional<DeepSeekReasoningEffort> deepSeekEffort;
    private final String reasoningEffort;
    private final ProductExperimentConfiguration experiments;
    private final Optional<CommandContainer> commandContainer;

    private ProductHostConfiguration(Provider provider, String model, String apiKey, boolean credentialConfigured,
            Map<Provider, String> providerCredentials, Optional<URI> baseUrl, Path workspace, Path sessionDirectory,
            Path productStateFile, Optional<Path> artifactDirectory, Duration modelTimeout, Duration commandTimeout,
            int maxOutputTokens, OutputBudgetMode outputBudgetMode, long runtimeGeneration,
            Optional<DeepSeekReasoningEffort> deepSeekEffort, String reasoningEffort,
            ProductExperimentConfiguration experiments, Optional<CommandContainer> commandContainer) {
        this.provider = Objects.requireNonNull(provider, "provider");
        this.model = requireText(model, "LONGO_MODEL", MAX_MODEL_CHARACTERS);
        this.apiKey = requireText(apiKey, provider.apiKeyEnvironment(), MAX_SECRET_CHARACTERS);
        this.credentialConfigured = credentialConfigured;
        EnumMap<Provider, String> credentials = new EnumMap<>(Provider.class);
        Objects
            .requireNonNull(providerCredentials, "providerCredentials")
            .forEach((candidate, credential) -> credentials.put(Objects.requireNonNull(candidate, "credential provider"),
                    requireText(credential, candidate.apiKeyEnvironment(), MAX_SECRET_CHARACTERS)));
        if (credentialConfigured && !credentials.containsKey(provider)) {
            throw new IllegalArgumentException("Selected Provider credential is absent from the credential registry");
        }
        this.providerCredentials = Map.copyOf(credentials);
        this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl");
        if (provider == Provider.OPENAI_COMPATIBLE && baseUrl.isEmpty()) {
            throw new IllegalArgumentException("LONGO_BASE_URL is required for openai-compatible");
        }
        this.workspace = Objects.requireNonNull(workspace, "workspace");
        this.sessionDirectory = Objects.requireNonNull(sessionDirectory, "sessionDirectory");
        this.productStateFile = Objects.requireNonNull(productStateFile, "productStateFile");
        this.artifactDirectory = Objects.requireNonNull(artifactDirectory, "artifactDirectory");
        this.modelTimeout = boundedDuration(modelTimeout, "modelTimeout");
        this.commandTimeout = boundedDuration(commandTimeout, "commandTimeout");
        this.maxOutputTokens = boundedInteger(maxOutputTokens, 1, 1_000_000, "maxOutputTokens");
        this.outputBudgetMode = Objects.requireNonNull(outputBudgetMode, "outputBudgetMode");
        if (outputBudgetMode == OutputBudgetMode.PROVIDER_MANAGED
                && (provider != Provider.DEEPSEEK
                || baseUrl.filter(uri -> !officialDeepSeekEndpoint(uri)).isPresent())) {
            throw new IllegalArgumentException("Provider-managed output budget requires the official DeepSeek endpoint");
        }
        if (runtimeGeneration < 1L) {
            throw new IllegalArgumentException("runtimeGeneration must be positive");
        }
        this.runtimeGeneration = runtimeGeneration;
        this.deepSeekEffort = Objects.requireNonNull(deepSeekEffort, "deepSeekEffort");
        this.reasoningEffort = providerReasoningEffort(provider, reasoningEffort, this.deepSeekEffort);
        this.experiments = Objects.requireNonNull(experiments, "experiments");
        this.commandContainer = Objects.requireNonNull(commandContainer, "commandContainer");
    }

    public static ProductHostConfiguration fromSystemEnvironment() {
        return fromEnvironment(System.getenv(), Path.of(""));
    }

    public static ProductHostConfiguration fromEnvironment(Map<String, String> environment, Path defaultWorkspace) {
        Objects.requireNonNull(environment, "environment");
        Provider provider = provider(required(environment, "LONGO_PROVIDER"));
        requireAvailableProvider(environment, provider);
        String model = required(environment, "LONGO_MODEL");
        boolean credentialConfigured = credentialConfigured(environment, provider);
        EnumMap<Provider, String> providerCredentials = new EnumMap<>(Provider.class);
        for (Provider candidate : Provider.values()) {
            optional(environment, candidate.apiKeyEnvironment())
                .ifPresent(value -> providerCredentials.put(candidate,
                        requireText(value, candidate.apiKeyEnvironment(), MAX_SECRET_CHARACTERS)));
        }
        String apiKey =
                credentialConfigured
                ? required(environment, provider.apiKeyEnvironment())
                : UNCONFIGURED_DESKTOP_CREDENTIAL;
        Optional<URI> baseUrl =
                optional(environment, "LONGO_BASE_URL").map(ProductHostConfiguration::baseUrl);
        Path workspace = optional(environment, "LONGO_WORKSPACE")
            .map(Path::of)
            .orElse(defaultWorkspace)
            .toAbsolutePath()
            .normalize();
        if (!Files.isDirectory(workspace)) {
            throw new IllegalArgumentException("LONGO_WORKSPACE must be an existing directory");
        }
        try {
            workspace = workspace.toRealPath();
        } catch (IOException failure) {
            throw new IllegalArgumentException("LONGO_WORKSPACE cannot be resolved", failure);
        }
        Optional<Path> artifactDirectory = optional(environment, "LONGO_ARTIFACT_DIRECTORY")
            .map(Path::of)
            .map(Path::toAbsolutePath)
            .map(Path::normalize);
        if (artifactDirectory.isPresent()) {
            Path configured = artifactDirectory.orElseThrow();
            if (!Files.isDirectory(configured)) {
                throw new IllegalArgumentException("LONGO_ARTIFACT_DIRECTORY must be an existing directory");
            }
            try {
                configured = configured.toRealPath();
            } catch (IOException failure) {
                throw new IllegalArgumentException("LONGO_ARTIFACT_DIRECTORY cannot be resolved", failure);
            }
            if (configured.startsWith(workspace)) {
                throw new IllegalArgumentException(
                        "LONGO_ARTIFACT_DIRECTORY must remain outside the workspace");
            }
            artifactDirectory = Optional.of(configured);
        }
        Path sessionDirectory = sessionDirectory(environment);
        Path productStateFile = productStateFile(environment);
        int modelTimeout = integer(environment, "LONGO_MODEL_TIMEOUT_SECONDS",
                provider == Provider.DEEPSEEK ? DEFAULT_DEEPSEEK_MODEL_TIMEOUT_SECONDS : DEFAULT_MODEL_TIMEOUT_SECONDS,
                1, 600);
        int commandTimeout =
                integer(environment, "LONGO_COMMAND_TIMEOUT_SECONDS", DEFAULT_COMMAND_TIMEOUT_SECONDS, 1,
                        3_600);
        boolean maxOutputTokensConfigured = optional(environment, "LONGO_MAX_OUTPUT_TOKENS").isPresent();
        int deepSeekDefaultOutputTokens = baseUrl.isEmpty()
                || baseUrl.filter(ProductHostConfiguration::officialDeepSeekEndpoint).isPresent()
                ? DEFAULT_DEEPSEEK_MAX_OUTPUT_TOKENS
                : DEFAULT_COMPATIBLE_DEEPSEEK_MAX_OUTPUT_TOKENS;
        int maxOutputTokens = integer(environment, "LONGO_MAX_OUTPUT_TOKENS",
                provider == Provider.DEEPSEEK ? deepSeekDefaultOutputTokens : DEFAULT_MAX_OUTPUT_TOKENS, 1, 1_000_000);
        OutputBudgetMode outputBudgetMode = provider == Provider.DEEPSEEK && !maxOutputTokensConfigured
                && (baseUrl.isEmpty() || baseUrl.filter(ProductHostConfiguration::officialDeepSeekEndpoint).isPresent())
                ? OutputBudgetMode.PROVIDER_MANAGED : OutputBudgetMode.FIXED;
        long runtimeGeneration = runtimeGeneration(environment);
        if (provider == Provider.DEEPSEEK && maxOutputTokens > 384_000) {
            throw new IllegalArgumentException("DeepSeek max output tokens must not exceed 384000");
        }
        Optional<String> configuredEffort = optional(environment, "LONGO_DEEPSEEK_REASONING_EFFORT");
        Optional<DeepSeekReasoningEffort> deepSeekEffort;
        String reasoningEffort;
        if (provider == Provider.DEEPSEEK) {
            deepSeekEffort = Optional.of(configuredEffort
                .map(ProductHostConfiguration::deepSeekEffort)
                .orElse(DEFAULT_DEEPSEEK_REASONING_EFFORT));
            reasoningEffort = deepSeekEffort.orElseThrow().configurationValue();
        } else {
            if (configuredEffort.isPresent()) {
                throw new IllegalArgumentException(
                        "LONGO_DEEPSEEK_REASONING_EFFORT requires the deepseek provider");
            }
            deepSeekEffort = Optional.empty();
            reasoningEffort = provider == Provider.OPENAI
                    ? optional(environment, "LONGO_OPENAI_REASONING_EFFORT")
                .map(ProductHostConfiguration::openAiReasoningEffort)
                .orElse(DEFAULT_OPENAI_REASONING_EFFORT)
                    : provider == Provider.OPENAI_COMPATIBLE
                    ? optional(environment, "LONGO_OPENAI_REASONING_EFFORT")
                .map(ProductHostConfiguration::openAiReasoningEffort)
                .orElseGet(() -> defaultCompatibleReasoningEffort(model))
                    : "";
        }
        ProductExperimentConfiguration experiments = ProductExperimentConfiguration.fromEnvironment(environment);
        Optional<CommandContainer> commandContainer = commandContainer(environment);
        return new ProductHostConfiguration(provider, model, apiKey, credentialConfigured, providerCredentials, baseUrl,
                workspace, sessionDirectory, productStateFile, artifactDirectory, Duration.ofSeconds(modelTimeout),
                Duration.ofSeconds(commandTimeout), maxOutputTokens, outputBudgetMode, runtimeGeneration,
                deepSeekEffort, reasoningEffort, experiments, commandContainer);
    }

    public Provider provider() {
        return provider;
    }

    public String model() {
        return model;
    }

    public String apiKey() {
        return apiKey;
    }

    public boolean credentialConfigured() {
        return credentialConfigured;
    }

    /**
     * Providers whose credentials are already present inside this trusted local Host.
     */
    public Set<Provider> configuredProviders() {
        return providerCredentials.keySet();
    }

    public Optional<URI> baseUrl() {
        return baseUrl;
    }

    public Path workspace() {
        return workspace;
    }

    public Path sessionDirectory() {
        return sessionDirectory;
    }

    public Path productStateFile() {
        return productStateFile;
    }

    public Optional<Path> artifactDirectory() {
        return artifactDirectory;
    }

    public Duration modelTimeout() {
        return modelTimeout;
    }

    public Duration commandTimeout() {
        return commandTimeout;
    }

    public int maxOutputTokens() {
        return maxOutputTokens;
    }

    public boolean automaticDeepSeekOutputBudget() {
        return outputBudgetMode == OutputBudgetMode.PROVIDER_MANAGED;
    }

    public OutputBudgetMode outputBudgetMode() {
        return outputBudgetMode;
    }

    public long runtimeGeneration() {
        return runtimeGeneration;
    }

    public Optional<DeepSeekReasoningEffort> deepSeekEffort() {
        return deepSeekEffort;
    }

    /**
     * Returns the exact Product reasoning value applied to Provider requests.
     */
    public String reasoningEffort() {
        return reasoningEffort;
    }

    public ProductExperimentConfiguration experiments() {
        return experiments;
    }

    public Optional<CommandContainer> commandContainer() {
        return commandContainer;
    }

    /**
     * Requires the configured or policy-selected command launcher before a new task is recorded.
     * Read-only planning needs no local launcher; an explicitly configured OCI runner is always checked.
     *
     * @param approvalPolicy requested run approval policy
     * @param collaborationMode requested run collaboration mode
     * @throws IOException when the selected command mechanism is unavailable
     */
    public void requireCommandRuntime(CodeApprovalPolicy approvalPolicy, CodeCollaborationMode collaborationMode)
            throws IOException {
        Objects.requireNonNull(approvalPolicy, "approvalPolicy");
        Objects.requireNonNull(collaborationMode, "collaborationMode");
        if (commandContainer.isPresent()) {
            CommandRunner.requireOciRuntimeExecutable(commandContainer.orElseThrow().runtime());
        } else if (collaborationMode != CodeCollaborationMode.PLAN && approvalPolicy != CodeApprovalPolicy.FULL_ACCESS) {
            CommandRunner.requireLocalSandboxLauncher();
        }
    }

    public ProductModelProfile modelProfile() {
        return ProductModelProfile.from(this);
    }

    public ProductHostConfiguration forModelProfile(ProductModelProfile modelProfile) {
        Objects.requireNonNull(modelProfile, "modelProfile");
        Provider selectedProvider = modelProfile.provider();
        String selectedCredential = providerCredentials.get(selectedProvider);
        boolean selectedCredentialConfigured = selectedCredential != null;
        if (!selectedCredentialConfigured) {
            if (selectedProvider != provider) {
                throw new IllegalStateException(
                        "Session requires the " + modelProfile.providerId() + " provider, but its credential is not configured");
            }
            selectedCredential = UNCONFIGURED_DESKTOP_CREDENTIAL;
        }
        Optional<URI> selectedBaseUrl = selectedProvider == provider ? baseUrl : Optional.empty();
        return new ProductHostConfiguration(selectedProvider, modelProfile.model(), selectedCredential,
                selectedCredentialConfigured, providerCredentials, selectedBaseUrl, workspace, sessionDirectory,
                productStateFile, artifactDirectory, modelTimeout, commandTimeout, modelProfile.maxOutputTokens(),
                modelProfile.outputBudgetMode(), runtimeGeneration,
                selectedProvider == Provider.DEEPSEEK ? Optional.of(deepSeekEffort(modelProfile.reasoningEffort())) : Optional.empty(),
                modelProfile.reasoningEffort(), experiments, commandContainer);
    }

    /**
     * Derives one per-Run configuration for a Session-bound checkout while
     * retaining the process-owned Provider credentials and Product state.
     */
    public ProductHostConfiguration forWorkspace(Path executionWorkspace) {
        Path exact = Objects.requireNonNull(executionWorkspace, "executionWorkspace");
        try {
            exact = exact.toRealPath();
        } catch (IOException failure) {
            throw new IllegalArgumentException("Execution workspace cannot be resolved", failure);
        }
        return new ProductHostConfiguration(provider, model, apiKey, credentialConfigured, providerCredentials, baseUrl,
                exact, sessionDirectory, productStateFile, artifactDirectory, modelTimeout, commandTimeout,
                maxOutputTokens, outputBudgetMode, runtimeGeneration, deepSeekEffort, reasoningEffort,
                experiments, commandContainer);
    }

    public int defaultMaxOutputTokens(Provider selectedProvider) {
        Objects.requireNonNull(selectedProvider, "selectedProvider");
        return selectedProvider == provider
                ? maxOutputTokens
                : selectedProvider == Provider.DEEPSEEK ? DEFAULT_DEEPSEEK_MAX_OUTPUT_TOKENS : DEFAULT_MAX_OUTPUT_TOKENS;
    }

    public OutputBudgetMode defaultOutputBudgetMode(Provider selectedProvider) {
        Objects.requireNonNull(selectedProvider, "selectedProvider");
        return selectedProvider == provider ? outputBudgetMode
                : selectedProvider == Provider.DEEPSEEK ? OutputBudgetMode.PROVIDER_MANAGED : OutputBudgetMode.FIXED;
    }

    @Override
    public String toString() {
        return "ProductHostConfiguration[provider=" + provider.id() + ", model=" + model
                + ", apiKey=<redacted>, credentialConfigured=" + credentialConfigured + ", baseUrl=" + baseUrl
                + ", workspace=" + workspace + ", sessionStore=file" + ", modelTimeout=" + modelTimeout
                + ", commandTimeout=" + commandTimeout + ", maxOutputTokens=" + maxOutputTokens
                + ", outputBudgetMode=" + outputBudgetMode + ", runtimeGeneration="
                + runtimeGeneration + (reasoningEffort.isEmpty() ? "" : ", reasoningEffort=" + reasoningEffort)
                + ", experiments=" + experiments + ", commandBoundary="
                + commandContainer
                    .map(value -> "oci-container[" + value.platform() + "]")
                    .orElse("local-sandbox-by-default") + "]";
    }

    private static boolean credentialConfigured(Map<String, String> environment, Provider provider) {
        Optional<String> state = optional(environment, "LONGO_CREDENTIAL_STATE");
        if (state.isEmpty()) {
            required(environment, provider.apiKeyEnvironment());
            return true;
        }
        if (!"missing-v1".equals(state.orElseThrow())
                || !"1".equals(optional(environment, "LONGO_DESKTOP_LAUNCH").orElse(""))) {
            throw new IllegalArgumentException(
                    "LONGO_CREDENTIAL_STATE=missing-v1 is restricted to Desktop Product Host launch");
        }
        if (optional(environment, provider.apiKeyEnvironment()).isPresent()) {
            throw new IllegalArgumentException(
                    "A missing Desktop credential state cannot include " + provider.apiKeyEnvironment());
        }
        return false;
    }

    private static long runtimeGeneration(Map<String, String> environment) {
        Optional<String> configured = optional(environment, "LONGO_RUNTIME_GENERATION");
        if (configured.isEmpty()) {
            return 1L;
        }
        try {
            long value = Long.parseLong(configured.orElseThrow());
            if (value < 1L) {
                throw new IllegalArgumentException("LONGO_RUNTIME_GENERATION must be positive");
            }
            return value;
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("LONGO_RUNTIME_GENERATION must be a positive integer",
                    invalid);
        }
    }

    private static Path sessionDirectory(Map<String, String> environment) {
        Optional<String> configured = optional(environment, "LONGO_SESSION_DIRECTORY");
        Path candidate;
        if (configured.isPresent()) {
            candidate = path(configured.orElseThrow(), "LONGO_SESSION_DIRECTORY");
        } else {
            Optional<String> xdgState = optional(environment, "XDG_STATE_HOME");
            if (xdgState.isPresent()) {
                Path state = path(xdgState.orElseThrow(), "XDG_STATE_HOME");
                candidate = state.resolve("longo").resolve("sessions");
            } else {
                String userHome = System.getProperty("user.home");
                if (userHome == null || userHome.isBlank()) {
                    throw new IllegalArgumentException(
                            "LONGO_SESSION_DIRECTORY is required when user.home is unavailable");
                }
                Path home = path(userHome, "user.home");
                candidate = home.resolve(".longo").resolve("sessions");
            }
        }
        if (!candidate.isAbsolute()) {
            throw new IllegalArgumentException("Session storage directory must be absolute");
        }
        candidate = candidate.normalize();
        if (Files.isSymbolicLink(candidate)) {
            throw new IllegalArgumentException("Session storage directory must not be a symbolic link");
        }
        if (Files.exists(candidate)) {
            if (!Files.isDirectory(candidate)) {
                throw new IllegalArgumentException("Session storage path must be a directory");
            }
            try {
                return candidate.toRealPath();
            } catch (IOException failure) {
                throw new IllegalArgumentException("Session storage directory cannot be resolved", failure);
            }
        }
        return candidate;
    }

    private static Path productStateFile(Map<String, String> environment) {
        Optional<String> configured = optional(environment, "LONGO_PRODUCT_STATE_FILE");
        Path candidate;
        if (configured.isPresent()) {
            candidate = path(configured.orElseThrow(), "LONGO_PRODUCT_STATE_FILE");
        } else {
            String userHome = System.getProperty("user.home");
            if (userHome == null || userHome.isBlank()) {
                throw new IllegalArgumentException(
                        "LONGO_PRODUCT_STATE_FILE is required when user.home is unavailable");
            }
            candidate = path(userHome, "user.home").resolve(".longo").resolve("code").resolve("ui-v2.json");
        }
        if (!candidate.isAbsolute()) {
            throw new IllegalArgumentException("Product state file must be absolute");
        }
        candidate = candidate.normalize();
        if (Files.isSymbolicLink(candidate)) {
            throw new IllegalArgumentException("Product state file must not be a symbolic link");
        }
        return candidate;
    }

    private static Path path(String value, String name) {
        try {
            return Path.of(value);
        } catch (InvalidPathException invalid) {
            throw new IllegalArgumentException(name + " is invalid", invalid);
        }
    }

    private static Optional<CommandContainer> commandContainer(Map<String, String> environment) {
        Optional<String> runtime = optional(environment, "LONGO_COMMAND_CONTAINER_RUNTIME");
        Optional<String> image = optional(environment, "LONGO_COMMAND_CONTAINER_IMAGE");
        Optional<String> platform = optional(environment, "LONGO_COMMAND_CONTAINER_PLATFORM");
        Optional<String> workspacePath = optional(environment, "LONGO_COMMAND_CONTAINER_WORKSPACE_PATH");
        Optional<String> cpus = optional(environment, "LONGO_COMMAND_CONTAINER_CPUS");
        Optional<String> memory = optional(environment, "LONGO_COMMAND_CONTAINER_MEMORY");
        Optional<String> pids = optional(environment, "LONGO_COMMAND_CONTAINER_PIDS");
        int resourceFields = (cpus.isPresent() ? 1 : 0) + (memory.isPresent() ? 1 : 0) + (pids.isPresent() ? 1 : 0);
        if (resourceFields != 0 && resourceFields != 3) {
            throw new IllegalArgumentException("Container resources require CPUS, MEMORY and PIDS together");
        }
        OciResourceLimits resources = resourceFields == 0
                ? OciResourceLimits.defaults()
                : new OciResourceLimits(cpus.orElseThrow(), memory.orElseThrow(), Integer.parseInt(pids.orElseThrow()));
        int present = (runtime.isPresent() ? 1 : 0) + (image.isPresent() ? 1 : 0) + (platform.isPresent() ? 1 : 0);
        if (present == 0) {
            if (workspacePath.isPresent() || resourceFields != 0) {
                throw new IllegalArgumentException("Container workspace path requires RUNTIME, IMAGE and PLATFORM");
            }
            return Optional.empty();
        }
        if (present != 3) {
            throw new IllegalArgumentException(
                    "Container command boundary requires RUNTIME, IMAGE and PLATFORM together");
        }
        Path runtimePath;
        try {
            runtimePath = Path.of(runtime.orElseThrow());
        } catch (InvalidPathException invalid) {
            throw new IllegalArgumentException("LONGO_COMMAND_CONTAINER_RUNTIME is invalid", invalid);
        }
        if (!runtimePath.isAbsolute()) {
            throw new IllegalArgumentException("LONGO_COMMAND_CONTAINER_RUNTIME must be absolute");
        }
        return Optional.of(
                new CommandContainer(runtimePath, image.orElseThrow(), platform.orElseThrow(),
                        workspacePath.orElse("/workspace"), resources));
    }

    private static Provider provider(String value) {
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "openai" -> Provider.OPENAI;
            case "openai-compatible" -> Provider.OPENAI_COMPATIBLE;
            case "zhipu" -> Provider.ZHIPU;
            case "deepseek" -> Provider.DEEPSEEK;
            case "anthropic" -> Provider.ANTHROPIC;
            default -> throw new IllegalArgumentException(
                    "LONGO_PROVIDER must be openai, openai-compatible, zhipu, deepseek or anthropic");
        };
    }

    private static void requireAvailableProvider(Map<String, String> environment, Provider selected) {
        String configured = environment.get("LONGO_AVAILABLE_PROVIDERS");
        if (configured == null || configured.isBlank()) {
            return;
        }
        String[] values = configured.split(",", -1);
        Set<String> available = new HashSet<>();
        if (values.length == 0 || values.length > Provider.values().length) {
            throw new IllegalArgumentException("LONGO_AVAILABLE_PROVIDERS is invalid");
        }
        for (String value : values) {
            Provider provider = provider(value);
            if (!available.add(provider.id())) {
                throw new IllegalArgumentException("LONGO_AVAILABLE_PROVIDERS contains a duplicate");
            }
        }
        if (!available.contains(selected.id())) {
            var diagnostic = ProductHostStartupDiagnostic.missingProviderPack(selected.id());
            throw new IllegalArgumentException(diagnostic.getMessage() + "; available: "
                    + String.join(",", available.stream().sorted().toList()), diagnostic);
        }
    }

    private static DeepSeekReasoningEffort deepSeekEffort(String value) {
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "auto" -> DeepSeekReasoningEffort.AUTO;
            case "off" -> DeepSeekReasoningEffort.OFF;
            case "low" -> DeepSeekReasoningEffort.LOW;
            case "high" -> DeepSeekReasoningEffort.HIGH;
            case "max" -> DeepSeekReasoningEffort.MAX;
            default -> throw new IllegalArgumentException(
                    "LONGO_DEEPSEEK_REASONING_EFFORT must be auto, off, low, high or max");
        };
    }

    private static String openAiReasoningEffort(String value) {
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        if (!Set.of("none", "low", "medium", "high", "xhigh", "max").contains(normalized)) {
            throw new IllegalArgumentException(
                    "LONGO_OPENAI_REASONING_EFFORT must be none, low, medium, high, xhigh or max");
        }
        return normalized;
    }

    private static String providerReasoningEffort(Provider provider, String value,
            Optional<DeepSeekReasoningEffort> deepSeekEffort) {
        String normalized = Objects.requireNonNull(value, "reasoningEffort").trim().toLowerCase(Locale.ROOT);
        return switch (provider) {
            case DEEPSEEK -> {
                String expected = deepSeekEffort
                    .orElseThrow(() -> new IllegalArgumentException("DeepSeek requires a reasoning effort"))
                    .configurationValue();
                if (!normalized.equals(expected)) {
                    throw new IllegalArgumentException("DeepSeek reasoning profile is inconsistent");
                }
                yield normalized;
            }
            case OPENAI, OPENAI_COMPATIBLE -> normalized.isEmpty() ? "" : openAiReasoningEffort(normalized);
            case ZHIPU, ANTHROPIC -> {
                if (!normalized.isEmpty()) {
                    throw new IllegalArgumentException("The selected Provider does not support a reasoning effort");
                }
                yield "";
            }
        };
    }

    private static String defaultCompatibleReasoningEffort(String model) {
        String normalized = model.trim().toLowerCase(Locale.ROOT);
        return normalized.equals("gpt-5") || normalized.startsWith("gpt-5.") ? DEFAULT_OPENAI_REASONING_EFFORT : "";
    }

    private static URI baseUrl(String value) {
        URI uri;
        try {
            uri = new URI(value);
        } catch (URISyntaxException invalid) {
            throw new IllegalArgumentException("LONGO_BASE_URL must be an absolute HTTP(S) URI", invalid);
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (host == null || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getFragment() != null
                || !("https".equalsIgnoreCase(scheme) || ("http".equalsIgnoreCase(scheme) && loopback(host)))) {
            throw new IllegalArgumentException(
                    "LONGO_BASE_URL requires HTTPS; HTTP is allowed only for loopback tests");
        }
        return uri;
    }

    static boolean officialDeepSeekEndpoint(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme()) && "api.deepseek.com".equalsIgnoreCase(uri.getHost())
                && uri.getUserInfo() == null && uri.getPort() == -1;
    }

    private static boolean loopback(String host) {
        return host.equalsIgnoreCase("localhost") || host.equals("127.0.0.1") || host.equals("[::1]")
                || host.equals("::1") || host.equals("[0:0:0:0:0:0:0:1]") || host.equals("0:0:0:0:0:0:0:1");
    }

    private static String required(Map<String, String> environment, String name) {
        String value = environment.get(name);
        if (value == null || value.isBlank()) {
            throw ProductHostStartupDiagnostic.missingSetting(name);
        }
        return requireText(value, name, MAX_SECRET_CHARACTERS);
    }

    private static Optional<String> optional(Map<String, String> environment, String name) {
        String value = environment.get(name);
        return value == null || value.isBlank()
                ? Optional.empty()
                : Optional.of(requireText(value, name, MAX_SECRET_CHARACTERS));
    }

    private static String requireText(String value, String name, int maximumCharacters) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        String normalized = value.trim();
        if (normalized.length() > maximumCharacters || normalized.indexOf('\0') >= 0 || normalized.indexOf('\r') >= 0
                || normalized.indexOf('\n') >= 0) {
            throw new IllegalArgumentException(name + " exceeds its safe bound");
        }
        return normalized;
    }

    private static int integer(Map<String, String> environment, String name, int defaultValue, int minimum, int maximum) {
        String configured = environment.get(name);
        if (configured == null || configured.isBlank()) {
            return defaultValue;
        }
        int value;
        try {
            value = Integer.parseInt(configured);
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(name + " must be an integer", invalid);
        }
        return boundedInteger(value, minimum, maximum, name);
    }

    private static int boundedInteger(int value, int minimum, int maximum, String name) {
        if (value < minimum || value > maximum) {
            throw new IllegalArgumentException(name + " must be in [" + minimum + ", " + maximum + "]");
        }
        return value;
    }

    private static Duration boundedDuration(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative() || value.compareTo(Duration.ofHours(1)) > 0) {
            throw new IllegalArgumentException(name + " must be in (PT0S, PT1H]");
        }
        return value;
    }

    public record CommandContainer(Path runtime, String image, String platform, String workspacePath,
            OciResourceLimits resources) {
        public CommandContainer(Path runtime, String image, String platform, String workspacePath) {
            this(runtime, image, platform, workspacePath, OciResourceLimits.defaults());
        }

        public CommandContainer {
            Objects.requireNonNull(resources, "resources");
            Objects.requireNonNull(runtime, "runtime");
            image = requireText(image, "container image", 512);
            platform = requireText(platform, "container platform", 128);
            workspacePath = requireText(workspacePath, "container workspace path", 128);
            if (!workspacePath.equals("/workspace") && !workspacePath.equals("/testbed")) {
                throw new IllegalArgumentException("container workspace path must be /workspace or /testbed");
            }
        }
    }
}
