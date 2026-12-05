package io.github.ohyusu.longo.deepseek;

/**
 * DeepSeek reasoning intensity sent on Chat Completions requests.
 */
public enum DeepSeekReasoningEffort {
    /**
     * Let the official Provider choose the reasoning intensity.
     */
    AUTO("auto", ""),
    /**
     * Disable reasoning for the request.
     */
    OFF("off", ""),
    /**
     * Low reasoning intensity.
     */
    LOW("low", "low"),
    /**
     * High reasoning intensity.
     */
    HIGH("high", "high"),
    /**
     * Maximum reasoning intensity.
     */
    MAX("max", "max");
    private final String configurationValue;
    private final String wireValue;

    DeepSeekReasoningEffort(String configurationValue, String wireValue) {
        this.configurationValue = configurationValue;
        this.wireValue = wireValue;
    }

    /**
     * @return stable configuration and session identity
     */
    public String configurationValue() {
        return configurationValue;
    }

    /**
     * @return exact DeepSeek request value
     */
    public String wireValue() {
        return wireValue;
    }

    /**
     * @return whether DeepSeek thinking is enabled for this effort
     */
    boolean thinkingEnabled() {
        return this != OFF;
    }
}
