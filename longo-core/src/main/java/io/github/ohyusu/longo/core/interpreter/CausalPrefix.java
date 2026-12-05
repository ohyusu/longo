package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import java.util.List;
import java.util.Objects;

/** Validates the bounded history supplied by the causal commit authority. */
final class CausalPrefix {
    private CausalPrefix() {}

    static List<AgentMessage> validated(List<AgentMessage> messages, int maximum) {
        List<AgentMessage> copy = List.copyOf(Objects.requireNonNull(messages, "causal prior messages"));
        if (copy.size() > maximum) {
            throw new CausalCommitException("host.causal-prefix-limit", false,
                    "Causal committer returned more prior messages than requested", null);
        }
        if (copy
            .stream()
            .anyMatch(message -> message.role() == MessageRole.SYSTEM)) {
            throw new CausalCommitException("host.causal-prefix-invalid", false,
                    "Causal prior messages must not contain SYSTEM messages", null);
        }
        if (copy
            .stream()
            .anyMatch(message -> message.role() == MessageRole.CONTEXT)) {
            throw new CausalCommitException("host.causal-prefix-invalid", false,
                    "Causal prior messages must not contain CONTEXT messages", null);
        }
        return copy;
    }
}
