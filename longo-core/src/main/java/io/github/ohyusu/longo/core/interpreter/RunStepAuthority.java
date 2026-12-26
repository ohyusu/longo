package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;

/** Owner-bound authority for one exact materialized Step. Checks must be bounded,
 * synchronous, and perform no network I/O. They do not claim physical dispatch.
 * @hidden
 */
public interface RunStepAuthority {
    /** Existing bindings without owner-specific source requirements. */
    RunStepAuthority UNRESTRICTED = new RunStepAuthority() {
        @Override public AdmissionDecision admitProvider(ModelRequest request, ModelCallContext call) {
            return AdmissionDecision.accept();
        }
        @Override public AdmissionDecision observeProvider(ModelResponse response) {
            return AdmissionDecision.accept();
        }
    };
    /**
     * Checks current sources immediately before the original model delegate is invoked.
     * @param exactRequest immutable request from the original Step binding
     * @param originalCall original Run and Provider turn context
     * @return current admission; rejection prevents delegate entry
     */
    AdmissionDecision admitProvider(ModelRequest exactRequest, ModelCallContext originalCall);

    /**
     * Rechecks revocable sources if a usage refresh delayed dispatch after admission.
     * This may run repeatedly for the same admitted call and must not consume another permit.
     * Owners with no revocable sources keep the original admission.
     * @return whether the original admission is still current
     */
    default AdmissionDecision recheckProvider() { return AdmissionDecision.accept(); }

    /**
     * Checks current sources after response accounting and before causal adoption.
     * @param actualResponse observed response whose usage has already been retained
     * @return current admission; rejection prevents subsequent message and action adoption
     */
    AdmissionDecision observeProvider(ModelResponse actualResponse);
}
