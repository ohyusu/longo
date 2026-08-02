package com.alibaba.compileflow.agent.api.model;

import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * Provider-neutral model boundary. Implementations report incremental output to
 * the supplied sink and complete exactly once with the authoritative response.
 * Optional reasoning summaries and vendor progress use bounded
 * {@link ModelStreamEvent.ProviderEvent}; final adapter evidence uses
 * {@link ModelResponse#metadata()}.
 */
public interface AgentModel {

    /** @return stable provider/model identity captured when an agent is built */
    String id();

    /** @return capabilities used to reject unsupported agent definitions */
    ModelCapabilities capabilities();

    /**
     * Starts exactly one provider turn.
     *
     * @param request immutable provider-neutral request
     * @param context run/turn deadline and cancellation facts
     * @param eventSink bounded incremental-event sink
     * @return a non-null stage that completes with one non-null authoritative
     *         response
     */
    CompletionStage<ModelResponse> generate(
            ModelRequest request,
            ModelCallContext context,
            Consumer<ModelStreamEvent> eventSink);
}
