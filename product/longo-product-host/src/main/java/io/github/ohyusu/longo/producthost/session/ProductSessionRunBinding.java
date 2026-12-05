package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import java.util.Objects;

/**
 * Immutable model and execution-environment binding observed for one Run admission.
 */
public record ProductSessionRunBinding(ProductModelProfile modelProfile,
        ProductExecutionEnvironment executionEnvironment) {
    public ProductSessionRunBinding {
        Objects.requireNonNull(modelProfile, "modelProfile");
        Objects.requireNonNull(executionEnvironment, "executionEnvironment");
    }
}
