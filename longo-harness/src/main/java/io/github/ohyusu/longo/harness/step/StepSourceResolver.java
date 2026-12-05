package io.github.ohyusu.longo.harness.step;
/** First-party Session authority bridge; not an application contribution. @hidden */
public interface StepSourceResolver {
    /**
     * Prepares original authority-backed source inputs before ordinary Harness contributions.
     *
     * @param original original Harness invocation and canonical source history
     * @return the owner-prepared context and exact original source references
     */
    PreparedSourceContext prepare(HarnessStepContext original);
    /**
     * Binds the prepared original source selection to the actual immutable Step snapshot.
     *
     * @param prepared original source preparation for this Step
     * @param snapshot actual materialized snapshot to which the source checks are bound
     * @return the original owner's permit for subsequent causal-boundary checks
     */
    LocalSourcePermit bind(PreparedSourceContext prepared, HarnessStepSnapshot snapshot);
}
