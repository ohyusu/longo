package io.github.ohyusu.longo.api.model;

import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * Provider-neutral model boundary. Implementations report incremental output to
 * the supplied sink and complete exactly once with the authoritative response.
 * Optional reasoning summaries and vendor progress use bounded
 * {@link ModelStreamEvent.ProviderEvent}; final adapter evidence uses
 * {@link ModelResponse#metadata()}. {@link #generate} must return promptly;
 * blocking Provider work belongs on a bounded adapter- or host-owned executor.
 * Runtime cancellation and deadlines cannot preempt work performed before the
 * stage is returned.
 */
public interface AgentModel {
    /**
     * {@return stable provider/model identity captured when an agent is built}
     */
    String id();

    /**
     * Non-secret, stable SHA-256 identity of the actual execution binding
     * beyond the logical model ID. Adapters that know the route supply it;
     * an empty value leaves binding qualification to the Host's model ID.
     * Decorators must preserve the scope. Never derive it from credentials.
     *
     * @return optional lowercase hexadecimal SHA-256 execution scope
     */
    default Optional<String> executionScope() {
        return Optional.empty();
    }

    /**
     * {@return capabilities used to reject unsupported agent definitions}
     */
    ModelCapabilities capabilities();

    /**
     * Starts exactly one provider turn.
     *
     * <p>If the context reserves a single physical attempt, implementations
     * must not silently replay a dispatched model request or follow redirects
     * to another request. If that contract cannot be established, reject
     * before dispatch. A completed failure or cancellation is not proof that
     * the remote Provider did not accept a request.</p>
     *
     * <p>The sink accepts concurrent progress while this call is open. The runtime
     * closes it before adopting the response or leaving the call, completing any
     * already admitted callback first. Later callbacks are ignored. Progress may be
     * discarded by observation limits; the response must contain the complete
     * authoritative output.</p>
     *
     * @param request immutable provider-neutral request
     * @param context run/turn deadline and cancellation facts
     * @param eventSink bounded incremental-event sink
     * @return a non-null stage that completes with one non-null authoritative
     *         response
     */
    CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
            Consumer<ModelStreamEvent> eventSink);
}
