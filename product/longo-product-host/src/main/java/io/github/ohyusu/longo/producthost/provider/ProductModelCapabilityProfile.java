package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.code.workspace.CodeEditingProtocol;
import java.util.Objects;
import java.util.Set;

/**
 * Product-owned, Provider-declared request economics for one exact model binding.
 *
 * <p>Unknown values remain explicit. This profile controls only Product context
 * construction and diagnostics; it does not widen the Agent Runtime API or
 * claim capabilities that the Provider has not declared.</p>
 */
public record ProductModelCapabilityProfile(long contextWindowTokens, ContextWindowMode contextWindowMode,
        PromptCacheMode promptCacheMode, Set<InputModality> inputModalities, Set<ToolInputMode> toolInputModes) {
    /**
     * Provider input kinds accepted by this exact Product model binding.
     */
    public enum InputModality {
        TEXT,
        IMAGE
    }

    /**
     * Provider-declared Tool input transports accepted by this exact binding.
     */
    public enum ToolInputMode {
        JSON_SCHEMA,
        FREEFORM_TEXT,
        LARK_GRAMMAR,
        REGEX_GRAMMAR
    }

    /**
     * How input and output consume the advertised context window.
     */
    public enum ContextWindowMode {
        UNKNOWN,
        SHARED,
        INDEPENDENT
    }

    /**
     * Effective prompt-cache behavior of the configured request adapter.
     */
    public enum PromptCacheMode {
        UNKNOWN,
        NONE,
        AUTOMATIC_PREFIX,
        EXPLICIT_BREAKPOINTS,
        KEYED_PREFIX
    }

    public ProductModelCapabilityProfile {
        if (contextWindowTokens < 0) {
            throw new IllegalArgumentException("contextWindowTokens must be non-negative");
        }
        contextWindowMode = Objects.requireNonNull(contextWindowMode, "contextWindowMode");
        promptCacheMode = Objects.requireNonNull(promptCacheMode, "promptCacheMode");
        inputModalities = Set.copyOf(Objects.requireNonNull(inputModalities, "inputModalities"));
        toolInputModes = Set.copyOf(Objects.requireNonNull(toolInputModes, "toolInputModes"));
        if (inputModalities.isEmpty() || inputModalities.size() > InputModality.values().length
                || !inputModalities.contains(InputModality.TEXT)) {
            throw new IllegalArgumentException("Product models must declare bounded text input modalities");
        }
        if (toolInputModes.isEmpty() || toolInputModes.size() > ToolInputMode.values().length
                || !toolInputModes.contains(ToolInputMode.JSON_SCHEMA)) {
            throw new IllegalArgumentException("Product models must support JSON-schema Tool inputs");
        }
        if ((toolInputModes.contains(ToolInputMode.LARK_GRAMMAR) || toolInputModes.contains(ToolInputMode.REGEX_GRAMMAR))
                && !toolInputModes.contains(ToolInputMode.FREEFORM_TEXT)) {
            throw new IllegalArgumentException("Grammar Tool inputs require freeform text support");
        }
        if ((contextWindowTokens == 0) != (contextWindowMode == ContextWindowMode.UNKNOWN)) {
            throw new IllegalArgumentException(
                    "unknown context windows require zero tokens and known windows require a mode");
        }
    }

    /**
     * Returns a profile that makes no model-specific claims.
     */
    public static ProductModelCapabilityProfile unknown() {
        return new ProductModelCapabilityProfile(0, ContextWindowMode.UNKNOWN, PromptCacheMode.UNKNOWN,
                Set.of(InputModality.TEXT), Set.of(ToolInputMode.JSON_SCHEMA));
    }

    /**
     * Returns a known shared-window model with automatic prefix caching.
     */
    public static ProductModelCapabilityProfile automaticPrefix(long contextWindowTokens) {
        return new ProductModelCapabilityProfile(contextWindowTokens, ContextWindowMode.SHARED,
                PromptCacheMode.AUTOMATIC_PREFIX, Set.of(InputModality.TEXT), Set.of(ToolInputMode.JSON_SCHEMA));
    }

    /**
     * Whether Product can safely perform window-aware context admission.
     */
    public boolean hasKnownContextWindow() {
        return contextWindowTokens > 0 && contextWindowMode != ContextWindowMode.UNKNOWN;
    }

    /**
     * Selects the Product editing protocol from this binding's declared Tool support.
     */
    public CodeEditingProtocol editingProtocol() {
        return supportsLarkGrammarTools()
                ? CodeEditingProtocol.LARK_APPLY_PATCH
                : CodeEditingProtocol.COMPATIBLE_JSON;
    }

    /**
     * Whether this exact Provider binding positively declares Lark-constrained
     * custom Tool support.
     */
    public boolean supportsLarkGrammarTools() {
        return toolInputModes.contains(ToolInputMode.FREEFORM_TEXT)
                && toolInputModes.contains(ToolInputMode.LARK_GRAMMAR);
    }
}
