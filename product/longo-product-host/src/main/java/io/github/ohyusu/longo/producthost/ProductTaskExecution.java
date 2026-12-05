package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.producthost.session.ProductSessionRunBinding;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

/**
 * Host-retained execution resources for an optional persistent Product task.
 */
public record ProductTaskExecution(RunId runId, ProductSessionRunBinding binding, Path artifactDirectory,
        Optional<CodeDeliveryRecoveryState> deliveryRecovery, boolean restoring) {
    public ProductTaskExecution {
        Objects.requireNonNull(runId, "runId");
        Objects.requireNonNull(binding, "binding");
        Objects.requireNonNull(artifactDirectory, "artifactDirectory");
        Objects.requireNonNull(deliveryRecovery, "deliveryRecovery");
        if (!artifactDirectory.isAbsolute() || !artifactDirectory.normalize().equals(artifactDirectory)) {
            throw new IllegalArgumentException("Task artifacts require an absolute normalized Host path");
        }
    }
}
