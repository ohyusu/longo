package com.alibaba.compileflow.agent.api.event;

/** Stable event codes emitted by the reference kernel. */
public final class AgentEventCodes {

    /** Run admission completed and preparation started. */
    public static final EventCode RUN_STARTED = EventCode.of("run.started");
    /** Run produced a committed final answer. */
    public static final EventCode RUN_COMPLETED = EventCode.of("run.completed");
    /** Run ended with a classified failure. */
    public static final EventCode RUN_FAILED = EventCode.of("run.failed");
    /** Run accepted cancellation and stopped. */
    public static final EventCode RUN_CANCELLED = EventCode.of("run.cancelled");
    /** Provider-turn input preparation started. */
    public static final EventCode TURN_PREPARED = EventCode.of("turn.prepared");
    /** Governed run snapshot was committed. */
    public static final EventCode RUN_SNAPSHOT_COMMITTED =
            EventCode.of("run.snapshot-committed");
    /** Governed effective turn snapshot was committed. */
    public static final EventCode TURN_SNAPSHOT_COMMITTED =
            EventCode.of("turn.snapshot-committed");
    /** A context transformer changed the provider-visible projection. */
    public static final EventCode CONTEXT_TRANSFORMED =
            EventCode.of("context.transformed");
    /** A context source supplied accepted items. */
    public static final EventCode CONTEXT_SOURCE_LOADED =
            EventCode.of("context.source-loaded");
    /** An optional or required context source failed. */
    public static final EventCode CONTEXT_SOURCE_FAILED =
            EventCode.of("context.source-failed");
    /** Provider turn was dispatched. */
    public static final EventCode MODEL_STARTED = EventCode.of("model.started");
    /** Provider emitted an incremental output-text fragment. */
    public static final EventCode MODEL_DELTA = EventCode.of("model.delta");
    /** Provider emitted an observational tool-call argument fragment. */
    public static final EventCode MODEL_TOOL_CALL_DELTA =
            EventCode.of("model.tool-call-delta");
    /** Provider emitted bounded adapter-specific progress metadata. */
    public static final EventCode MODEL_PROVIDER_EVENT =
            EventCode.of("model.provider-event");
    /** Authoritative provider response was accepted at the model boundary. */
    public static final EventCode MODEL_RESPONSE_ACCEPTED =
            EventCode.of("model.response-accepted");
    /** Provider response or billing outcome could not be proven. */
    public static final EventCode MODEL_OUTCOME_UNKNOWN =
            EventCode.of("model.outcome-unknown");
    /** Final structured output passed local schema validation. */
    public static final EventCode MODEL_OUTPUT_VALIDATED =
            EventCode.of("model.output-validated");
    /** Final structured output failed local schema validation. */
    public static final EventCode MODEL_OUTPUT_INVALID =
            EventCode.of("model.output-invalid");
    /** Model proposed a tool call for preflight. */
    public static final EventCode TOOL_PROPOSED = EventCode.of("tool.proposed");
    /** Validated tool handler was dispatched. */
    public static final EventCode TOOL_STARTED = EventCode.of("tool.started");
    /** Tool returned a successful committed result. */
    public static final EventCode TOOL_COMMITTED = EventCode.of("tool.committed");
    /** Tool returned a known failure. */
    public static final EventCode TOOL_FAILED = EventCode.of("tool.failed");
    /** Handler succeeded but its result was rejected by the output contract. */
    public static final EventCode TOOL_RESULT_REJECTED =
            EventCode.of("tool.result-rejected");
    /** External tool effect outcome could not be proven. */
    public static final EventCode TOOL_OUTCOME_UNKNOWN =
            EventCode.of("tool.outcome-unknown");
    /** Capability and tool policy evaluation completed. */
    public static final EventCode POLICY_EVALUATED = EventCode.of("policy.evaluated");
    /** Exact tool call was submitted for approval. */
    public static final EventCode APPROVAL_REQUESTED =
            EventCode.of("approval.requested");
    /** Approval request reached a terminal decision. */
    public static final EventCode APPROVAL_RESOLVED =
            EventCode.of("approval.resolved");
    /** Steering input was admitted at the control boundary. */
    public static final EventCode STEERING_ACCEPTED =
            EventCode.of("control.steering-accepted");
    /** Follow-up input was admitted at the control boundary. */
    public static final EventCode FOLLOW_UP_ACCEPTED =
            EventCode.of("control.follow-up-accepted");
    /** Cancellation was admitted at the control boundary. */
    public static final EventCode ABORT_ACCEPTED =
            EventCode.of("control.abort-accepted");
    /** Conversation entries were committed to the session. */
    public static final EventCode SESSION_APPENDED =
            EventCode.of("session.appended");
    /** Session history could not be loaded. */
    public static final EventCode SESSION_LOAD_FAILED =
            EventCode.of("session.load-failed");
    /** Session append was provably rejected before commit. */
    public static final EventCode SESSION_APPEND_REJECTED =
            EventCode.of("session.append-rejected");
    /** Session append commit outcome could not be proven. */
    public static final EventCode SESSION_APPEND_OUTCOME_UNKNOWN =
            EventCode.of("session.append-outcome-unknown");
    /** Guardrail passed its input or output candidate. */
    public static final EventCode GUARDRAIL_EVALUATED =
            EventCode.of("guardrail.evaluated");
    /** Guardrail blocked its input or output candidate. */
    public static final EventCode GUARDRAIL_TRIPPED =
            EventCode.of("guardrail.tripped");

    private AgentEventCodes() {
    }
}
