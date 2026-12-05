package io.github.ohyusu.longo.producthost.configuration;

import java.net.URI;
import java.util.LinkedHashSet;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.producthost.provider.ProductModelCapabilityProfile;
import io.github.ohyusu.longo.producthost.provider.ProductModelFactory;
import io.github.ohyusu.longo.producthost.provider.ProductModelPricingProfile;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile.OutputBudgetMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Bounded Java-authoritative execution profiles available to new root Sessions.
 */
public final class ProductModelCatalog {
    /** Canonical model IDs offered by default; configured and discovered IDs remain separate inputs. */
    private static final List<String> DEFAULT_DEEPSEEK_MODELS =
            List.of("deepseek-flash", "deepseek-v4-pro");
    private static final List<String> OFFICIAL_DEEPSEEK_REASONING_EFFORTS = List.of("auto", "off", "low", "high", "max");
    private static final List<String> OFFICIAL_OPENAI_MODELS = List.of("gpt-5.6-terra", "gpt-5.6-sol", "gpt-5.6-luna");
    private static final List<String> GPT_5_6_REASONING_EFFORTS = List.of("low", "medium", "high", "xhigh", "max");
    private static final List<String> GPT_5_5_REASONING_EFFORTS = List.of("low", "medium", "high", "xhigh");
    private static final List<String> GPT_5_4_REASONING_EFFORTS = List.of("low", "medium", "high", "xhigh");
    private static final List<String> OFFICIAL_ZHIPU_MODELS = List.of("glm-5.2", "glm-4.7-flash");
    private static final int MAX_DISCOVERED_PROFILES = 96;
    private final List<Entry> entries;
    private final Map<String, ProductModelProfile> profilesById;
    private final String defaultProfileId;

    private ProductModelCatalog(ProductHostConfiguration configuration, List<ProductModelProfile> profiles,
            ProductModelProfile defaultProfile,
            Function<ProductHostConfiguration, ProductModelCapabilityProfile> capabilityResolver) {
        Function<ProductHostConfiguration, ProductModelCapabilityProfile> exactCapabilityResolver =
                Objects.requireNonNull(capabilityResolver, "capabilityResolver");
        Map<String, ProductModelProfile> indexed = new LinkedHashMap<>();
        List<Entry> published = new ArrayList<>();
        for (ProductModelProfile profile : profiles) {
            String id = identity(profile);
            if (indexed.put(id, profile) != null) {
                throw new IllegalStateException("Model profile catalog contains a duplicate identity");
            }
            ProductHostConfiguration selected = configuration.forModelProfile(profile);
            ProductModelCapabilityProfile capability =
                    Objects.requireNonNull(exactCapabilityResolver.apply(selected), "capabilityResolver returned null");
            published.add(new Entry(id, profile, capability, ProductModelFactory.builtInPricingProfile(selected)));
        }
        this.entries = List.copyOf(published);
        this.profilesById = Map.copyOf(indexed);
        this.defaultProfileId = identity(defaultProfile);
        if (!profilesById.containsKey(defaultProfileId)) {
            throw new IllegalStateException("Default model profile is absent from the catalog");
        }
    }

    public static ProductModelCatalog from(ProductHostConfiguration configuration) {
        return from(configuration, ProductModelFactory::declaredCapabilityProfile,
                ProductModelFactory.availableProviders()::contains);
    }

    /**
     * Builds a catalog with the same Product-owned capability resolver used
     * for task admission. The overload keeps deterministic test models from
     * discovering or constructing optional Provider packs.
     */
    public static ProductModelCatalog from(ProductHostConfiguration configuration,
            Function<ProductHostConfiguration, ProductModelCapabilityProfile> capabilityResolver) {
        return from(configuration, capabilityResolver, ignored -> true);
    }

    public static ProductModelCatalog from(ProductHostConfiguration configuration,
            Function<ProductHostConfiguration, ProductModelCapabilityProfile> capabilityResolver,
            Predicate<ProductHostConfiguration.Provider> providerAvailable) {
        Objects.requireNonNull(configuration, "configuration");
        Objects.requireNonNull(capabilityResolver, "capabilityResolver");
        Objects.requireNonNull(providerAvailable, "providerAvailable");
        ProductModelProfile selected = configuration.modelProfile();
        List<ProductModelProfile> profiles = new ArrayList<>();
        if (configuration.baseUrl().isPresent()
                && configuration.provider() != ProductHostConfiguration.Provider.OPENAI_COMPATIBLE) {
            profiles.add(selected);
        } else {
            Set<ProductHostConfiguration.Provider> publishedProviders = new LinkedHashSet<>();
            publishedProviders.add(configuration.provider());
            publishedProviders.addAll(configuration.configuredProviders());
            for (ProductHostConfiguration.Provider provider : publishedProviders) {
                // The selected Provider must still fail clearly when unavailable.
                // Unrelated credentials do not install an optional adapter.
                if (provider == configuration.provider() || providerAvailable.test(provider)) {
                    addOfficialProfiles(configuration, provider, profiles);
                }
            }
        }
        if (!profiles.contains(selected)) {
            rejectUnsupportedKnownOpenAiProfile(configuration, selected);
            profiles.add(0, selected);
        }
        return new ProductModelCatalog(configuration, profiles, selected, capabilityResolver);
    }

    /**
     * Selects the cheapest first-party profile supported by the active
     * Provider for bounded Session-title generation. Custom endpoints retain
     * their configured model identity.
     */
    public static ProductHostConfiguration titleGenerationConfiguration(ProductHostConfiguration task) {
        Objects.requireNonNull(task, "task");
        ProductHostConfiguration.Provider provider = task.provider();
        boolean official = task.baseUrl().isEmpty()
                || (provider == ProductHostConfiguration.Provider.DEEPSEEK
                && task.baseUrl().filter(ProductHostConfiguration::officialDeepSeekEndpoint).isPresent());
        String model = switch (provider) {
            case OPENAI -> official ? "gpt-5.6-luna" : task.model();
            case OPENAI_COMPATIBLE -> task.model();
            case DEEPSEEK -> official ? "deepseek-flash" : task.model();
            case ZHIPU -> official ? "glm-4.7-flash" : task.model();
            case ANTHROPIC -> task.model();
        };
        String effort = provider == ProductHostConfiguration.Provider.DEEPSEEK ? "off" : "";
        return task.forModelProfile(new ProductModelProfile(provider, model, effort, 64, OutputBudgetMode.FIXED));
    }

    private static void addOfficialProfiles(ProductHostConfiguration configuration,
            ProductHostConfiguration.Provider provider, List<ProductModelProfile> profiles) {
        int maxOutputTokens = configuration.defaultMaxOutputTokens(provider);
        OutputBudgetMode outputBudgetMode = configuration.defaultOutputBudgetMode(provider);
        List<String> cached = ProductModelCatalogCache.read(configuration.productStateFile(), provider,
                provider == ProductHostConfiguration.Provider.OPENAI_COMPATIBLE
                ? configuration.baseUrl().map(URI::toString).orElse("")
                : "");
        if (provider == ProductHostConfiguration.Provider.DEEPSEEK) {
            for (String model : mergedModels(DEFAULT_DEEPSEEK_MODELS, cached)) {
                for (String reasoningEffort : deepSeekReasoningEfforts(configuration, model)) {
                    add(profiles, new ProductModelProfile(provider, model, reasoningEffort, maxOutputTokens, outputBudgetMode));
                }
            }
        } else if (provider == ProductHostConfiguration.Provider.OPENAI) {
            for (String model : mergedModels(OFFICIAL_OPENAI_MODELS, cached)) {
                for (String reasoningEffort : openAiReasoningEfforts(configuration, model)) {
                    add(profiles, new ProductModelProfile(provider, model, reasoningEffort, maxOutputTokens, outputBudgetMode));
                }
            }
        } else if (provider == ProductHostConfiguration.Provider.OPENAI_COMPATIBLE
                && configuration.provider() == ProductHostConfiguration.Provider.OPENAI_COMPATIBLE) {
            for (String model : compatibleModels(configuration, cached)) {
                for (String reasoningEffort : compatibleReasoningEfforts(configuration, model)) {
                    add(profiles, new ProductModelProfile(provider, model, reasoningEffort, maxOutputTokens, outputBudgetMode));
                }
            }
        } else if (provider == ProductHostConfiguration.Provider.ZHIPU) {
            for (String model : mergedModels(OFFICIAL_ZHIPU_MODELS, cached)) {
                add(profiles, new ProductModelProfile(provider, model, "", maxOutputTokens, outputBudgetMode));
            }
        }
    }

    private static List<String> mergedModels(List<String> builtIn, List<String> cached) {
        Set<String> models = new LinkedHashSet<>(builtIn);
        models.addAll(cached);
        return models.stream().limit(8).toList();
    }

    /**
     * A compatible endpoint is its own model authority. Never mix OpenAI's
     * public catalog into a private gateway: publish only the selected model
     * and the endpoint snapshot obtained by Desktop from {@code /models}.
     */
    private static List<String> compatibleModels(ProductHostConfiguration configuration, List<String> cached) {
        Set<String> models = new LinkedHashSet<>();
        models.add(configuration.model());
        models.addAll(cached);
        return models.stream().limit(8).toList();
    }

    /**
     * OpenAI-compatible discovery describes model identities, not request
     * capabilities. Known GPT families use their documented effort surface;
     * the selected unknown model preserves its working configuration, while
     * other unknown models omit reasoning rather than inventing support.
     */
    private static List<String> compatibleReasoningEfforts(ProductHostConfiguration configuration, String model) {
        return openAiReasoningEfforts(configuration, model);
    }

    /**
     * Model discovery only establishes identity. Reasoning is published from
     * the curated capability matrix; an unknown selected model retains its
     * explicit working value, while other unknown models remain fixed.
     */
    private static List<String> openAiReasoningEfforts(ProductHostConfiguration configuration, String model) {
        Optional<List<String>> known = knownOpenAiReasoningEfforts(model);
        if (known.isPresent()) {
            return known.orElseThrow();
        }
        boolean selectedOfficialOrCompatible = configuration.provider() == ProductHostConfiguration.Provider.OPENAI
                || configuration.provider() == ProductHostConfiguration.Provider.OPENAI_COMPATIBLE;
        if (selectedOfficialOrCompatible && model.equals(configuration.model())) {
            return List.of(configuration.reasoningEffort());
        }
        return List.of("");
    }

    private static Optional<List<String>> knownOpenAiReasoningEfforts(String model) {
        String normalized = model.toLowerCase(Locale.ROOT);
        if (normalized.equals("gpt-5.6") || normalized.startsWith("gpt-5.6-")) {
            return Optional.of(GPT_5_6_REASONING_EFFORTS);
        }
        if (normalized.equals("gpt-5.5") || normalized.startsWith("gpt-5.5-")) {
            return Optional.of(GPT_5_5_REASONING_EFFORTS);
        }
        if (normalized.equals("gpt-5.4") || normalized.startsWith("gpt-5.4-")) {
            return Optional.of(GPT_5_4_REASONING_EFFORTS);
        }
        return Optional.empty();
    }

    private static void rejectUnsupportedKnownOpenAiProfile(ProductHostConfiguration configuration,
            ProductModelProfile selected) {
        boolean authoritative = selected.provider() == ProductHostConfiguration.Provider.OPENAI_COMPATIBLE
                || (selected.provider() == ProductHostConfiguration.Provider.OPENAI && configuration
                    .baseUrl()
                    .isEmpty());
        Optional<List<String>> supported =
                authoritative ? knownOpenAiReasoningEfforts(selected.model()) : Optional.empty();
        if (supported.isPresent() && !supported.orElseThrow().contains(selected.reasoningEffort())) {
            throw new IllegalArgumentException(
                    "Reasoning effort is not supported for model " + selected.model() + "; supported: "
                    + String.join(", ", supported.orElseThrow()));
        }
    }

    private static List<String> deepSeekReasoningEfforts(ProductHostConfiguration configuration, String model) {
        String normalized = model.toLowerCase(Locale.ROOT);
        // The Provider still accepts this alias through explicit configuration or discovery.
        if (normalized.equals("deepseek-flash") || normalized.equals("deepseek-v4-pro")
                || normalized.equals("deepseek-v4-flash")) {
            return OFFICIAL_DEEPSEEK_REASONING_EFFORTS;
        }
        if (configuration.provider() == ProductHostConfiguration.Provider.DEEPSEEK
                && model.equals(configuration.model())) {
            return List.of(configuration.reasoningEffort());
        }
        // Discovery proves a model identity, not a supported DeepSeek thinking contract.
        // Keep unknown models selectable through explicit current configuration only.
        return List.of();
    }

    private static void add(List<ProductModelProfile> profiles, ProductModelProfile profile) {
        if (!profiles.contains(profile) && profiles.size() < MAX_DISCOVERED_PROFILES) {
            profiles.add(profile);
        }
    }

    public String defaultProfileId() {
        return defaultProfileId;
    }

    public ProductModelProfile resolve(String profileId) {
        ProductModelProfile profile = profilesById.get(Objects.requireNonNull(profileId, "profileId"));
        if (profile == null) {
            throw new IllegalArgumentException("Model profile is not published by this Product Host");
        }
        return profile;
    }

    public List<AppProtocol.ProductModelProfileOption> protocolOptions() {
        return entries
            .stream()
            .map(entry -> new AppProtocol.ProductModelProfileOption(entry.id(), entry.profile().providerId(),
                    entry.profile().model(), entry.profile().reasoningEffort(), entry.profile().maxOutputTokens(),
                    capabilities(entry.capability()), pricing(entry.pricing())))
            .toList();
    }

    private static AppProtocol.ProductModelCapabilities capabilities(ProductModelCapabilityProfile profile) {
        return new AppProtocol.ProductModelCapabilities(profile.contextWindowTokens(),
                AppProtocol.ProductContextWindowMode.valueOf(profile.contextWindowMode().name()),
                AppProtocol.ProductPromptCacheMode.valueOf(profile.promptCacheMode().name()),
                profile
                    .inputModalities()
                    .stream()
                    .map(value -> AppProtocol.ProductInputModality.valueOf(value.name()))
                    .sorted()
                    .toList());
    }

    private static AppProtocol.ProductModelPricing pricing(Optional<ProductModelPricingProfile> profile) {
        if (profile.isEmpty()) {
            return AppProtocol.ProductModelPricing.unavailable();
        }
        ProductModelPricingProfile value = profile.orElseThrow();
        return new AppProtocol.ProductModelPricing(true, value.currency(), value.inputPerMillion().toPlainString(),
                value.cacheReadPerMillion().toPlainString(), value.cacheWritePerMillion().toPlainString(),
                value.outputPerMillion().toPlainString(), value.catalogRevision(), value.source().toString(),
                AppProtocol.ProductPricingMode.valueOf(value.rateMode()));
    }

    private static String identity(ProductModelProfile profile) {
        String canonical = profile.providerId() + "\n" + profile.model() + "\n" + profile.reasoningEffort() + "\n"
                + profile.maxOutputTokens() + "\n" + profile.outputBudgetMode().name();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(canonical.getBytes(StandardCharsets.UTF_8));
            return "profile-" + HexFormat.of().formatHex(digest, 0, 16);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is unavailable", impossible);
        }
    }

    private record Entry(String id, ProductModelProfile profile, ProductModelCapabilityProfile capability,
            Optional<ProductModelPricingProfile> pricing) {}
}
