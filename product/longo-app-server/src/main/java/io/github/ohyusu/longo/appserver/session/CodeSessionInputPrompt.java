package io.github.ohyusu.longo.appserver.session;

import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Product-owned editor-independent prompt retained for one Harness input.
 */
public record CodeSessionInputPrompt(AppProtocol.ProductPromptSubmission prompt, boolean structurePreserved) {
    /**
     * Validates the immutable prompt snapshot.
     */
    public CodeSessionInputPrompt {
        prompt = Objects.requireNonNull(prompt, "prompt");
    }

    /**
     * Projects exact canonical text only when it fits the existing editable prompt contract.
     *
     * @throws UnsupportedProjectionException when this text or its metadata cannot be
     *     represented by the single-text Product prompt fallback
     */
    public static CodeSessionInputPrompt canonicalText(AgentMessage message) {
        String text = Objects.requireNonNull(message, "message").requireTextOnly();
        try {
            return new CodeSessionInputPrompt(new AppProtocol.ProductPromptSubmission(1,
                    List.of(new AppProtocol.ProductPromptPart(AppProtocol.ProductPromptPartKind.TEXT,
                            text, "", "", "", Map.of())), List.of(), message.metadata()), false);
        } catch (IllegalArgumentException unsupported) {
            throw new UnsupportedProjectionException(unsupported);
        }
    }

    /**
     * An existing canonical text input cannot be exposed as an editable Product prompt.
     */
    public static final class UnsupportedProjectionException extends UnsupportedOperationException {
        private static final long serialVersionUID = 1L;

        private UnsupportedProjectionException(IllegalArgumentException cause) {
            super("The retained input is not available as an editable Product prompt", cause);
        }
    }

    @Override
    public String toString() {
        return "CodeSessionInputPrompt[parts=" + prompt.parts().size() + ", attachments=" + prompt
                    .attachments()
                    .size() + ", metadataEntries=" + prompt.metadata().size() + ", structurePreserved="
                + structurePreserved + ']';
    }
}
