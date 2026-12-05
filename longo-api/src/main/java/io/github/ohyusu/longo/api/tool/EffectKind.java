package io.github.ohyusu.longo.api.tool;

/**
 * Relationship between a tool and external state.
 */
public enum EffectKind {
    /**
     * No intentional externally meaningful mutation.
     */
    READ_ONLY,
    /**
     * May change external or business state or trigger a real-world action.
     */
    WRITE
}
