package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.api.model.ModelRequest;
import java.time.Duration;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.producthost.context.ToolResultCompactionProjector;
import io.github.ohyusu.longo.producthost.context.ToolResultCompactionProjector.ProjectionReceipt;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Task-local Product ledger for Provider usage and native Java call timing.
 * It is observational: failures never change Runtime admission or retry policy.
 */
public final class ProductProviderTelemetry {
    /**
     * The Product runtime currently admits fewer calls than this for one task,
     * but the evidence ledger remains independently bounded in case that
     * runtime policy changes. Oldest observations are omitted first while the
     * aggregate counters remain authoritative.
     */
    static final int MAX_CALL_EVIDENCE = 128;
    private final Optional<ProductModelPricingProfile> pricingProfile;
    private final ProductModelCapabilityProfile capabilityProfile;
    private final Clock clock;
    private final List<Long> firstEventMillis = new ArrayList<>();
    private final List<Long> completionMillis = new ArrayList<>();
    private final ProductRequestShapeTelemetry requestShapes = new ProductRequestShapeTelemetry();
    private final Map<String, Integer> requestShapeChangeReasons = new LinkedHashMap<>();
    private final List<CallEvidence> callEvidence = new ArrayList<>();
    private final Map<String, List<ProjectionReceipt>> pendingContextProjections = new LinkedHashMap<>();
    private int omittedCallEvidence;
    private ProductProviderUsage usage = ProductProviderUsage.unreported();
    private ProductProviderUsage latestCallUsage = ProductProviderUsage.unreported();
    private ProductCostQuote estimatedCost;
    private ProductCostQuote latestCallEstimatedCost;
    private boolean latestCallSettled;
    private String latestCallTerminationKind = "UNOBSERVED";
    private String latestCallFailureCode = "";
    private boolean latestCallEmittedEvent;
    private boolean latestCallProviderResponseObserved;
    private boolean latestCallCancellationRequested;
    private int calls;
    private int settledCalls;
    private int unsettledCalls;
    private int normalizationFailures;
    private int requestTransitions;
    private int appendOnlyRequestTransitions;
    private int requestShapeChanges;
    private int providerRetryAttempts;
    private int providerRetryScheduledAttempts;
    private long providerRetryBackoffMillis;
    private final Map<String, Integer> providerRetryFailureCodes = new LinkedHashMap<>();
    private String latestContextManifestDigest = "";
    private List<String> latestContextManifestSources = List.of();
    private int latestContextManifestMessages;
    private int latestContextManifestContextMessages;
    private int latestContextManifestProjectionTaggedMessages;
    private int latestContextManifestToolDefinitions;
    private int contextProjectionDecisions;
    private int contextProjectionApplications;
    private int projectedToolResults;
    private long contextProjectionInputTokenEstimate;
    private long contextProjectionOutputTokenEstimate;
    private long contextProjectionSavedTokenEstimate;
    private boolean contextProjectionSourceRefsTruncated;
    private String latestContextProjectionInputSha256 = "";
    private String latestContextProjectionOutputSha256 = "";
    private ProductProviderUsage latestSettledTaskUsage;

    public ProductProviderTelemetry() {
        this(Optional.empty(), ProductModelCapabilityProfile.unknown(), Clock.systemUTC());
    }

    public ProductProviderTelemetry(Optional<ProductModelPricingProfile> pricingProfile) {
        this(pricingProfile, ProductModelCapabilityProfile.unknown(), Clock.systemUTC());
    }

    public ProductProviderTelemetry(Optional<ProductModelPricingProfile> pricingProfile,
            ProductModelCapabilityProfile capabilityProfile) {
        this(pricingProfile, capabilityProfile, Clock.systemUTC());
    }

    ProductProviderTelemetry(Optional<ProductModelPricingProfile> pricingProfile,
            ProductModelCapabilityProfile capabilityProfile, Clock clock) {
        this.pricingProfile = Objects.requireNonNull(pricingProfile, "pricingProfile");
        this.capabilityProfile = Objects.requireNonNull(capabilityProfile, "capabilityProfile");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    ProductModelCapabilityProfile capabilityProfile() {
        return capabilityProfile;
    }

    synchronized ProductRequestShapeTelemetry.Observation observeRequest(
            ModelRequest request, String purpose) {
        ProductRequestShapeTelemetry.Observation observation = requestShapes.observe(request, purpose);
        ProductRequestShapeTelemetry.ContextManifest manifest = observation.contextManifest();
        latestContextManifestDigest = manifest.digest();
        latestContextManifestSources = manifest.sources();
        latestContextManifestMessages = manifest.messages();
        latestContextManifestContextMessages = manifest.contextMessages();
        latestContextManifestProjectionTaggedMessages = manifest.projectionTaggedMessages();
        latestContextManifestToolDefinitions = manifest.toolDefinitions();
        if (observation.state() == ProductRequestShapeTelemetry.State.INITIAL) {
            return observation;
        }
        requestTransitions++;
        if (observation.state() == ProductRequestShapeTelemetry.State.APPEND_ONLY) {
            appendOnlyRequestTransitions++;
        } else {
            requestShapeChanges++;
            observation
                .reasons()
                .forEach(reason -> requestShapeChangeReasons.merge(reason, 1, Math::addExact));
        }
        return observation;
    }

    synchronized CallEvidence recordSettled(String modelId, String runId, String turnId, ProductProviderUsage observed,
            boolean normalized, Long firstEvent, long completion, boolean providerResponseObserved,
            ProductRequestShapeTelemetry.Observation requestShape) {
        Objects.requireNonNull(observed, "observed");
        int call = ++calls;
        settledCalls++;
        try {
            usage = calls == 1 ? observed : usage.plus(observed);
        } catch (ArithmeticException unrepresentableAggregate) {
            // Preserve representable known portions without claiming that they are the full aggregate.
            usage = usage.plus(ProductProviderUsage.unreported());
        }
        latestCallUsage = observed;
        latestCallSettled = true;
        latestCallTerminationKind = "COMPLETED";
        latestCallFailureCode = "";
        latestCallEmittedEvent = firstEvent != null;
        latestCallProviderResponseObserved = providerResponseObserved;
        latestCallCancellationRequested = false;
        if (ProductProviderTelemetryModel.DEFAULT_PURPOSE.equals(requestShape.purpose())) {
            // The current request shape replaced the old one even when this settled call
            // omitted input usage. Never pair its shape with an earlier measurement.
            latestSettledTaskUsage = observed.inputTokensReported() ? observed : null;
        }
        if (pricingProfile.isPresent()) {
            latestCallEstimatedCost = pricingProfile.orElseThrow().quote(observed, clock.instant());
            estimatedCost = estimatedCost == null
                    ? latestCallEstimatedCost
                    : estimatedCost.plus(latestCallEstimatedCost);
        }
        if (!normalized) {
            normalizationFailures++;
        }
        if (firstEvent != null) {
            firstEventMillis.add(firstEvent);
        }
        completionMillis.add(completion);
        CallEvidence evidence = new CallEvidence(call, modelId, runId, turnId, "SETTLED", "COMPLETED", "",
                firstEvent != null, providerResponseObserved, false, observed, normalized, firstEvent, completion,
                requestShape, Optional.ofNullable(latestCallEstimatedCost), takeContextProjections(turnId));
        retain(evidence);
        return evidence;
    }

    synchronized CallEvidence recordUnsettled(String modelId, String runId, String turnId, ProductProviderUsage observed,
            String terminationKind,
            String failureCode, boolean providerResponseObserved, boolean cancellationRequested, Long firstEvent,
            long completion, ProductRequestShapeTelemetry.Observation requestShape) {
        Objects.requireNonNull(observed, "observed");
        Objects.requireNonNull(terminationKind, "terminationKind");
        Objects.requireNonNull(failureCode, "failureCode");
        int call = ++calls;
        unsettledCalls++;
        // Usage facts are independent of the failed outcome; missing fields remain unreported.
        try {
            usage = calls == 1 ? observed : usage.plus(observed);
        } catch (ArithmeticException unrepresentableAggregate) {
            // Preserve representable known portions without claiming that they are the full aggregate.
            usage = usage.plus(ProductProviderUsage.unreported());
        }
        if (pricingProfile.isPresent()) {
            latestCallEstimatedCost = pricingProfile.orElseThrow().quote(observed, clock.instant());
            estimatedCost = estimatedCost == null
                    ? latestCallEstimatedCost
                    : estimatedCost.plus(latestCallEstimatedCost);
        }
        latestCallUsage = observed;
        latestCallSettled = false;
        latestCallTerminationKind = terminationKind;
        latestCallFailureCode = failureCode;
        latestCallEmittedEvent = firstEvent != null;
        latestCallProviderResponseObserved = providerResponseObserved;
        latestCallCancellationRequested = cancellationRequested;
        if (ProductProviderTelemetryModel.DEFAULT_PURPOSE.equals(requestShape.purpose())) {
            // requestShapes now points at the unsettled request, so an older
            // settled measurement must not be paired with that newer shape.
            latestSettledTaskUsage = null;
        }
        if (firstEvent != null) {
            firstEventMillis.add(firstEvent);
        }
        completionMillis.add(completion);
        CallEvidence evidence = new CallEvidence(call, modelId, runId, turnId, "UNSETTLED", terminationKind, failureCode,
                firstEvent != null, providerResponseObserved, cancellationRequested, observed,
                false, firstEvent, completion, requestShape, Optional.ofNullable(latestCallEstimatedCost),
                takeContextProjections(turnId));
        retain(evidence);
        return evidence;
    }

    private void retain(CallEvidence evidence) {
        if (callEvidence.size() == MAX_CALL_EVIDENCE) {
            callEvidence.remove(0);
            omittedCallEvidence++;
        }
        callEvidence.add(evidence);
    }

    private List<ProjectionReceipt> takeContextProjections(String turnId) {
        List<ProjectionReceipt> receipts = pendingContextProjections.remove(turnId);
        return receipts == null ? List.of() : List.copyOf(receipts);
    }

    /**
     * Records one content-free Context projection decision.
     */
    public synchronized void recordContextProjection(ProjectionReceipt receipt) {
        ProjectionReceipt exact = Objects.requireNonNull(receipt, "receipt");
        pendingContextProjections
            .computeIfAbsent(exact.turnId(), ignored -> new ArrayList<>())
            .add(exact);
        contextProjectionDecisions++;
        if ("APPLIED".equals(exact.status())) {
            contextProjectionApplications++;
        }
        projectedToolResults = Math.addExact(projectedToolResults, exact.projectedToolResults());
        contextProjectionInputTokenEstimate = Math.addExact(contextProjectionInputTokenEstimate,
                exact.inputTokenEstimate());
        contextProjectionOutputTokenEstimate = Math.addExact(contextProjectionOutputTokenEstimate,
                exact.outputTokenEstimate());
        contextProjectionSavedTokenEstimate = Math.addExact(contextProjectionSavedTokenEstimate,
                exact.savedTokenEstimate());
        contextProjectionSourceRefsTruncated |= exact.sourceRefsTruncated();
        latestContextProjectionInputSha256 = exact.inputSha256();
        latestContextProjectionOutputSha256 = exact.outputSha256();
    }

    /**
     * Records an admitted wait, not a started attempt. Backoff milliseconds
     * are planned policy delay, never a measurement of elapsed wall time.
     */
    synchronized void recordProviderRetry(String failureCode, int failedAttempt, int nextAttempt, int maxAttempts,
            Duration delay) {
        Objects.requireNonNull(failureCode, "failureCode");
        Objects.requireNonNull(delay, "delay");
        if (failureCode.isBlank() || failureCode.length() > 128 || failedAttempt < 1 || nextAttempt != failedAttempt + 1
                || maxAttempts < nextAttempt || delay.isNegative()) {
            throw new IllegalArgumentException("Provider retry evidence is invalid");
        }
        providerRetryScheduledAttempts = Math.addExact(providerRetryScheduledAttempts, 1);
        providerRetryBackoffMillis = Math.addExact(providerRetryBackoffMillis, delay.toMillis());
        providerRetryFailureCodes.merge(failureCode, 1, Math::addExact);
    }

    /**
     * Records entry into a retry attempt after cancellation/deadline checks.
     */
    synchronized void recordProviderRetryAttempt() {
        if (providerRetryAttempts >= providerRetryScheduledAttempts) {
            throw new IllegalStateException("Provider retry attempt has no admitted wait");
        }
        providerRetryAttempts = Math.addExact(providerRetryAttempts, 1);
    }

    /**
     * Returns an immutable aggregate without retaining prompts or responses.
     */
    public synchronized Snapshot snapshot() {
        ProductProviderUsage aggregate = calls == 0 ? ProductProviderUsage.unreported() : usage;
        return new Snapshot(calls, settledCalls, unsettledCalls, normalizationFailures, aggregate,
                percentile95(firstEventMillis), percentile95(completionMillis), requestTransitions,
                appendOnlyRequestTransitions, requestShapeChanges, Map.copyOf(requestShapeChangeReasons),
                latestContextManifestDigest, latestContextManifestSources, latestContextManifestMessages,
                latestContextManifestContextMessages, latestContextManifestProjectionTaggedMessages,
                latestContextManifestToolDefinitions, latestCallUsage, calls > 0 && latestCallSettled,
                latestCallTerminationKind, latestCallFailureCode, latestCallEmittedEvent,
                latestCallProviderResponseObserved, latestCallCancellationRequested, Optional.ofNullable(estimatedCost),
                Optional.ofNullable(latestCallEstimatedCost), contextProjectionDecisions, contextProjectionApplications,
                projectedToolResults, contextProjectionInputTokenEstimate, contextProjectionOutputTokenEstimate,
                contextProjectionSavedTokenEstimate, contextProjectionSourceRefsTruncated,
                latestContextProjectionInputSha256, latestContextProjectionOutputSha256);
    }

    /**
     * Estimates the next task request in Provider token units, calibrated by
     * the most recent settled task call when available. Auxiliary calls never
     * replace this calibration and missing usage never becomes a zero.
     *
     * <p>The previous request is exact and the conservative local estimate is
     * used only for an append-only suffix. If any earlier message was rewritten
     * (including by Context projection), calibration is rejected rather than
     * applying stale Provider usage to a different request shape.</p>
     *
     * @param messages exact Provider-visible task messages under consideration
     * @return calibrated non-negative input-token estimate
     */
    public synchronized long estimateTaskInputTokens(List<AgentMessage> messages) {
        long local = ToolResultCompactionProjector.estimatedProviderTokens(messages);
        if (latestSettledTaskUsage == null) {
            return local;
        }
        return requestShapes
            .estimateAppendOnlyInputTokens(messages, ProductProviderTelemetryModel.DEFAULT_PURPOSE,
                    latestSettledTaskUsage)
            .orElse(local);
    }

    /**
     * Returns bounded Product evidence suitable for restart-safe run records.
     * Token counts remain decimal strings so browser projections cannot round them.
     */
    public synchronized Map<String, Object> evidenceData() {
        Snapshot evidence = snapshot();
        ProductProviderUsage observed = evidence.usage();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("cacheReadInputTokens", Long.toString(observed.cacheReadInputTokens()));
        data.put("cacheWriteInputTokens", Long.toString(observed.cacheWriteInputTokens()));
        data.put("reasoningOutputTokens", Long.toString(observed.reasoningOutputTokens()));
        data.put("cacheReadInputTokensReported", observed.cacheReadInputTokensReported());
        data.put("cacheWriteInputTokensReported", observed.cacheWriteInputTokensReported());
        data.put("reasoningOutputTokensReported", observed.reasoningOutputTokensReported());
        costEvidence(data, "estimated", evidence.estimatedCost());
        ProductProviderUsage latest = evidence.latestCallUsage();
        data.put("latestCallSettled", evidence.latestCallSettled());
        data.put("latestCallTerminationKind", evidence.latestCallTerminationKind());
        data.put("latestCallFailureCode", evidence.latestCallFailureCode());
        data.put("latestCallEmittedEvent", evidence.latestCallEmittedEvent());
        data.put("latestCallProviderResponseObserved", evidence.latestCallProviderResponseObserved());
        data.put("latestCallCancellationRequested", evidence.latestCallCancellationRequested());
        data.put("latestInputTokens", Long.toString(latest.inputTokens()));
        data.put("latestCacheReadInputTokens", Long.toString(latest.cacheReadInputTokens()));
        data.put("latestCacheWriteInputTokens", Long.toString(latest.cacheWriteInputTokens()));
        data.put("latestOutputTokens", Long.toString(latest.outputTokens()));
        data.put("latestReasoningOutputTokens", Long.toString(latest.reasoningOutputTokens()));
        data.put("latestInputTokensReported", latest.inputTokensReported());
        data.put("latestCacheReadInputTokensReported", latest.cacheReadInputTokensReported());
        data.put("latestCacheWriteInputTokensReported", latest.cacheWriteInputTokensReported());
        data.put("latestOutputTokensReported", latest.outputTokensReported());
        data.put("latestReasoningOutputTokensReported", latest.reasoningOutputTokensReported());
        costEvidence(data, "latestEstimated", evidence.latestCallEstimatedCost());
        data.put("providerCalls", evidence.calls());
        data.put("settledProviderCalls", evidence.settledCalls());
        data.put("unsettledProviderCalls", evidence.unsettledCalls());
        data.put("providerNormalizationFailures", evidence.normalizationFailures());
        data.put("requestTransitions", evidence.requestTransitions());
        data.put("appendOnlyRequestTransitions", evidence.appendOnlyRequestTransitions());
        data.put("requestShapeChanges", evidence.requestShapeChanges());
        data.put("requestShapeChangeReasons", evidence
            .requestShapeChangeReasons()
            .keySet()
            .stream()
            .sorted()
            .toList());
        data.put("providerRetryAttempts", providerRetryAttempts);
        data.put("providerRetryScheduledAttempts", providerRetryScheduledAttempts);
        data.put("providerRetryBackoffMillis", Long.toString(providerRetryBackoffMillis));
        data.put("providerRetryFailureCodes", providerRetryFailureCodes.keySet().stream().sorted().toList());
        data.put("latestContextManifestDigest", evidence.latestContextManifestDigest());
        data.put("latestContextManifestSources", evidence.latestContextManifestSources());
        data.put("latestContextManifestMessages", evidence.latestContextManifestMessages());
        data.put("latestContextManifestContextMessages", evidence.latestContextManifestContextMessages());
        data.put("latestContextManifestProjectionTaggedMessages",
                evidence.latestContextManifestProjectionTaggedMessages());
        data.put("latestContextManifestToolDefinitions", evidence.latestContextManifestToolDefinitions());
        data.put("contextProjectionDecisions", evidence.contextProjectionDecisions());
        data.put("contextProjectionApplications", evidence.contextProjectionApplications());
        data.put("projectedToolResults", evidence.projectedToolResults());
        data.put("contextProjectionInputTokenEstimate", Long.toString(evidence.contextProjectionInputTokenEstimate()));
        data.put("contextProjectionOutputTokenEstimate", Long.toString(evidence.contextProjectionOutputTokenEstimate()));
        data.put("contextProjectionSavedTokenEstimate", Long.toString(evidence.contextProjectionSavedTokenEstimate()));
        data.put("contextProjectionSourceRefsTruncated", evidence.contextProjectionSourceRefsTruncated());
        data.put("latestContextProjectionInputSha256", evidence.latestContextProjectionInputSha256());
        data.put("latestContextProjectionOutputSha256", evidence.latestContextProjectionOutputSha256());
        data.put("contextWindowTokens", Long.toString(capabilityProfile.contextWindowTokens()));
        data.put("contextWindowMode", capabilityProfile.contextWindowMode().name());
        data.put("promptCacheMode", capabilityProfile.promptCacheMode().name());
        data.put("toolInputModes", capabilityProfile.toolInputModes().stream().map(Enum::name).sorted().toList());
        data.put("providerCallEvidenceLimit", MAX_CALL_EVIDENCE);
        data.put("providerCallEvidenceOmitted", omittedCallEvidence);
        data.put("providerCallEvidenceComplete", omittedCallEvidence == 0);
        data.put("providerCallEvidence", callEvidence
            .stream()
            .map(ProductProviderTelemetry::callEvidenceData)
            .toList());
        if (evidence.firstEventP95Millis() != null) {
            data.put("firstEventP95Millis", evidence.firstEventP95Millis());
        }
        if (evidence.completionP95Millis() != null) {
            data.put("completionP95Millis", evidence.completionP95Millis());
        }
        return Map.copyOf(data);
    }

    private static Map<String, Object> callEvidenceData(CallEvidence evidence) {
        ProductProviderUsage usage = evidence.usage();
        ProductRequestShapeTelemetry.Observation shape = evidence.requestShape();
        ProductRequestShapeTelemetry.ContextManifest manifest = shape.contextManifest();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("call", evidence.call());
        data.put("modelId", evidence.modelId());
        data.put("runId", evidence.runId());
        data.put("turnId", evidence.turnId());
        data.put("purpose", shape.purpose());
        data.put("outcome", evidence.outcome());
        data.put("terminationKind", evidence.terminationKind());
        data.put("failureCode", evidence.failureCode());
        data.put("emittedEvent", evidence.emittedEvent());
        data.put("providerResponseObserved", evidence.providerResponseObserved());
        data.put("cancellationRequested", evidence.cancellationRequested());
        data.put("normalized", evidence.normalized());
        data.put("inputTokens", Long.toString(usage.inputTokens()));
        data.put("cacheReadInputTokens", Long.toString(usage.cacheReadInputTokens()));
        data.put("cacheWriteInputTokens", Long.toString(usage.cacheWriteInputTokens()));
        data.put("outputTokens", Long.toString(usage.outputTokens()));
        data.put("reasoningOutputTokens", Long.toString(usage.reasoningOutputTokens()));
        data.put("inputTokensReported", usage.inputTokensReported());
        data.put("cacheReadInputTokensReported", usage.cacheReadInputTokensReported());
        data.put("cacheWriteInputTokensReported", usage.cacheWriteInputTokensReported());
        data.put("outputTokensReported", usage.outputTokensReported());
        data.put("reasoningOutputTokensReported", usage.reasoningOutputTokensReported());
        data.put("firstEventMillisReported", evidence.firstEventMillis() != null);
        if (evidence.firstEventMillis() != null) {
            data.put("firstEventMillis", evidence.firstEventMillis());
        }
        data.put("completionMillis", evidence.completionMillis());
        data.put("requestShape", shape.state().name());
        data.put("requestShapeChangeReasons", shape.reasons());
        data.put("commonPrefixMessages", shape.commonPrefixMessages());
        data.put("requestMessages", shape.requestMessages());
        data.put("contextManifestDigest", manifest.digest());
        data.put("contextManifestSources", manifest.sources());
        data.put("contextManifestMessages", manifest.messages());
        data.put("contextManifestContextMessages", manifest.contextMessages());
        data.put("contextManifestProjectionTaggedMessages", manifest.projectionTaggedMessages());
        data.put("contextManifestToolDefinitions", manifest.toolDefinitions());
        data.put("contextProjectionCount", evidence.contextProjections().size());
        data.put("contextProjections",
                evidence.contextProjections().stream().map(ProductProviderTelemetry::contextProjectionData).toList());
        costEvidence(data, "estimated", evidence.estimatedCost());
        return Map.copyOf(data);
    }

    private static Map<String, Object> contextProjectionData(ProjectionReceipt receipt) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("revision", receipt.revision());
        data.put("status", receipt.status());
        data.put("reason", receipt.reason());
        data.put("inputMessages", receipt.inputMessages());
        data.put("outputMessages", receipt.outputMessages());
        data.put("projectedToolResults", receipt.projectedToolResults());
        data.put("inputTokenEstimate", Long.toString(receipt.inputTokenEstimate()));
        data.put("outputTokenEstimate", Long.toString(receipt.outputTokenEstimate()));
        data.put("savedTokenEstimate", Long.toString(receipt.savedTokenEstimate()));
        data.put("inputSha256", receipt.inputSha256());
        data.put("outputSha256", receipt.outputSha256());
        data.put("sourceRefCount", receipt.sourceRefs().size());
        data.put("sourceRefsTruncated", receipt.sourceRefsTruncated());
        return Map.copyOf(data);
    }

    private static void costEvidence(Map<String, Object> data, String prefix, Optional<ProductCostQuote> quote) {
        if (quote.isEmpty()) {
            return;
        }
        ProductCostQuote exact = quote.orElseThrow();
        data.put(prefix + "Cost", exact.decimalAmount());
        data.put(prefix + "CostCurrency", exact.currency());
        data.put(prefix + "CostComplete", exact.complete());
        data.put(prefix + "PricingCatalogRevision", exact.catalogRevision());
        data.put(prefix + "PricingSource", exact.source().toString());
        data.put(prefix + "PricingRateBand", exact.rateBand());
        data.put(prefix + "PricingRatedAt", exact.ratedAt());
    }

    private static Long percentile95(List<Long> values) {
        if (values.isEmpty()) {
            return null;
        }
        List<Long> ordered = values.stream().sorted().toList();
        int index = Math.max(0, (int) Math.ceil(ordered.size() * 0.95) - 1);
        return ordered.get(index);
    }

    /**
     * One content-free Provider call observation.
     */
    record CallEvidence(int call, String modelId, String runId, String turnId, String outcome, String terminationKind,
            String failureCode, boolean emittedEvent, boolean providerResponseObserved, boolean cancellationRequested,
            ProductProviderUsage usage, boolean normalized, Long firstEventMillis, long completionMillis,
            ProductRequestShapeTelemetry.Observation requestShape, Optional<ProductCostQuote> estimatedCost,
            List<ProjectionReceipt> contextProjections) {
        CallEvidence {
            contextProjections = List.copyOf(contextProjections);
        }
    }

    /**
     * Task-level Provider evidence used by Product projection and evaluation.
     */
    public record Snapshot(int calls, int settledCalls, int unsettledCalls, int normalizationFailures,
            ProductProviderUsage usage, Long firstEventP95Millis, Long completionP95Millis, int requestTransitions,
            int appendOnlyRequestTransitions, int requestShapeChanges, Map<String, Integer> requestShapeChangeReasons,
            String latestContextManifestDigest, List<String> latestContextManifestSources,
            int latestContextManifestMessages, int latestContextManifestContextMessages,
            int latestContextManifestProjectionTaggedMessages, int latestContextManifestToolDefinitions,
            ProductProviderUsage latestCallUsage, boolean latestCallSettled, String latestCallTerminationKind,
            String latestCallFailureCode, boolean latestCallEmittedEvent, boolean latestCallProviderResponseObserved,
            boolean latestCallCancellationRequested, Optional<ProductCostQuote> estimatedCost,
            Optional<ProductCostQuote> latestCallEstimatedCost, int contextProjectionDecisions,
            int contextProjectionApplications, int projectedToolResults, long contextProjectionInputTokenEstimate,
            long contextProjectionOutputTokenEstimate, long contextProjectionSavedTokenEstimate,
            boolean contextProjectionSourceRefsTruncated, String latestContextProjectionInputSha256,
            String latestContextProjectionOutputSha256) {
        public Snapshot {
            requestShapeChangeReasons = Map.copyOf(requestShapeChangeReasons);
            latestContextManifestSources = List.copyOf(latestContextManifestSources);
        }
    }
}
