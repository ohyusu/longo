package io.github.ohyusu.longo.harness.step;
import io.github.ohyusu.longo.harness.context.ResolvedContextItem;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
/** Exact bounded source material prepared before ordinary Harness contributors. @hidden */
public record PreparedSourceContext(HarnessStepContext context, List<ResolvedContextItem> contextItems,
        StepSourceEvidence evidence, Optional<OwnedContextSummary> ownedProjection,
        Optional<OwnedContextRetrieval> ownedRetrieval) {
    /**
     * Creates prepared source inputs without a selected summary or retrieval projection.
     *
     * @param context original invocation after verified source omissions
     * @param contextItems bounded source items copied into this declaration
     * @param evidence exact original source references
     */
    public PreparedSourceContext(HarnessStepContext context, List<ResolvedContextItem> contextItems,
            StepSourceEvidence evidence) {
        this(context, contextItems, evidence, Optional.empty(), Optional.empty());
    }
    /**
     * Creates prepared source inputs with an optional selected summary and no retrieval projection.
     *
     * @param context original invocation after verified source omissions
     * @param contextItems bounded source items copied into this declaration
     * @param evidence exact original source references
     * @param ownedProjection optional original owner-selected summary projection
     */
    public PreparedSourceContext(HarnessStepContext context, List<ResolvedContextItem> contextItems,
            StepSourceEvidence evidence, Optional<OwnedContextSummary> ownedProjection) {
        this(context, contextItems, evidence, ownedProjection, Optional.empty());
    }
    /**
     * Copies prepared source items and permits at most one selected Context projection.
     * Association and current-authority checks remain with the original owner and materializer.
     *
     * @param context original invocation after verified source omissions
     * @param contextItems source items copied into this declaration
     * @param evidence exact original source references
     * @param ownedProjection optional original owner-selected summary
     * @param ownedRetrieval optional original owner-selected retrieval, mutually exclusive with a summary
     * @throws IllegalArgumentException if both Context projection kinds are present
     */
    public PreparedSourceContext {
        Objects.requireNonNull(context); contextItems=List.copyOf(contextItems); Objects.requireNonNull(evidence);
        Objects.requireNonNull(ownedProjection, "ownedProjection");
        Objects.requireNonNull(ownedRetrieval, "ownedRetrieval");
        if (ownedProjection.isPresent() && ownedRetrieval.isPresent()) throw new IllegalArgumentException("One selected Context operation per Step");
    }
}
