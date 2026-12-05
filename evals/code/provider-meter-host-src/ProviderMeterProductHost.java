package io.github.ohyusu.longo.evals;

import io.github.ohyusu.longo.deepseek.DeepSeekChatCompletionsModel;
import io.github.ohyusu.longo.producthost.LongoCodeProductHost;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.configuration.ProductModelCatalog;
import io.github.ohyusu.longo.producthost.provider.ProductModelFactory;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import java.net.URI;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Explicit evaluation-only composition: declared Provider configuration remains
 * the capability source while native Chat transport goes through the owned meter.
 * This class is never registered as a production ServiceLoader implementation.
 */
public final class ProviderMeterProductHost extends LongoCodeProductHost {
    static final String ORIGIN = "LONGO_EVAL_PROVIDER_ORIGIN";
    static final String MODEL = "LONGO_EVAL_PROVIDER_MODEL";

    public ProviderMeterProductHost() {
        this(logicalConfiguration(System.getenv()), meterRoute(System.getenv()));
    }

    private ProviderMeterProductHost(ProductHostConfiguration logical, URI route) {
        super(logical, selected -> routedModel(selected, route, logical.model()),
                ProductModelFactory::declaredCapabilityProfile,
                Optional.of(selected -> routedModel(selected, route,
                        ProductModelCatalog.titleGenerationConfiguration(logical).model())));
    }

    static ProductHostConfiguration logicalConfiguration(Map<String, String> environment) {
        String origin = required(environment, ORIGIN);
        String model = required(environment, MODEL);
        // Validate the actual route independently; it cannot supply capabilities.
        meterRoute(environment);
        Map<String, String> logical = new HashMap<>(environment);
        if ("default".equals(origin)) {
            logical.remove("LONGO_BASE_URL");
        } else {
            logical.put("LONGO_BASE_URL", origin);
        }
        ProductHostConfiguration configuration =
                ProductHostConfiguration.fromEnvironment(logical, Path.of(""));
        if (configuration.provider() != ProductHostConfiguration.Provider.DEEPSEEK
                || !configuration.model().equals(model)) {
            throw new IllegalArgumentException("Evaluation meter requires its fixed DeepSeek model");
        }
        return configuration;
    }

    static URI meterRoute(Map<String, String> environment) {
        URI route = URI.create(required(environment, "LONGO_BASE_URL"));
        if (!"http".equals(route.getScheme()) || !"127.0.0.1".equals(route.getHost())
                || route.getPort() < 1 || route.getPort() > 65535
                || route.getRawUserInfo() != null || route.getRawQuery() != null
                || route.getRawFragment() != null
                || !(route.getPath().isEmpty() || route.getPath().equals("/"))) {
            throw new IllegalArgumentException("Evaluation transport requires its owned IPv4 loopback meter");
        }
        return route;
    }

    static ProductModelHandle routedModel(ProductHostConfiguration logical, URI route, String expectedModel) {
        if (logical.provider() != ProductHostConfiguration.Provider.DEEPSEEK
                || !logical.model().equals(expectedModel)) {
            throw new IllegalArgumentException("Evaluation meter model selection changed");
        }
        ProductModelHandle source = ProductModelFactory.create(logical);
        DeepSeekChatCompletionsModel transport = null;
        try {
            transport = logical.automaticDeepSeekOutputBudget()
                    ? DeepSeekChatCompletionsModel.withProviderManagedOutputBudget(route, logical.apiKey(),
                            logical.model(), logical.maxOutputTokens(), logical.deepSeekEffort().orElseThrow(),
                            logical.modelTimeout())
                    : new DeepSeekChatCompletionsModel(route, logical.apiKey(), logical.model(),
                            logical.maxOutputTokens(), logical.deepSeekEffort().orElseThrow(), logical.modelTimeout());
            if (!transport.id().equals(source.model().id())
                    || !transport.capabilities().equals(source.model().capabilities())) {
                throw new IllegalArgumentException("Evaluation transport changed the Provider contract");
            }
            DeepSeekChatCompletionsModel owned = transport;
            // The original handle supplies the actual dialect/profile; its client
            // is never invoked. Both owned clients close with this evaluation handle.
            return ProductModelHandle.owned(owned, source.usageNormalizer(), source.capabilityProfile(),
                    source.pricingProfile(), () -> {
                        try {
                            owned.close();
                        } finally {
                            source.close();
                        }
                    });
        } catch (RuntimeException | Error failure) {
            if (transport != null) {
                transport.close();
            }
            source.close();
            throw failure;
        }
    }

    private static String required(Map<String, String> environment, String name) {
        String value = environment.get(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Missing evaluation meter configuration: " + name);
        }
        return value;
    }
}
