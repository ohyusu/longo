package io.github.ohyusu.longo.websearch;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.net.URI;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Exact normalized observation produced by one backend request.
 *
 * @param sources ordered distinct source observations
 * @param observedAt time the adapter completed the observation
 * @param executionMode provider-reported external-access mode for this occurrence
 * @param providerRequestId optional non-secret provider request identity
 * @param usage optional provider-reported metering for this occurrence
 */
public record WebSearchResponse(List<WebSearchSource> sources, Instant observedAt, WebSearchExecutionMode executionMode,
        Optional<String> providerRequestId, Optional<WebSearchUsage> usage) {
    private static final int MAX_AGGREGATE_CONTENT_CHARACTERS = 4_194_304;

    /**
     * Validates bounded response evidence.
     *
     * @param sources ordered distinct source observations
     * @param observedAt time the adapter completed the observation
     * @param executionMode provider-reported external-access mode for this occurrence
     * @param providerRequestId optional non-secret provider request identity
     * @param usage optional provider-reported metering for this occurrence
     */
    public WebSearchResponse {
        sources = ApiValues.immutableList(sources, "sources");
        if (sources.size() > 100) {
            throw new IllegalArgumentException("sources must contain at most 100 entries");
        }
        Set<URI> urls = new HashSet<>();
        long contentCharacters = 0;
        for (WebSearchSource source : sources) {
            if (!urls.add(source.url())) {
                throw new IllegalArgumentException("sources must not contain duplicate URLs: " + source.url());
            }
            contentCharacters += source.content().map(String::length).orElse(0);
            if (contentCharacters > MAX_AGGREGATE_CONTENT_CHARACTERS) {
                throw new IllegalArgumentException("aggregate source content must not exceed 4194304 characters");
            }
        }
        observedAt = Objects.requireNonNull(observedAt, "observedAt");
        executionMode = Objects.requireNonNull(executionMode, "executionMode");
        providerRequestId = Objects
            .requireNonNull(providerRequestId, "providerRequestId")
            .map(value -> ApiValues.requireText(value, "providerRequestId", 512));
        usage = Objects.requireNonNull(usage, "usage");
    }

    /**
     * Creates a response for an adapter that cannot yet report execution mode or metering.
     *
     * @param sources ordered distinct source observations
     * @param observedAt time the adapter completed the observation
     * @param providerRequestId optional non-secret provider request identity
     */
    public WebSearchResponse(List<WebSearchSource> sources, Instant observedAt, Optional<String> providerRequestId) {
        this(sources, observedAt, WebSearchExecutionMode.UNKNOWN, providerRequestId, Optional.empty());
    }
}
