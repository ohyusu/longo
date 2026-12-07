package io.github.ohyusu.longo.appserver.task;

/** A product host startup diagnostic whose entire public message comes from a closed vocabulary. */
public final class ProductHostStartupDiagnostic extends IllegalArgumentException {
    private static final long serialVersionUID = 1L;

    private ProductHostStartupDiagnostic(String message) {
        super(message);
    }

    /** Identifies a required product setting without accepting its value. */
    public static ProductHostStartupDiagnostic missingSetting(String name) {
        return switch (name) {
            case "LONGO_PROVIDER", "LONGO_MODEL", "OPENAI_API_KEY", "OPENAI_COMPATIBLE_API_KEY",
                    "ZHIPU_API_KEY", "DEEPSEEK_API_KEY", "ANTHROPIC_API_KEY" ->
                new ProductHostStartupDiagnostic(name + " is required");
            default -> throw new IllegalArgumentException("Unknown product startup setting");
        };
    }

    /** Identifies an unavailable built-in provider choice without accepting configuration details. */
    public static ProductHostStartupDiagnostic missingProviderPack(String id) {
        return switch (id) {
            case "openai", "openai-compatible", "zhipu", "deepseek", "anthropic" ->
                new ProductHostStartupDiagnostic("Provider pack is not installed: " + id);
            default -> throw new IllegalArgumentException("Unknown product provider pack");
        };
    }
}
