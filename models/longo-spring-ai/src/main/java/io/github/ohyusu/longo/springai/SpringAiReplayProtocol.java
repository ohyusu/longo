package io.github.ohyusu.longo.springai;

/**
 * Wire families qualified for scoped replay through Spring AI ordered message parts.
 * Selecting a family does not establish that an arbitrary ChatModel implements it.
 */
public enum SpringAiReplayProtocol {
    /** OpenAI-compatible Chat Completions with plain reasoning content. */
    OPENAI_CHAT_COMPLETIONS,
    /** Anthropic Messages with signed or redacted thinking blocks. */
    ANTHROPIC_MESSAGES
}
