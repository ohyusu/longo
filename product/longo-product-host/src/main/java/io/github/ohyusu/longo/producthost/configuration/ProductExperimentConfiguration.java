package io.github.ohyusu.longo.producthost.configuration;

import io.github.ohyusu.longo.code.CodeVerificationGuidance;
import io.github.ohyusu.longo.producthost.context.RequestShapeProjector;
import io.github.ohyusu.longo.producthost.context.ToolResultCompactionProjector;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Non-default Product policy arms kept solely for controlled evaluation.
 */
public record ProductExperimentConfiguration(ToolResultCompactionProjector.Mode contextProjection,
        RequestShapeProjector.Mode requestShape, ReadBatchMode readBatch,
        CodeVerificationGuidance verificationGuidance) {
    public ProductExperimentConfiguration {
        Objects.requireNonNull(contextProjection, "contextProjection");
        Objects.requireNonNull(requestShape, "requestShape");
        Objects.requireNonNull(readBatch, "readBatch");
        Objects.requireNonNull(verificationGuidance, "verificationGuidance");
    }

    static ProductExperimentConfiguration fromEnvironment(Map<String, String> environment) {
        Objects.requireNonNull(environment, "environment");
        return new ProductExperimentConfiguration(selected(environment, "LONGO_CONTEXT_PROJECTION")
                    .map(ProductExperimentConfiguration::contextProjection)
                    .orElse(ToolResultCompactionProjector.Mode.CAPACITY),
                selected(environment, "LONGO_REQUEST_SHAPE")
                    .map(ProductExperimentConfiguration::requestShape)
                    .orElse(RequestShapeProjector.Mode.CANONICAL),
                selected(environment, "LONGO_READ_BATCH")
                    .map(ProductExperimentConfiguration::readBatch)
                    .orElse(ReadBatchMode.SERIAL),
                selected(environment, "LONGO_VERIFICATION_GUIDANCE")
                    .map(ProductExperimentConfiguration::verificationGuidance)
                    .orElse(CodeVerificationGuidance.PRODUCT_SCOPE));
    }

    @Override
    public String toString() {
        return "ProductExperiments[contextProjection=" + contextProjection.id() + ", requestShape=" + requestShape.id()
                + ", readBatch=" + readBatch.id() + ", verificationGuidance=" + verificationGuidance.id() + ']';
    }

    private static Optional<String> selected(Map<String, String> environment, String name) {
        String value = environment.get(name);
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        String normalized = value.trim();
        if (normalized.length() > 256 || normalized.indexOf('\0') >= 0 || normalized.indexOf('\r') >= 0
                || normalized.indexOf('\n') >= 0) {
            throw new IllegalArgumentException(name + " exceeds its safe bound");
        }
        return Optional.of(normalized);
    }

    private static ToolResultCompactionProjector.Mode contextProjection(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "capacity-v1" -> ToolResultCompactionProjector.Mode.CAPACITY;
            case "budget-aware-v1" -> ToolResultCompactionProjector.Mode.BUDGET_AWARE;
            default -> throw new IllegalArgumentException(
                    "LONGO_CONTEXT_PROJECTION must be capacity-v1 or budget-aware-v1");
        };
    }

    private static RequestShapeProjector.Mode requestShape(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "canonical-v1" -> RequestShapeProjector.Mode.CANONICAL;
            case "stable-task-prefix-v1" -> RequestShapeProjector.Mode.STABLE_TASK_PREFIX;
            default -> throw new IllegalArgumentException(
                    "LONGO_REQUEST_SHAPE must be canonical-v1 or stable-task-prefix-v1");
        };
    }

    private static ReadBatchMode readBatch(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "serial-v1" -> ReadBatchMode.SERIAL;
            case "parallel-read-batch-v1" -> ReadBatchMode.PARALLEL;
            default -> throw new IllegalArgumentException(
                    "LONGO_READ_BATCH must be serial-v1 or parallel-read-batch-v1");
        };
    }

    private static CodeVerificationGuidance verificationGuidance(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "accepted-evidence-v1" -> CodeVerificationGuidance.ACCEPTED_EVIDENCE;
            case "product-scope-v2" -> CodeVerificationGuidance.PRODUCT_SCOPE;
            case "evidence-convergence-v3" -> CodeVerificationGuidance.EVIDENCE_CONVERGENCE;
            case "evidence-convergence-v4" -> CodeVerificationGuidance.EVIDENCE_CONVERGENCE_STRICT;
            default -> throw new IllegalArgumentException(
                    "LONGO_VERIFICATION_GUIDANCE must be accepted-evidence-v1, product-scope-v2, "
                    + "evidence-convergence-v3, or evidence-convergence-v4");
        };
    }
}
