package io.github.ohyusu.longo.evals;

import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.configuration.ProductModelCatalog;
import io.github.ohyusu.longo.producthost.context.ProductConversationCompactionFactory;
import io.github.ohyusu.longo.producthost.provider.ProductModelFactory;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductProviderTelemetry;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

public final class ProviderMeterHostOracle {
    public static void main(String[] args) throws Exception {
        Map<String, String> environment = new HashMap<>();
        environment.put("LONGO_PROVIDER", "deepseek");
        environment.put("LONGO_MODEL", "deepseek-flash");
        environment.put("DEEPSEEK_API_KEY", "offline-fixture-not-a-provider-credential");
        environment.put("LONGO_MAX_OUTPUT_TOKENS", "64");
        environment.put("LONGO_WORKSPACE", Path.of("").toAbsolutePath().toString());
        environment.put("LONGO_SESSION_DIRECTORY", Path.of("sessions").toAbsolutePath().toString());
        environment.put("LONGO_BASE_URL", args.length == 0 ? "http://127.0.0.1:9" : args[0]);
        environment.put(ProviderMeterProductHost.ORIGIN, "https://api.deepseek.com");
        environment.put(ProviderMeterProductHost.MODEL, "deepseek-flash");
        ProductHostConfiguration plainLoopback = ProductHostConfiguration.fromEnvironment(environment, Path.of(""));
        ProductHostConfiguration logical = ProviderMeterProductHost.logicalConfiguration(environment);
        URI route = ProviderMeterProductHost.meterRoute(environment);
        try (ProductModelHandle original = ProductModelFactory.create(logical);
                ProductModelHandle priorMeter = ProductModelFactory.create(plainLoopback);
                ProductModelHandle routed = ProviderMeterProductHost.routedModel(logical, route, logical.model())) {
            check(original.capabilityProfile().hasKnownContextWindow(), "official source context");
            check(!priorMeter.capabilityProfile().hasKnownContextWindow(), "ordinary loopback remains unknown");
            check(priorMeter.pricingProfile().isEmpty(), "ordinary loopback has no official pricing");
            check(routed.capabilityProfile().equals(original.capabilityProfile()), "capability equality");
            check(routed.pricingProfile().equals(original.pricingProfile()), "pricing equality");
            check(routed.model().id().equals(original.model().id()), "model identity");
            check(routed.model().capabilities().equals(original.model().capabilities()), "native capability equality");
            check(ProductConversationCompactionFactory.create(routed.capabilityProfile(), 64,
                    routed.model(), null, Optional.empty(), new ProductProviderTelemetry()).isPresent(),
                    "original compaction remains enabled");
            check(ProductConversationCompactionFactory.create(priorMeter.capabilityProfile(), 64,
                    priorMeter.model(), null, Optional.empty(), new ProductProviderTelemetry()).isEmpty(),
                    "original meter capability distortion reproduced");
        }
        Map<String, String> unknown = new HashMap<>(environment);
        unknown.put(ProviderMeterProductHost.ORIGIN, "https://provider.invalid");
        ProductHostConfiguration untrusted = ProviderMeterProductHost.logicalConfiguration(unknown);
        try (ProductModelHandle routed = ProviderMeterProductHost.routedModel(untrusted, route, untrusted.model())) {
            check(!routed.capabilityProfile().hasKnownContextWindow(), "custom upstream is not official");
            check(routed.pricingProfile().isEmpty(), "custom upstream pricing remains absent");
        }
        Map<String, String> defaults = new HashMap<>(environment);
        defaults.put(ProviderMeterProductHost.ORIGIN, "default");
        check(ProviderMeterProductHost.logicalConfiguration(defaults).baseUrl().isEmpty(),
                "original absent endpoint remains absent");
        Map<String, String> pro = new HashMap<>(environment);
        pro.put("LONGO_MODEL", "deepseek-v4-pro");
        pro.put(ProviderMeterProductHost.MODEL, "deepseek-v4-pro");
        ProductHostConfiguration proConfiguration = ProviderMeterProductHost.logicalConfiguration(pro);
        ProductHostConfiguration title = ProductModelCatalog.titleGenerationConfiguration(proConfiguration);
        check(title.model().equals("deepseek-flash") && title.maxOutputTokens() == 64,
                "original auxiliary title model policy remains intact");
        try (ProductModelHandle titleHandle = ProviderMeterProductHost.routedModel(title, route, title.model())) {
            check(titleHandle.capabilityProfile().hasKnownContextWindow(), "original title profile routed intact");
        }
        Map<String, String> changed = new HashMap<>(environment);
        changed.put(ProviderMeterProductHost.MODEL, "deepseek-v4-pro");
        Map<String, String> invalidModel = changed;
        expectRejected(() -> ProviderMeterProductHost.logicalConfiguration(invalidModel));
        changed = new HashMap<>(environment);
        changed.put("LONGO_BASE_URL", "https://provider.invalid");
        Map<String, String> invalidRoute = changed;
        expectRejected(() -> ProviderMeterProductHost.meterRoute(invalidRoute));
        expectRejected(() -> ProviderMeterProductHost.routedModel(logical, route, "deepseek-v4-pro"));
        if (args.length > 0) {
            for (String purpose : List.of("main", "session-title", "conversation-summary")) {
                try (ProductModelHandle model = ProviderMeterProductHost.routedModel(logical, route, logical.model())) {
                    ModelRequest request = new ModelRequest(
                            List.of(AgentMessage.user(MessageId.of(purpose), "offline fixture")),
                            List.of(), Map.of("maxTokens", 64));
                    var response = model.model().generate(request,
                            new ModelCallContext(RunId.of("fixture-" + purpose), TurnId.of(purpose),
                                    Instant.now().plusSeconds(10), () -> false),
                            ignored -> {}).toCompletableFuture().get(10, TimeUnit.SECONDS);
                    check(response.usage().inputTokens() == 8, "actual native transport fixture usage");
                }
            }
        }
        System.out.println("{\"passed\":true,\"profileAssertions\":17,\"paidProviderRequests\":0,\"nativeLoopbackRequests\":" + (args.length == 0 ? 0 : 3) + ",\"defaultLoopbackStillUnknown\":true}");
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
    }

    private static void expectRejected(Runnable task) {
        try {
            task.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("invalid evaluation route was accepted");
    }
}
