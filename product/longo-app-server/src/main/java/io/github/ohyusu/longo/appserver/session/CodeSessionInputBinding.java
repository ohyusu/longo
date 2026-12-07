package io.github.ohyusu.longo.appserver.session;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.harness.session.input.SessionInputItem;
import io.github.ohyusu.longo.harness.session.input.SessionInputStatus;
import java.util.Objects;
import java.util.Optional;

/** A retained inbox item and the submitted document, when available, from the same revision. */
public record CodeSessionInputBinding(SessionInputItem item, Optional<AppProtocol.ProductPromptSubmission> prompt) {
    public CodeSessionInputBinding {
        Objects.requireNonNull(item, "item");
        Objects.requireNonNull(prompt, "prompt");
    }

    /** Returns the document that can be restored into the Composer at this revision. */
    public Optional<CodeSessionInputPrompt> editablePrompt() {
        if (!item.status().active() && item.status() != SessionInputStatus.NOT_APPLIED) {
            return Optional.empty();
        }
        return Optional.of(prompt.map(document -> new CodeSessionInputPrompt(document, true))
            .orElseGet(() -> CodeSessionInputPrompt.canonicalText(item.message())));
    }

    @Override
    public String toString() {
        return "CodeSessionInputBinding[inputId=" + item.message().id() + ", revision=" + item.revision() + ']';
    }
}
