package io.github.ohyusu.longo.websearch.evidence;

import java.util.OptionalLong;
import io.github.ohyusu.longo.api.identity.ExactTextDigests;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.websearch.WebAdapterIdentity;
import io.github.ohyusu.longo.websearch.WebPage;
import io.github.ohyusu.longo.websearch.WebSearchRequest;
import io.github.ohyusu.longo.websearch.WebSearchExecutionMode;
import io.github.ohyusu.longo.websearch.WebSearchSource;
import io.github.ohyusu.longo.websearch.WebSearchUsage;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;

/**
 * Canonical run-scoped evidence for one search source and its first retained page snapshot.
 *
 * @param ref opaque run-scoped evidence reference
 * @param runId owning Agent run
 * @param searchCallId exact Tool call that observed the source
 * @param sourceIndex zero-based result order
 * @param backend search backend identity and revision
 * @param request exact query and constraints
 * @param source normalized source observation
 * @param observedAt time the search observation completed
 * @param executionMode provider-reported external-access mode
 * @param providerRequestId optional provider request identity
 * @param usage optional provider-reported metering
 * @param observationSha256 digest of normalized search evidence
 * @param page optional first retained page snapshot
 * @param pageContentSha256 digest of exact retained page text when present
 */
public record WebEvidence(WebEvidenceRef ref, RunId runId, ToolCallId searchCallId, int sourceIndex,
        WebAdapterIdentity backend, WebSearchRequest request, WebSearchSource source, Instant observedAt,
        WebSearchExecutionMode executionMode, Optional<String> providerRequestId, Optional<WebSearchUsage> usage,
        String observationSha256, Optional<WebPage> page, Optional<String> pageContentSha256) {
    /**
     * Validates digest and scope invariants.
     *
     * @param ref opaque run-scoped evidence reference
     * @param runId owning Agent run
     * @param searchCallId exact Tool call that observed the source
     * @param sourceIndex zero-based result order
     * @param backend search backend identity and revision
     * @param request exact query and constraints
     * @param source normalized source observation
     * @param observedAt time the search observation completed
     * @param executionMode provider-reported external-access mode
     * @param providerRequestId optional provider request identity
     * @param usage optional provider-reported metering
     * @param observationSha256 digest of normalized search evidence
     * @param page optional first retained page snapshot
     * @param pageContentSha256 digest of exact retained page text when present
     */
    public WebEvidence {
        ref = Objects.requireNonNull(ref, "ref");
        runId = Objects.requireNonNull(runId, "runId");
        searchCallId = Objects.requireNonNull(searchCallId, "searchCallId");
        if (sourceIndex < 0 || sourceIndex >= 100) {
            throw new IllegalArgumentException("sourceIndex must be in the interval [0, 99]");
        }
        backend = Objects.requireNonNull(backend, "backend");
        request = Objects.requireNonNull(request, "request");
        source = Objects.requireNonNull(source, "source");
        observedAt = Objects.requireNonNull(observedAt, "observedAt");
        executionMode = Objects.requireNonNull(executionMode, "executionMode");
        providerRequestId = Objects.requireNonNull(providerRequestId, "providerRequestId");
        usage = Objects.requireNonNull(usage, "usage");
        observationSha256 = digest(observationSha256, "observationSha256");
        page = Objects.requireNonNull(page, "page");
        pageContentSha256 = Objects
            .requireNonNull(pageContentSha256, "pageContentSha256")
            .map(value -> digest(value, "pageContentSha256"));
        if (page.isPresent() != pageContentSha256.isPresent()) {
            throw new IllegalArgumentException("page and pageContentSha256 must be present together");
        }
        if (page.isPresent()) {
            if (!page.orElseThrow().requestedUrl().equals(source.url())) {
                throw new IllegalArgumentException("page requestedUrl must equal the observed source URL");
            }
            String actual = sha256(page.orElseThrow().content());
            if (!actual.equals(pageContentSha256.orElseThrow())) {
                throw new IllegalArgumentException("pageContentSha256 must match the retained page content");
            }
        }
    }

    /**
     * Creates canonical source evidence and its deterministic opaque reference.
     *
     * @param runId owning run
     * @param searchCallId exact search call
     * @param sourceIndex result order
     * @param backend backend identity
     * @param request exact request
     * @param source normalized source
     * @param observedAt observation time
     * @param executionMode provider-reported external-access mode
     * @param providerRequestId optional provider request identity
     * @param usage optional provider-reported metering
     * @return canonical evidence without a page snapshot
     */
    public static WebEvidence observed(RunId runId, ToolCallId searchCallId, int sourceIndex, WebAdapterIdentity backend,
            WebSearchRequest request, WebSearchSource source, Instant observedAt, WebSearchExecutionMode executionMode,
            Optional<String> providerRequestId, Optional<WebSearchUsage> usage) {
        String observationDigest =
                observationDigest(backend, request, source, observedAt, executionMode, providerRequestId, usage);
        DigestBuilder reference = new DigestBuilder();
        reference.add("web-evidence-ref-v1");
        reference.add(runId.value());
        reference.add(searchCallId.value());
        reference.add(Integer.toString(sourceIndex));
        reference.add(observationDigest);
        WebEvidenceRef ref = new WebEvidenceRef("web_" + reference.finish());
        return new WebEvidence(ref, runId, searchCallId, sourceIndex, backend, request, source, observedAt,
                executionMode, providerRequestId, usage, observationDigest, Optional.empty(), Optional.empty());
    }

    /**
     * Returns this evidence with the first exact page snapshot attached.
     *
     * @param value retrieved page matching the observed source URL
     * @return new canonical evidence
     */
    public WebEvidence withPage(WebPage value) {
        WebPage exact = Objects.requireNonNull(value, "value");
        return new WebEvidence(ref, runId, searchCallId, sourceIndex, backend, request, source, observedAt,
                executionMode, providerRequestId, usage, observationSha256, Optional.of(exact),
                Optional.of(sha256(exact.content())));
    }

    private static String observationDigest(WebAdapterIdentity backend, WebSearchRequest request, WebSearchSource source,
            Instant observedAt, WebSearchExecutionMode executionMode, Optional<String> providerRequestId,
            Optional<WebSearchUsage> usage) {
        DigestBuilder digest = new DigestBuilder();
        digest.add("web-search-observation-v2");
        digest.add(backend.id());
        digest.add(backend.revision());
        digest.add(request.query());
        digest.add(Integer.toString(request.maxResults()));
        digest.add(Integer.toString(request.allowedDomains().size()));
        request.allowedDomains().forEach(digest::add);
        digest.addOptional(request.publishedAfter().map(Instant::toString));
        digest.add(source.url().toASCIIString());
        digest.addOptional(source.title());
        digest.addOptional(source.snippet());
        digest.addOptional(source.publishedAt().map(Instant::toString));
        digest.addOptional(source.content());
        digest.add(observedAt.toString());
        digest.add(executionMode.name());
        digest.addOptional(providerRequestId);
        digest.add(Boolean.toString(usage.isPresent()));
        if (usage.isPresent()) {
            WebSearchUsage exact = usage.orElseThrow();
            digest.add(optionalLong(exact.providerSearchRequests()));
            digest.add(optionalLong(exact.inputTokens()));
            digest.add(optionalLong(exact.outputTokens()));
            digest.add(optionalLong(exact.cacheReadTokens()));
        }
        return digest.finish();
    }

    private static String optionalLong(OptionalLong value) {
        return value.isPresent() ? Long.toString(value.getAsLong()) : "";
    }

    private static String sha256(String value) {
        DigestBuilder digest = new DigestBuilder();
        digest.add(value);
        return digest.finish();
    }

    private static String digest(String value, String name) {
        Objects.requireNonNull(value, name);
        if (!value.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException(name + " must be a lowercase SHA-256 value");
        }
        return value;
    }

    private static final class DigestBuilder {
        private final MessageDigest digest;

        private DigestBuilder() {
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 is unavailable", impossible);
            }
        }

        private void add(String value) {
            ExactTextDigests.updateFramed(digest, value);
        }

        private void addOptional(Optional<String> value) {
            add(Boolean.toString(value.isPresent()));
            value.ifPresent(this::add);
        }

        private String finish() {
            return HexFormat.of().formatHex(digest.digest());
        }
    }
}
