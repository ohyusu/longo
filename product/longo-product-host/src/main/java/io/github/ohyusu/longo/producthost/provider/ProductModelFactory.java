package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.appserver.task.ProductHostStartupDiagnostic;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.deepseek.DeepSeekChatCompletionsModel;
import java.net.URI;
import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.Optional;

/**
 * Creates one owned Provider boundary from redacted Product Host configuration.
 */
public final class ProductModelFactory {
    static final String DEEPSEEK_BASE_URL = "https://api.deepseek.com";
    private static final URI DEEPSEEK_PRICING_SOURCE = URI.create("https://api-docs.deepseek.com/quick_start/pricing/");
    private static final String DEEPSEEK_PRICING_REVISION = "deepseek-official-usd-2026-11-18-calendar-2026-2027";
    private static final ProductModelPricingSchedule.HolidayCalendar DEEPSEEK_HOLIDAYS = deepSeekHolidays();
    private static final BuiltInDeepSeekModelProfile DEEPSEEK_FLASH =
            deepSeekProfile("0.30", "0.006", "1.20", "0.15", "0.003", "0.60");
    private static final Map<String, BuiltInDeepSeekModelProfile> DEEPSEEK_MODELS = Map
        .of("deepseek-flash", DEEPSEEK_FLASH,
                // DeepSeek currently routes this retired identity to V4.1 Flash
                // and bills it at the same price. Keep it for existing Sessions.
                "deepseek-v4-flash", DEEPSEEK_FLASH, "deepseek-v4-pro",
                deepSeekProfile("1.32", "0.044", "3.96", "0.66", "0.022", "1.98"));

    private ProductModelFactory() {
    }

    public static ProductModelHandle create(ProductHostConfiguration configuration) {
        return switch (configuration.provider()) {
            case OPENAI, OPENAI_COMPATIBLE -> optional(configuration);
            case ZHIPU -> optional(configuration);
            case DEEPSEEK -> deepSeek(configuration);
            case ANTHROPIC -> optional(configuration);
        };
    }

    /**
     * Resolves the exact selected endpoint's declared transport capabilities
     * without constructing a Provider client or performing network I/O.
     */
    public static ProductModelCapabilityProfile declaredCapabilityProfile(ProductHostConfiguration configuration) {
        if (configuration.provider() == ProductHostConfiguration.Provider.DEEPSEEK) {
            return builtInCapabilityProfile(configuration);
        }
        ProductProviderFactory selected = optionalFactory(configuration);
        return Objects.requireNonNull(selected.capabilityProfile(providerConfiguration(configuration)),
                "Provider capabilityProfile returned null");
    }

    /**
     * Resolves the same continuation route for the native adapter and the history projector.
     *
     * @param configuration product configuration supplying the optional DeepSeek base URL
     * @return fingerprint of the configured or default DeepSeek request endpoint
     */
    public static String deepSeekContinuationRoute(ProductHostConfiguration configuration) {
        return DeepSeekChatCompletionsModel.continuationRouteFingerprint(deepSeekBaseUrl(configuration));
    }

    private static URI deepSeekBaseUrl(ProductHostConfiguration configuration) {
        return configuration.baseUrl().orElse(URI.create(DEEPSEEK_BASE_URL));
    }

    private static ProductModelHandle deepSeek(ProductHostConfiguration configuration) {
        URI baseUrl = deepSeekBaseUrl(configuration);
        DeepSeekChatCompletionsModel model = configuration.automaticDeepSeekOutputBudget()
                ? DeepSeekChatCompletionsModel.withProviderManagedOutputBudget(baseUrl, configuration.apiKey(),
                        configuration.model(), configuration.maxOutputTokens(),
                        configuration.deepSeekEffort().orElseThrow(), configuration.modelTimeout())
                : new DeepSeekChatCompletionsModel(baseUrl, configuration.apiKey(), configuration.model(),
                        configuration.maxOutputTokens(), configuration.deepSeekEffort().orElseThrow(),
                        configuration.modelTimeout());
        try {
            return ProductModelHandle.owned(model, new DeepSeekProductUsageNormalizer(),
                    builtInCapabilityProfile(configuration), builtInPricingProfile(configuration), model::close);
        } catch (RuntimeException | Error failure) {
            model.close();
            throw failure;
        }
    }

    /**
     * Declared capability profile for a native Product Provider. Optional
     * Provider packs return their own profile through {@link ProductModelHandle}.
     */
    public static ProductModelCapabilityProfile builtInCapabilityProfile(ProductHostConfiguration configuration) {
        if (configuration
            .baseUrl()
            .filter(uri -> !officialDeepSeekEndpoint(uri))
            .isPresent()) {
            return ProductModelCapabilityProfile.unknown();
        }
        return declaredDeepSeekProfile(configuration)
            .map(BuiltInDeepSeekModelProfile::capability)
            .orElseGet(ProductModelCapabilityProfile::unknown);
    }

    /**
     * Current official catalog pricing; custom endpoints deliberately remain unquoted.
     */
    public static Optional<ProductModelPricingProfile> builtInPricingProfile(ProductHostConfiguration configuration) {
        if (configuration
            .baseUrl()
            .filter(uri -> !officialDeepSeekEndpoint(uri))
            .isPresent()) {
            return Optional.empty();
        }
        return declaredDeepSeekProfile(configuration).map(BuiltInDeepSeekModelProfile::pricing);
    }

    private static BuiltInDeepSeekModelProfile deepSeekProfile(String peakInput, String peakCacheRead, String peakOutput,
            String offPeakInput, String offPeakCacheRead, String offPeakOutput) {
        BigDecimal peakInputRate = new BigDecimal(peakInput);
        ProductModelPricingSchedule schedule = new ProductModelPricingSchedule(ZoneOffset.UTC,
                EnumSet.range(DayOfWeek.MONDAY, DayOfWeek.FRIDAY),
                List.of(new ProductModelPricingSchedule.Window(LocalTime.of(1, 0), LocalTime.of(4, 0)),
                        new ProductModelPricingSchedule.Window(LocalTime.of(6, 0), LocalTime.of(10, 0))),
                new ProductModelPricingSchedule.Rates(peakInputRate, new BigDecimal(peakCacheRead), peakInputRate,
                        new BigDecimal(peakOutput)),
                new ProductModelPricingSchedule.Rates(new BigDecimal(offPeakInput), new BigDecimal(offPeakCacheRead),
                        new BigDecimal(offPeakInput), new BigDecimal(offPeakOutput)), Optional.of(DEEPSEEK_HOLIDAYS));
        return new BuiltInDeepSeekModelProfile(ProductModelCapabilityProfile.automaticPrefix(1_000_000L),
                new ProductModelPricingProfile("USD", peakInputRate, new BigDecimal(peakCacheRead), peakInputRate,
                        new BigDecimal(peakOutput), DEEPSEEK_PRICING_REVISION, DEEPSEEK_PRICING_SOURCE, schedule));
    }

    private static ProductModelPricingSchedule.HolidayCalendar deepSeekHolidays() {
        Set<LocalDate> holidays = new HashSet<>();
        // State Council annual public-holiday arrangements; bound to this catalog revision.
        // https://www.beijing.gov.cn/zhengce/zhengcefagui/202511/t20251104_4258873.html
        addHolidays(holidays, 2026, 1, 1, 3);
        addHolidays(holidays, 2026, 2, 15, 23);
        addHolidays(holidays, 2026, 4, 4, 6);
        addHolidays(holidays, 2026, 5, 1, 5);
        addHolidays(holidays, 2026, 6, 19, 21);
        addHolidays(holidays, 2026, 9, 25, 27);
        addHolidays(holidays, 2026, 10, 1, 7);
        // https://www.forestry.gov.cn/lyj/1/szxx/20261105/695102.html
        addHolidays(holidays, 2027, 1, 1, 3);
        addHolidays(holidays, 2027, 2, 5, 13);
        addHolidays(holidays, 2027, 4, 3, 5);
        addHolidays(holidays, 2027, 5, 1, 5);
        addHolidays(holidays, 2027, 6, 9, 9);
        addHolidays(holidays, 2027, 9, 15, 15);
        addHolidays(holidays, 2027, 10, 1, 7);
        return new ProductModelPricingSchedule.HolidayCalendar(2026, 2027, holidays);
    }

    private static void addHolidays(Set<LocalDate> holidays, int year, int month, int firstDay, int lastDay) {
        for (int day = firstDay; day <= lastDay; day++) {
            holidays.add(LocalDate.of(year, month, day));
        }
    }

    private static Optional<BuiltInDeepSeekModelProfile> declaredDeepSeekProfile(ProductHostConfiguration configuration) {
        if (configuration.provider() != ProductHostConfiguration.Provider.DEEPSEEK) {
            return Optional.empty();
        }
        return Optional.ofNullable(DEEPSEEK_MODELS.get(configuration.model()));
    }

    static boolean officialDeepSeekEndpoint(URI uri) {
        return "https".equalsIgnoreCase(uri.getScheme()) && "api.deepseek.com".equalsIgnoreCase(uri.getHost())
                && uri.getUserInfo() == null && uri.getPort() == -1;
    }

    private record BuiltInDeepSeekModelProfile(ProductModelCapabilityProfile capability,
            ProductModelPricingProfile pricing) {}

    private static ProductModelHandle optional(ProductHostConfiguration configuration) {
        return optionalFactory(configuration).create(providerConfiguration(configuration));
    }

    private static ProductProviderConfiguration providerConfiguration(ProductHostConfiguration configuration) {
        return new ProductProviderConfiguration(configuration.model(), configuration.apiKey(), configuration.baseUrl(),
                configuration.modelTimeout(), configuration.maxOutputTokens());
    }

    /**
     * Installed adapters, independently of credentials in the launch environment.
     * Discovery is offline and never constructs a Provider client.
     */
    public static Set<ProductHostConfiguration.Provider> availableProviders() {
        Map<String, ProductProviderFactory> discovered = providerFactories();
        Set<ProductHostConfiguration.Provider> available = EnumSet.of(ProductHostConfiguration.Provider.DEEPSEEK);
        for (ProductHostConfiguration.Provider provider : ProductHostConfiguration.Provider.values()) {
            if (discovered.containsKey(providerPack(provider))) {
                available.add(provider);
            }
        }
        return Set.copyOf(available);
    }

    private static ProductProviderFactory optionalFactory(ProductHostConfiguration configuration) {
        String providerPack = providerPack(configuration.provider());
        ProductProviderFactory selected = providerFactories().get(providerPack);
        if (selected == null) {
            var diagnostic = ProductHostStartupDiagnostic.missingProviderPack(providerPack);
            throw new IllegalStateException(diagnostic.getMessage(), diagnostic);
        }
        return selected;
    }

    private static String providerPack(ProductHostConfiguration.Provider provider) {
        return provider == ProductHostConfiguration.Provider.OPENAI_COMPATIBLE ? "openai" : provider.id();
    }

    private static Map<String, ProductProviderFactory> providerFactories() {
        Map<String, ProductProviderFactory> discovered = new LinkedHashMap<>();
        try {
            for (ProductProviderFactory candidate :
                    ServiceLoader.load(ProductProviderFactory.class, ProductModelFactory.class.getClassLoader())) {
                String providerId = candidate.providerId();
                if (providerId == null || !Set.of("openai", "zhipu", "anthropic").contains(providerId)) {
                    throw new IllegalStateException("Product Provider pack declared an unsupported identity");
                }
                if (discovered.putIfAbsent(providerId, candidate) != null) {
                    throw new IllegalStateException("More than one Product Provider pack supplies " + providerId);
                }
            }
        } catch (ServiceConfigurationError invalidPack) {
            throw new IllegalStateException("Product Provider pack could not be loaded", invalidPack);
        }
        return Map.copyOf(discovered);
    }
}
