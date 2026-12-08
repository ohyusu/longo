package io.github.ohyusu.longo.openai;

import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import com.openai.client.OpenAIClientAsync;
import com.openai.core.RequestOptions;
import com.openai.core.http.AsyncStreamResponse;
import com.openai.models.responses.Response;
import com.openai.models.responses.ResponseCreateParams;
import com.openai.models.responses.ResponseStreamEvent;
import com.openai.services.async.ResponseServiceAsync;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Native OpenAI Responses API adapter. The SDK owns HTTP mechanics only;
 * Longo retains the Agent loop, Tool execution and retry authority.
 */
public final class OpenAiResponsesModel implements AgentModel {
    /**
     * Stable Provider identity used by opaque continuation envelopes.
     */
    public static final String PROVIDER_ID = "openai";
    /**
     * Exact stateless output-item replay protocol stored on assistant ToolCall messages.
     */
    public static final String CONTINUATION_PROTOCOL = "openai.responses.stateless-output-items.v1";
    static final int MAX_CONTINUATION_ITEMS = 4_097;
    private final ResponseServiceAsync responses;
    private final String model;
    private final String id;
    private final Clock clock;
    private final boolean streaming;
    private final boolean promptCacheKeyEnabled;
    private final boolean singlePhysicalAttemptGuaranteed;
    private final String routeFingerprint;
    private final String executionScope;

    private OpenAiResponsesModel(Builder builder) {
        // The SDK creates a service view with new options over the original borrowed transport.
        // Every additional physical call must be admitted by Longo, not by SDK retry policy.
        responses = builder.client.responses().withOptions(options -> options.maxRetries(0));
        model = requireText(builder.model, "model", 256);
        id = builder.id == null ? PROVIDER_ID + ':' + model : requireText(builder.id, "id", 256);
        clock = builder.clock;
        streaming = builder.streaming;
        promptCacheKeyEnabled = builder.promptCacheKeyEnabled;
        singlePhysicalAttemptGuaranteed = builder.singlePhysicalAttemptGuaranteed;
        routeFingerprint = ExactTextDigests.sha256(builder.routeIdentity == null
                ? "borrowed-client-instance:" + UUID.randomUUID() : builder.routeIdentity);
        executionScope = ExactTextDigests.sha256("openai-execution-v1:" + routeFingerprint + ":"
                + model.length() + ":" + model + ":" + streaming + ":" + promptCacheKeyEnabled
                + ":" + singlePhysicalAttemptGuaranteed);
    }

    /**
     * Starts a builder around a borrowed official SDK client. The caller owns
     * and closes the client. This adapter disables SDK retries in its own
     * Responses service view without changing the caller's client configuration.
     *
     * @param client borrowed official OpenAI asynchronous client
     * @param model default exact Responses model ID
     * @return adapter builder
     */
    public static Builder builder(OpenAIClientAsync client, String model) {
        return new Builder(client, model);
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public Optional<String> executionScope() {
        return Optional.of(executionScope);
    }

    @Override
    public ModelCapabilities capabilities() {
        return ModelCapabilities.toolCallingAndStructuredOutputModel();
    }

    @Override
    public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
            Consumer<ModelStreamEvent> eventSink) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(eventSink, "eventSink");
        if (context.cancellationToken().isCancellationRequested()) {
            return CompletableFuture.failedFuture(
                    new AgentCancellationException("OpenAI call was cancelled before dispatch"));
        }

        if (!clock.instant().isBefore(context.deadline())) {
            return CompletableFuture.failedFuture(
                    new AgentCancellationException("OpenAI call deadline expired before dispatch"));
        }
        if (context.singlePhysicalAttempt() && !singlePhysicalAttemptGuaranteed) {
            return CompletableFuture.failedFuture(new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE,
                    "OPENAI_SINGLE_ATTEMPT_UNVERIFIED",
                    "Accounted dispatch requires a verified single-attempt SDK transport", null, Optional.empty()));
        }

        ResponseCreateParams parameters;
        RequestOptions requestOptions;
        try {
            ResponseCreateParams.Builder parametersBuilder =
                    OpenAiRequestMapper.map(request, model, Instant.now(clock), routeFingerprint).toBuilder();
            if (promptCacheKeyEnabled) {
                parametersBuilder.promptCacheKey(
                        promptCacheKey(model, context.promptCacheScope().orElse(context.runId().value())));
            }
            parameters = parametersBuilder.build();
            Duration remaining = Duration.between(Instant.now(clock), context.deadline());
            if (remaining.isZero() || remaining.isNegative()) {
                throw new AgentCancellationException("OpenAI call deadline expired before dispatch");
            }
            requestOptions = RequestOptions.builder().timeout(remaining).build();
        } catch (AgentCancellationException cancelled) {
            return CompletableFuture.failedFuture(cancelled);
        } catch (RuntimeException invalid) {
            return CompletableFuture.failedFuture(OpenAiFailures.invalidRequest(invalid));
        }

        if (streaming) {
            return generateStreaming(parameters, requestOptions, context, eventSink);
        }

        CompletableFuture<Response> dispatched;
        try {
            dispatched = responses.create(parameters, requestOptions);
        } catch (RuntimeException uncertain) {
            return CompletableFuture.failedFuture(OpenAiFailures.dispatched(uncertain, clock.instant()));
        }

        CompletableFuture<ModelResponse> result = new CompletableFuture<>();
        dispatched.whenComplete((response, failure) -> {
            if (failure != null) {
                result.completeExceptionally(OpenAiFailures.dispatched(failure, clock.instant()));
                return;
            }
            try {
                result.complete(OpenAiResponseMapper.map(response, context, parameters.model().orElseThrow().asString(), routeFingerprint));
            } catch (RuntimeException invalid) {
                result.completeExceptionally(OpenAiFailures.invalidResponse(response, invalid));
            }
        });
        return cancellationView(result, () -> dispatched.cancel(true));
    }

    private CompletionStage<ModelResponse> generateStreaming(ResponseCreateParams parameters,
            RequestOptions requestOptions, ModelCallContext context, Consumer<ModelStreamEvent> eventSink) {
        AsyncStreamResponse<ResponseStreamEvent> stream;
        try {
            stream = responses.createStreaming(parameters, requestOptions);
        } catch (RuntimeException uncertain) {
            return CompletableFuture.failedFuture(OpenAiFailures.dispatched(uncertain, clock.instant()));
        }

        OpenAiStreamProjector projector = new OpenAiStreamProjector(eventSink);
        CompletableFuture<ModelResponse> result = new CompletableFuture<>();
        Response[] terminalResponse = new Response[1];
        Response[] observedResponse = new Response[1];
        try {
            stream.subscribe(event -> {
                if (result.isDone()) {
                    return;
                }
                try {
                    Response terminal = event.isCompleted()
                            ? event.asCompleted().response()
                            : event.isIncomplete()
                            ? event.asIncomplete().response()
                            : event.isFailed() ? event.asFailed().response() : null;
                    if (terminalResponse[0] != null && terminal == null) {
                        throw new IllegalArgumentException("OpenAI emitted an event after terminal provider evidence");
                    }
                    Response observed = terminal != null
                            ? terminal
                            : event.isCreated()
                            ? event.asCreated().response()
                            : event.isInProgress() ? event.asInProgress().response() : null;
                    if (observed != null) {
                        Optional<String> currentId = OpenAiResponseMapper.optionalResponseId(observed);
                        Optional<String> previousId = observedResponse[0] == null
                                ? Optional.empty()
                                : OpenAiResponseMapper.optionalResponseId(observedResponse[0]);
                        if (previousId.isPresent() && currentId.isPresent() && !previousId.equals(currentId)) {
                            throw new IllegalArgumentException("OpenAI stream changed its response identity");
                        }
                        if (currentId.isPresent() || observedResponse[0] == null) {
                            observedResponse[0] = observed;
                        }
                    }
                    if (terminal != null) {
                        String expectedStatus =
                                event.isCompleted() ? "completed" : event.isIncomplete() ? "incomplete" : "failed";
                        if (terminal.status().isEmpty()
                                || !expectedStatus.equals(terminal.status().orElseThrow().asString())) {
                            throw new IllegalArgumentException("OpenAI terminal event contradicts its response status");
                        }
                        if (terminalResponse[0] != null && !terminalResponse[0].equals(terminal)) {
                            throw new IllegalArgumentException("OpenAI stream returned conflicting terminal snapshots");
                        }
                        if (event.isCompleted()) {
                            projector.verifyTerminal(terminal);
                        }
                        terminalResponse[0] = terminal;
                    }
                    projector.accept(event);
                } catch (RuntimeException invalid) {
                    result.completeExceptionally(OpenAiFailures.invalidResponse(observedResponse[0], invalid));
                    stream.close();
                }
            });
        } catch (RuntimeException uncertain) {
            stream.close();
            return CompletableFuture.failedFuture(OpenAiFailures.dispatched(uncertain, clock.instant()));
        }
        stream
            .onCompleteFuture()
            .whenComplete((ignored, failure) -> {
                if (result.isDone()) {
                    return;
                }
                if (failure != null && terminalResponse[0] == null) {
                    result.completeExceptionally(
                            observedResponse[0] == null
                            ? OpenAiFailures.dispatched(failure, clock.instant())
                            : OpenAiFailures.invalidResponse(observedResponse[0], failure));
                    return;
                }
                Response response;
                try {
                    // Terminal evidence includes known non-success. Only the
                    // mapped COMPLETE status can authorize execution.
                    if (terminalResponse[0] == null) {
                        throw new IllegalArgumentException("OpenAI streaming response has no terminal snapshot");
                    }
                    response = terminalResponse[0];
                } catch (RuntimeException invalid) {
                    result.completeExceptionally(OpenAiFailures.invalidResponse(observedResponse[0], invalid));
                    return;
                }
                try {
                    result.complete(OpenAiResponseMapper.map(response, context, parameters.model().orElseThrow().asString(), routeFingerprint));
                } catch (RuntimeException invalid) {
                    result.completeExceptionally(OpenAiFailures.invalidResponse(response, invalid));
                }
            });
        return cancellationView(result, stream::close);
    }

    private static CompletableFuture<ModelResponse> cancellationView(CompletableFuture<ModelResponse> outcome,
            Runnable stop) {
        AtomicBoolean cancellationStarted = new AtomicBoolean();
        CompletableFuture<ModelResponse> delivered = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                if (!cancellationStarted.compareAndSet(false, true)) {
                    return isCancelled();
                }
                // Select the private outcome before requesting stop. Synchronous
                // upstream completion cannot replace this cancellation selection.
                if (!outcome.cancel(mayInterruptIfRunning)) return false;
                return super.cancel(mayInterruptIfRunning);
            }
        };
        outcome.whenComplete((response, failure) -> {
            if (outcome.isCancelled()) {
                // Only this adapter callback is attached to the private outcome.
                // CompletableFuture contains stop failures, as for the old callback;
                // delivery still publishes cancellation, never proof of physical exit.
                stop.run();
            } else if (failure == null) {
                delivered.complete(response);
            } else {
                delivered.completeExceptionally(failure);
            }
        });
        return delivered;
    }

    private static String requireText(String value, String name, int maximum) {
        Objects.requireNonNull(value, name);
        if (value.isBlank() || value.length() > maximum) {
            throw new IllegalArgumentException(name + " must contain 1.." + maximum + " characters");
        }
        return value;
    }

    static String promptCacheKey(String model, String scope) {
        // Session-bound calls share one cache affinity across user turns; stateless
        // calls fall back to their Run identity. Hash both fields so no local
        // identity is exposed and the key remains below the API's wire limit.
        String material = requireText(model, "model", 256) + '\0' + requireText(scope, "scope", 256);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(material.getBytes(StandardCharsets.UTF_8));
            return "cf-session-" + HexFormat.of().formatHex(digest, 0, 22);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("The Java runtime does not provide SHA-256", impossible);
        }
    }

    /**
     * Builds one immutable native Responses adapter.
     */
    public static final class Builder {
        private final OpenAIClientAsync client;
        private final String model;
        private String id;
        private Clock clock = Clock.systemUTC();
        private boolean streaming;
        private boolean promptCacheKeyEnabled = true;
        private boolean singlePhysicalAttemptGuaranteed;
        private String routeIdentity;

        private Builder(OpenAIClientAsync client, String model) {
            this.client = Objects.requireNonNull(client, "client");
            this.model = model;
        }

        /**
         * Overrides the stable adapter identity.
         *
         * @param value stable Provider/model identity
         * @return this builder
         */
        public Builder id(String value) {
            id = value;
            return this;
        }

        /**
         * Overrides the clock used to derive per-call SDK deadlines.
         *
         * @param value host clock
         * @return this builder
         */
        public Builder clock(Clock value) {
            clock = Objects.requireNonNull(value, "clock");
            return this;
        }

        /**
         * Selects the Responses streaming transport. Stream events are
         * observations only; the terminal accumulated Response remains the
         * sole executable authority.
         *
         * @param value whether to request and project a streaming response
         * @return this builder
         */
        public Builder streaming(boolean value) {
            streaming = value;
            return this;
        }

        /**
         * Controls the OpenAI-specific keyed prompt-cache hint. Compatible endpoints should
         * disable it unless that exact endpoint has positively declared support.
         *
         * @param value whether to send {@code prompt_cache_key}
         * @return this builder
         */
        public Builder promptCacheKeyEnabled(boolean value) {
            promptCacheKeyEnabled = value;
            return this;
        }

        /**
         * Admits accounted physical attempts only when the host has verified
         * the borrowed client's complete transport contract, including disabling
         * redirects and transparent request replays. Disabling SDK retries alone
         * is not sufficient; the adapter cannot inspect arbitrary transports.
         *
         * @return this builder
         */
        public Builder singlePhysicalAttemptGuaranteed() {
            singlePhysicalAttemptGuaranteed = true;
            return this;
        }

        /**
         * Enables replay across adapter reconstruction on the same host-qualified route.
         * The route identity must be non-secret and include the actual endpoint and any
         * account/tenant boundary owned by the host. Without it, private replay is
         * confined to this adapter instance; a borrowed SDK does not expose its route.
         *
         * @param value non-secret exact route identity
         * @return this builder
         */
        public Builder continuationScope(String value) {
            routeIdentity = requireText(value, "routeIdentity", 4_096);
            return this;
        }

        /**
         * @return immutable OpenAI Responses adapter
         */
        public OpenAiResponsesModel build() {
            return new OpenAiResponsesModel(this);
        }
    }
}
