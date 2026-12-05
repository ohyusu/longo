package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.model.ModelUsage;
import java.util.Optional;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import java.util.Objects;

/**
 * Expected, classified terminal path inside the local loop.
 */
final class RunStop extends RuntimeException {
    private final RunTermination termination;
    private final String reasonCode;
    private final Optional<ModelUsage> providerUsage;

    RunStop(RunTermination termination, String reasonCode, String message) {
        this(termination, reasonCode, message, Optional.empty());
    }

    RunStop(RunTermination termination, String reasonCode, String message,
            Optional<ModelUsage> providerUsage) {
        super(message);
        this.providerUsage = Objects.requireNonNull(providerUsage, "providerUsage");
        this.termination = Objects.requireNonNull(termination, "termination");
        this.reasonCode = Objects.requireNonNull(reasonCode, "reasonCode");
    }

    Optional<ModelUsage> providerUsage() {
        return providerUsage;
    }

    RunTermination termination() {
        return termination;
    }

    String reasonCode() {
        return reasonCode;
    }
}
