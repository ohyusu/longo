package io.github.ohyusu.longo.producthost.configuration;

import io.github.ohyusu.longo.producthost.configuration.ProductConfigurationStore.ProductConfiguration;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Closed command-line edge for non-secret Product configuration.
 */
public final class ProductConfigurationMain {
    private ProductConfigurationMain() {
    }

    public static void main(String[] args) {
        int result = run(args, System.out, System.err, System.getenv());
        if (result != 0) {
            System.exit(result);
        }
    }

    static int run(String[] args, PrintStream output, PrintStream error, Map<String, String> environment) {
        try {
            ProductConfigurationStore store = ProductConfigurationStore.fromEnvironment(environment);
            if (args.length == 1 && args[0].equals("show")) {
                output.println(store.read().map(store::json).orElse("Longo product is not configured."));
                return 0;
            }
            if (args.length >= 1 && (args[0].equals("validate") || args[0].equals("write"))) {
                ProductConfiguration configuration = parseWrite(args);
                ProductConfiguration result =
                        args[0].equals("write") ? store.write(configuration) : store.validated(configuration);
                output.println(store.json(result));
                return 0;
            }
            throw new IllegalArgumentException(
                    "Usage: product-config <show|validate|write --provider ID --model ID [--reasoning-effort "
                    + "auto|off|low|high|max] [--base-url HTTPS_URL --wire-api responses]>");
        } catch (RuntimeException failure) {
            error.println("longo-product-config: " + displaySafe(failure.getMessage()));
            return 2;
        }
    }

    private static ProductConfiguration parseWrite(String[] args) {
        String provider = null;
        String model = null;
        String effort = null;
        String baseUrl = null;
        String wireApi = null;
        for (int index = 1; index < args.length; index++) {
            String argument = args[index];
            if (index + 1 >= args.length) {
                throw new IllegalArgumentException(argument + " requires a value");
            }
            String value = args[++index];
            switch (argument) {
                case "--provider" -> {
                    if (provider != null) {
                        throw new IllegalArgumentException("--provider may appear only once");
                    }
                    provider = value;
                }
                case "--model" -> {
                    if (model != null) {
                        throw new IllegalArgumentException("--model may appear only once");
                    }
                    model = value;
                }
                case "--reasoning-effort" -> {
                    if (effort != null) {
                        throw new IllegalArgumentException("--reasoning-effort may appear only once");
                    }
                    effort = value;
                }
                case "--base-url" -> {
                    if (baseUrl != null) {
                        throw new IllegalArgumentException("--base-url may appear only once");
                    }
                    baseUrl = value;
                }
                case "--wire-api" -> {
                    if (wireApi != null) {
                        throw new IllegalArgumentException("--wire-api may appear only once");
                    }
                    wireApi = value;
                }
                default -> throw new IllegalArgumentException("Unknown Product configuration argument: " + argument);
            }
        }
        return new ProductConfiguration(1, provider, model, effort, baseUrl, wireApi);
    }

    private static String displaySafe(String message) {
        String value = message == null ? "Product configuration failed" : message;
        byte[] bytes = value.replaceAll("[\\p{Cc}\\p{Cf}]", "�").getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= 1_024) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return new String(bytes, 0, 1_024, StandardCharsets.UTF_8) + "…";
    }
}
