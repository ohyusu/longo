package io.github.ohyusu.longo.harness;

import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Small, enforced runner compositions for embedded applications.
 *
 * <p>Presets check the exact executable Tool's declared effect at dispatch. Hosts
 * must classify their implementations honestly; this is not an operating-system
 * sandbox or a claim that a remote service cannot mutate state. Models, tools,
 * context sources and executors remain explicit, borrowed host resources.</p>
 */
public final class HarnessPresets {
    private HarnessPresets() {
    }

    /**
     * {@return default runner options rejecting every WRITE Tool before dispatch}
     */
    public static AgentRunnerOptions businessReadOnly() {
        return businessReadOnly(AgentRunnerOptions.defaults());
    }

    /**
     * Preserves all host bindings and restrictions while adding a mandatory
     * read-only check. A host gate can further restrict accepted reads, but
     * cannot admit a write rejected by this preset.
     *
     * @param options existing host options
     * @return new options with an enforced read-only Tool gate
     */
    public static AgentRunnerOptions businessReadOnly(AgentRunnerOptions options) {
        return readOnly(options, "business-read-only");
    }

    /**
     * Research composition for host-supplied read-only retrieval Tools. It does
     * not install a search provider or claim source verification automatically.
     *
     * @return default runner options rejecting every WRITE Tool before dispatch
     */
    public static AgentRunnerOptions research() {
        return research(AgentRunnerOptions.defaults());
    }

    /**
     * Adds the mandatory research read-only Tool check while preserving host bindings
     * and any stricter existing admission restriction.
     *
     * @param options existing host bindings and optional admission restriction
     * @return research options with a mandatory read-only Tool check
     */
    public static AgentRunnerOptions research(AgentRunnerOptions options) {
        return readOnly(options, "research");
    }

    private static AgentRunnerOptions readOnly(AgentRunnerOptions options, String preset) {
        Objects.requireNonNull(options, "options");
        return options
            .toBuilder()
            .toolAdmissionGate(context -> {
                if (context.tool().effectKind() != EffectKind.READ_ONLY) {
                    return CompletableFuture.completedFuture(AdmissionDecision.reject("harness.preset.write-rejected",
                            preset + " only admits Tools declared READ_ONLY"));
                }
                if (options.toolAdmissionGate().isPresent()) {
                    return Objects.requireNonNull(options.toolAdmissionGate().orElseThrow().admit(context),
                            "Host ToolAdmissionGate returned a null stage");
                }
                return CompletableFuture.completedFuture(AdmissionDecision.accept());
            })
            .build();
    }
}
