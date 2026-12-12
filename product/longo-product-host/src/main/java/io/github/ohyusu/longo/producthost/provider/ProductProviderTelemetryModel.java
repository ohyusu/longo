package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Product-only AgentModel decorator that records shared usage/cache/timing
 * evidence while preserving cancellation and the Java Runtime authority.
 */
public final class ProductProviderTelemetryModel implements AgentModel {
    static final String EVENT_CODE = "product.provider-call-v1";
    public static final String PURPOSE_OPTION = "compileflow.product.request";
    public static final String DEFAULT_PURPOSE = "task";
    private static final Pattern PURPOSE = Pattern.compile("[a-z][a-z0-9-]{0,63}");
    private final AgentModel delegate;
    private final ProductProviderUsageNormalizer normalizer;
    private final ProductProviderTelemetry telemetry;
    private final LongSupplier nanoTime;

    public ProductProviderTelemetryModel(AgentModel delegate, ProductProviderUsageNormalizer normalizer,
            ProductProviderTelemetry telemetry) {
        this(delegate, normalizer, telemetry, System::nanoTime);
    }

    ProductProviderTelemetryModel(AgentModel delegate, ProductProviderUsageNormalizer normalizer,
            ProductProviderTelemetry telemetry, LongSupplier nanoTime) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.normalizer = Objects.requireNonNull(normalizer, "normalizer");
        this.telemetry = Objects.requireNonNull(telemetry, "telemetry");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
    }

    @Override
    public String id() {
        return delegate.id();
    }

    @Override
    public Optional<String> executionScope() {
        return delegate.executionScope();
    }

    @Override
    public ModelCapabilities capabilities() {
        return delegate.capabilities();
    }

    @Override
    public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
            Consumer<ModelStreamEvent> eventSink) {
        RequestEnvelope envelope = providerRequest(request);
        ModelRequest providerRequest = envelope.request();
        long started = nanoTime.getAsLong();
        ProductRequestShapeTelemetry.Observation requestShape =
                telemetry.observeRequest(providerRequest, envelope.purpose());
        AtomicLong firstEvent = new AtomicLong(Long.MIN_VALUE);
        Consumer<ModelStreamEvent> observedSink =
                event -> {
            if (!(event instanceof ModelStreamEvent.ProviderEvent providerEvent)
                    || !ProductProviderRetryingModel.EVENT_CODE.equals(providerEvent.code())) {
                firstEvent.compareAndSet(Long.MIN_VALUE, nanoTime.getAsLong());
            }
            eventSink.accept(event);
        };
        CompletionStage<ModelResponse> stage;
        try {
            stage = delegate.generate(providerRequest, context, observedSink);
        } catch (RuntimeException | Error synchronousFailure) {
            try {
                long completed = nanoTime.getAsLong();
                FailureEvidence failure = classify(synchronousFailure, context, false);
                ProductProviderTelemetry.CallEvidence evidence = telemetry.recordUnsettled(id(), context.runId().value(),
                        context.turnId().value(), failure.usage(), failure.terminationKind(), failure.failureCode(),
                        failure.providerResponseObserved(), failure.cancellationRequested(), null,
                        elapsedMillis(started, completed), requestShape);
                emit(eventSink, evidence);
            } catch (RuntimeException | Error observationFailure) {
                if (observationFailure != synchronousFailure) {
                    synchronousFailure.addSuppressed(observationFailure);
                }
            }
            throw synchronousFailure;
        }
        CompletableFuture<ModelResponse> upstream = stage.toCompletableFuture();
        AtomicBoolean callerCancellationRequested = new AtomicBoolean();
        CompletableFuture<ModelResponse> result = new CompletableFuture<>() {
            private final CompletableFuture<ModelResponse> terminal = new CompletableFuture<>();

            @Override
            public boolean complete(ModelResponse response) {
                return terminal.complete(response) && super.complete(response);
            }

            @Override
            public boolean completeExceptionally(Throwable failure) {
                return terminal.completeExceptionally(failure) && super.completeExceptionally(failure);
            }

            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                if (!terminal.completeExceptionally(new CancellationException())) {
                    return isCancelled();
                }
                callerCancellationRequested.set(true);
                try {
                    upstream.cancel(mayInterruptIfRunning);
                } finally {
                    // The private terminal prevents synchronous source callbacks from replacing cancellation.
                    super.cancel(mayInterruptIfRunning);
                }
                return true;
            }
        };
        upstream.whenComplete((response, failure) -> {
            try {
                long completed = nanoTime.getAsLong();
                Long firstEventMillis = elapsedMillis(started, firstEvent.get());
                long completionMillis = elapsedMillis(started, completed);
                ProductProviderTelemetry.CallEvidence evidence;
                if (failure != null || response == null) {
                    FailureEvidence classified = failure == null
                            ? new FailureEvidence("NULL_RESPONSE", "NULL_PROVIDER_RESPONSE", false,
                                    context.cancellationToken().isCancellationRequested(), ProductProviderUsage.unreported())
                            : classify(failure, context, callerCancellationRequested.get());
                    evidence = telemetry.recordUnsettled(id(), context.runId().value(), context.turnId().value(),
                            classified.usage(), classified.terminationKind(), classified.failureCode(), classified.providerResponseObserved(),
                            classified.cancellationRequested(), firstEventMillis, completionMillis, requestShape);
                } else {
                    ProductProviderUsage normalized;
                    boolean normalizationComplete = true;
                    try {
                        normalized = Objects.requireNonNull(normalizer.normalize(response), "normalized usage");
                    } catch (RuntimeException invalidObservation) {
                        normalized = ProductProviderUsage.totals(response.usage());
                        normalizationComplete = false;
                    }
                    evidence = telemetry.recordSettled(id(), context.runId().value(), context.turnId().value(), normalized,
                            normalizationComplete, firstEventMillis, completionMillis,
                            response.providerResponseId().isPresent(), requestShape);
                }
                emit(eventSink, evidence);
            } finally {
                // Optional observation cannot hide an already known Provider outcome.
                // The private terminal still gives caller cancellation precedence.
                if (failure != null) {
                    result.completeExceptionally(failure);
                } else {
                    result.complete(response);
                }
            }
        });
        return result;
    }

    private void emit(Consumer<ModelStreamEvent> eventSink, ProductProviderTelemetry.CallEvidence evidence) {
        ProductProviderUsage usage = evidence.usage();
        Map<String, String> attributes = new LinkedHashMap<>();
        attributes.put("call", Integer.toString(evidence.call()));
        attributes.put("modelId", evidence.modelId());
        attributes.put("runId", evidence.runId());
        attributes.put("turnId", evidence.turnId());
        attributes.put("purpose", evidence.requestShape().purpose());
        attributes.put("outcome", evidence.outcome());
        attributes.put("terminationKind", evidence.terminationKind());
        attributes.put("failureCode", evidence.failureCode());
        attributes.put("emittedEvent", Boolean.toString(evidence.emittedEvent()));
        attributes.put("providerResponseObserved", Boolean.toString(evidence.providerResponseObserved()));
        attributes.put("cancellationRequested", Boolean.toString(evidence.cancellationRequested()));
        attributes.put("normalized", Boolean.toString(evidence.normalized()));
        attributes.put("inputTokens", Long.toString(usage.inputTokens()));
        attributes.put("cacheReadInputTokens", Long.toString(usage.cacheReadInputTokens()));
        attributes.put("cacheWriteInputTokens", Long.toString(usage.cacheWriteInputTokens()));
        attributes.put("outputTokens", Long.toString(usage.outputTokens()));
        attributes.put("reasoningOutputTokens", Long.toString(usage.reasoningOutputTokens()));
        attributes.put("inputTokensReported", Boolean.toString(usage.inputTokensReported()));
        attributes.put("cacheReadInputTokensReported", Boolean.toString(usage.cacheReadInputTokensReported()));
        attributes.put("cacheWriteInputTokensReported", Boolean.toString(usage.cacheWriteInputTokensReported()));
        attributes.put("outputTokensReported", Boolean.toString(usage.outputTokensReported()));
        attributes.put("reasoningOutputTokensReported", Boolean.toString(usage.reasoningOutputTokensReported()));
        ProductCostQuote estimated = evidence.estimatedCost().orElse(null);
        attributes.put("estimatedCost", estimated == null ? "0" : estimated.decimalAmount());
        attributes.put("estimatedCostCurrency", estimated == null ? "" : estimated.currency());
        attributes.put("estimatedCostComplete", Boolean.toString(estimated != null && estimated.complete()));
        attributes.put("pricingCatalogRevision", estimated == null ? "" : estimated.catalogRevision());
        attributes.put("pricingSource", estimated == null ? "" : estimated.source().toString());
        attributes.put("pricingRateBand", estimated == null ? "" : estimated.rateBand());
        attributes.put("pricingRatedAt", estimated == null ? "" : estimated.ratedAt());
        attributes.put("firstEventMillis",
                evidence.firstEventMillis() == null ? "unreported" : Long.toString(evidence.firstEventMillis()));
        attributes.put("completionMillis", Long.toString(evidence.completionMillis()));
        attributes.put("requestShape", evidence.requestShape().state().name());
        attributes.put("requestShapeChangeReasons", String.join(",", evidence.requestShape().reasons()));
        attributes.put("commonPrefixMessages", Integer.toString(evidence.requestShape().commonPrefixMessages()));
        attributes.put("requestMessages", Integer.toString(evidence.requestShape().requestMessages()));
        ProductRequestShapeTelemetry.ContextManifest manifest = evidence.requestShape().contextManifest();
        attributes.put("contextManifestDigest", manifest.digest());
        attributes.put("contextManifestSources", String.join(",", manifest.sources()));
        attributes.put("contextManifestMessages", Integer.toString(manifest.messages()));
        attributes.put("contextManifestContextMessages", Integer.toString(manifest.contextMessages()));
        attributes.put("contextManifestProjectionTaggedMessages", Integer.toString(manifest.projectionTaggedMessages()));
        attributes.put("contextManifestToolDefinitions", Integer.toString(manifest.toolDefinitions()));
        ProductModelCapabilityProfile capability = telemetry.capabilityProfile();
        attributes.put("contextWindowTokens", Long.toString(capability.contextWindowTokens()));
        attributes.put("contextWindowMode", capability.contextWindowMode().name());
        attributes.put("promptCacheMode", capability.promptCacheMode().name());
        try {
            eventSink.accept(new ModelStreamEvent.ProviderEvent(EVENT_CODE, Map.copyOf(attributes)));
        } catch (RuntimeException ignoredObservationFailure) {
            // Product telemetry is deliberately fail-open and cannot change the
            // authoritative terminal ModelResponse or Runtime failure semantics.
        }
    }

    private static Long elapsedMillis(long started, long ended) {
        if (ended == Long.MIN_VALUE) {
            return null;
        }
        return Math.max(0L, (ended - started) / 1_000_000L);
    }

    private static RequestEnvelope providerRequest(ModelRequest request) {
        Objects.requireNonNull(request, "request");
        Object rawPurpose = request.options().get(PURPOSE_OPTION);
        String purpose = rawPurpose == null ? DEFAULT_PURPOSE : rawPurpose instanceof String value ? value : "";
        if (!PURPOSE.matcher(purpose).matches()) {
            throw new IllegalArgumentException("Product model-call purpose is invalid");
        }
        if (rawPurpose == null) {
            return new RequestEnvelope(purpose, request);
        }
        Map<String, Object> providerOptions = new LinkedHashMap<>(request.options());
        providerOptions.remove(PURPOSE_OPTION);
        return new RequestEnvelope(purpose,
                new ModelRequest(request.messages(), request.tools(), providerOptions, request.outputSchema()));
    }

    private static FailureEvidence classify(Throwable failure, ModelCallContext context,
            boolean callerFutureCancellationRequested) {
        Throwable exact = unwrap(failure);
        boolean cancellationRequested =
                callerFutureCancellationRequested || context.cancellationToken().isCancellationRequested();
        if (exact instanceof ModelExecutionException modelFailure) {
            String termination =
                    modelFailure.kind() == ModelFailureKind.KNOWN_FAILURE
                    ? "MODEL_KNOWN_FAILURE"
                    : "MODEL_OUTCOME_UNKNOWN";
            return new FailureEvidence(termination, modelFailure.errorCode(),
                    modelFailure.providerResponseId().isPresent(), cancellationRequested,
                    ProductProviderUsage.totals(modelFailure.usage()));
        }
        if (exact instanceof CancellationException) {
            return new FailureEvidence(cancellationRequested ? "CALLER_CANCELLED" : "STAGE_CANCELLED", "CANCELLED",
                    false, cancellationRequested, ProductProviderUsage.unreported());
        }
        return new FailureEvidence("UNCLASSIFIED_FAILURE", "UNCLASSIFIED_PROVIDER_FAILURE", false, cancellationRequested,
                ProductProviderUsage.unreported());
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable current = Objects.requireNonNull(failure, "failure");
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private record FailureEvidence(String terminationKind, String failureCode, boolean providerResponseObserved,
            boolean cancellationRequested, ProductProviderUsage usage) {}

    private record RequestEnvelope(String purpose, ModelRequest request) {}
}
