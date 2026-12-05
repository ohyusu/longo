package io.github.ohyusu.longo.api.event;

/**
 * Stable event codes emitted by the reference kernel.
 */
public final class AgentEventCodes {
    /**
     * Run admission completed and preparation started.
     */
    public static final EventCode RUN_STARTED = EventCode.of("run.started");
    /**
     * Run produced a committed final answer.
     */
    public static final EventCode RUN_COMPLETED = EventCode.of("run.completed");
    /**
     * Run ended with a classified failure.
     */
    public static final EventCode RUN_FAILED = EventCode.of("run.failed");
    /**
     * Run accepted cancellation and stopped.
     */
    public static final EventCode RUN_CANCELLED = EventCode.of("run.cancelled");
    /**
     * Provider-turn input preparation started.
     */
    public static final EventCode TURN_PREPARED = EventCode.of("turn.prepared");
    /**
     * Provider-turn dispatch was requested; physical start is tracked separately.
     */
    public static final EventCode MODEL_STARTED = EventCode.of("model.started");
    /**
     * Provider emitted an incremental output-text fragment.
     */
    public static final EventCode MODEL_DELTA = EventCode.of("model.delta");
    /**
     * Provider emitted an observational tool-call argument fragment.
     */
    public static final EventCode MODEL_TOOL_CALL_DELTA = EventCode.of("model.tool-call-delta");
    /**
     * Provider emitted bounded adapter-specific progress metadata.
     */
    public static final EventCode MODEL_PROVIDER_EVENT = EventCode.of("model.provider-event");
    /**
     * A structurally valid Provider response was observed at the model boundary.
     * Observation does not establish semantic adoption or Session commit.
     */
    public static final EventCode MODEL_RESPONSE_OBSERVED = EventCode.of("model.response-observed");
    /**
     * One admitted logical model call's token usage frozen before the terminal Run event.
     * Includes retained failed-attempt usage; reported flags preserve uncertainty.
     * Cost values remain in the original result and physical-attempt evidence.
     * This is neither an assistant response nor evidence of result adoption.
     */
    public static final EventCode MODEL_USAGE_OBSERVED = EventCode.of("model.usage-observed");
    /**
     * Provider response or billing outcome could not be proven.
     */
    public static final EventCode MODEL_OUTCOME_UNKNOWN = EventCode.of("model.outcome-unknown");
    /**
     * Final structured output passed local schema validation.
     */
    public static final EventCode MODEL_OUTPUT_VALIDATED = EventCode.of("model.output-validated");
    /**
     * Final structured output failed local schema validation.
     */
    public static final EventCode MODEL_OUTPUT_INVALID = EventCode.of("model.output-invalid");
    /**
     * Finalization requested another bounded Provider step.
     */
    public static final EventCode FINALIZATION_CONTINUED = EventCode.of("finalization.continued");
    /**
     * Model proposed a tool call for preflight.
     */
    public static final EventCode TOOL_PROPOSED = EventCode.of("tool.proposed");
    /**
     * Validated tool dispatch was requested; this is not evidence that an effect occurred.
     */
    public static final EventCode TOOL_STARTED = EventCode.of("tool.started");
    /**
     * Tool emitted bounded observational progress. It is never settlement
     * evidence and may be coalesced or discarded by clients.
     */
    public static final EventCode TOOL_PROGRESS = EventCode.of("tool.progress");
    /**
     * Tool returned a known successful result that local output validation did not reject.
     * This observation does not establish Session commit or a stronger external effect guarantee.
     */
    public static final EventCode TOOL_SUCCEEDED = EventCode.of("tool.succeeded");
    /**
     * Tool returned a known failure.
     */
    public static final EventCode TOOL_FAILED = EventCode.of("tool.failed");
    /**
     * Handler succeeded but its result was rejected by the output contract.
     */
    public static final EventCode TOOL_RESULT_REJECTED = EventCode.of("tool.result-rejected");
    /**
     * External tool effect outcome could not be proven.
     */
    public static final EventCode TOOL_OUTCOME_UNKNOWN = EventCode.of("tool.outcome-unknown");
    /**
     * Steering input was admitted at the control boundary.
     */
    public static final EventCode STEERING_ACCEPTED = EventCode.of("control.steering-accepted");
    /**
     * Follow-up input was admitted at the control boundary.
     */
    public static final EventCode FOLLOW_UP_ACCEPTED = EventCode.of("control.follow-up-accepted");
    /**
     * Steering input entered the canonical Session at its consumption boundary.
     */
    public static final EventCode STEERING_CONSUMED = EventCode.of("control.steering-consumed");
    /**
     * Follow-up input entered the canonical Session at its consumption boundary.
     */
    public static final EventCode FOLLOW_UP_CONSUMED = EventCode.of("control.follow-up-consumed");
    /**
     * Cancellation was admitted at the control boundary.
     */
    public static final EventCode CANCEL_ACCEPTED = EventCode.of("control.cancel-accepted");

    private AgentEventCodes() {
    }
}
