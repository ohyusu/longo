package io.github.ohyusu.longo.websearch.evidence;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.websearch.WebAdapterIdentity;
import io.github.ohyusu.longo.websearch.WebPage;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Thread-safe, process-local LRU evidence store with explicit entry and byte bounds.
 */
public final class InMemoryWebEvidenceStore implements WebEvidenceStore {
    private static final int DEFAULT_MAX_ENTRIES = 4_096;
    private static final long DEFAULT_MAX_BYTES = 64L * 1_024 * 1_024;
    private final int maxEntries;
    private final long maxBytes;
    private final LinkedHashMap<Key, WebEvidence> entries = new LinkedHashMap<>(64, 0.75f, true);
    private long retainedBytes;

    /**
     * Creates a store with conservative process-local bounds.
     */
    public InMemoryWebEvidenceStore() {
        this(DEFAULT_MAX_ENTRIES, DEFAULT_MAX_BYTES);
    }

    /**
     * Creates an explicitly bounded process-local store.
     *
     * @param maxEntries maximum retained source observations
     * @param maxBytes maximum approximate retained UTF-8 evidence bytes
     */
    public InMemoryWebEvidenceStore(int maxEntries, long maxBytes) {
        if (maxEntries < 100 || maxEntries > 1_000_000) {
            throw new IllegalArgumentException("maxEntries must be in the interval [100, 1000000]");
        }
        if (maxBytes < 16L * 1_024 * 1_024 || maxBytes > 4L * 1_024 * 1_024 * 1_024) {
            throw new IllegalArgumentException("maxBytes must be in the interval [16 MiB, 4 GiB]");
        }
        this.maxEntries = maxEntries;
        this.maxBytes = maxBytes;
    }

    @Override
    public WebAdapterIdentity identity() {
        return new WebAdapterIdentity("in-memory-web-evidence", "v2:" + maxEntries + ':' + maxBytes);
    }

    @Override
    public synchronized WebEvidence retain(WebEvidence evidence) {
        WebEvidence exact = Objects.requireNonNull(evidence, "evidence");
        Key key = new Key(exact.runId(), exact.ref());
        WebEvidence existing = entries.get(key);
        if (existing != null) {
            if (!sameObservation(existing, exact)) {
                throw new IllegalStateException("A web evidence reference cannot identify different observations");
            }
            return existing;
        }
        long bytes = weight(exact);
        requireFits(bytes);
        entries.put(key, exact);
        retainedBytes += bytes;
        evictOldest();
        return exact;
    }

    private static boolean sameObservation(WebEvidence left, WebEvidence right) {
        // Page enrichment is a separate, first-page-wins operation. Do not
        // trust the public record's supplied digest as a substitute for content.
        return left.ref().equals(right.ref()) && left.runId().equals(right.runId())
                && left.searchCallId().equals(right.searchCallId()) && left.sourceIndex() == right.sourceIndex()
                && left.backend().equals(right.backend()) && left.request().equals(right.request())
                && left.source().equals(right.source()) && left.observedAt().equals(right.observedAt())
                && left.executionMode() == right.executionMode()
                && left.providerRequestId().equals(right.providerRequestId()) && left.usage().equals(right.usage())
                && left.observationSha256().equals(right.observationSha256());
    }

    @Override
    public synchronized Optional<WebEvidence> find(RunId runId, WebEvidenceRef ref) {
        return Optional.ofNullable(entries.get(
                new Key(Objects.requireNonNull(runId, "runId"), Objects.requireNonNull(ref, "ref"))));
    }

    @Override
    public synchronized WebEvidence retainPage(RunId runId, WebEvidenceRef ref, WebPage page) {
        Key key = new Key(Objects.requireNonNull(runId, "runId"), Objects.requireNonNull(ref, "ref"));
        WebEvidence existing = entries.get(key);
        if (existing == null) {
            throw new IllegalArgumentException("Web evidence is not retained in the current run: " + ref);
        }
        if (existing.page().isPresent()) {
            return existing;
        }
        WebEvidence updated = existing.withPage(Objects.requireNonNull(page, "page"));
        long oldWeight = weight(existing);
        long newWeight = weight(updated);
        requireFits(newWeight);
        entries.put(key, updated);
        retainedBytes = Math.addExact(Math.subtractExact(retainedBytes, oldWeight), newWeight);
        evictOldest();
        return updated;
    }

    private void requireFits(long bytes) {
        if (bytes > maxBytes) {
            throw new IllegalStateException("One web evidence item exceeds the configured retention byte bound");
        }
    }

    private void evictOldest() {
        var iterator = entries.entrySet().iterator();
        while ((entries.size() > maxEntries || retainedBytes > maxBytes) && iterator.hasNext()) {
            Map.Entry<Key, WebEvidence> eldest = iterator.next();
            retainedBytes = Math.subtractExact(retainedBytes, weight(eldest.getValue()));
            iterator.remove();
        }
    }

    private static long weight(WebEvidence evidence) {
        // Charge variable text per retained field; equal values need not share storage.
        // The fixed allowance covers bounded scalar state and bookkeeping.
        long bytes = 1_024L + utf8(evidence.ref().value()) + utf8(evidence.runId().value())
                + utf8(evidence.searchCallId().value()) + utf8(evidence.backend().id())
                + utf8(evidence.backend().revision()) + utf8(evidence.request().query())
                + utf8(evidence.source().url().toASCIIString())
                + evidence.source().title().map(InMemoryWebEvidenceStore::utf8).orElse(0L)
                + evidence.source().snippet().map(InMemoryWebEvidenceStore::utf8).orElse(0L)
                + evidence.source().content().map(InMemoryWebEvidenceStore::utf8).orElse(0L)
                + evidence.providerRequestId().map(InMemoryWebEvidenceStore::utf8).orElse(0L)
                + utf8(evidence.observationSha256())
                + evidence.pageContentSha256().map(InMemoryWebEvidenceStore::utf8).orElse(0L);
        for (String domain : evidence.request().allowedDomains()) {
            bytes = Math.addExact(bytes, utf8(domain));
        }
        if (evidence.page().isPresent()) {
            WebPage page = evidence.page().orElseThrow();
            bytes = Math.addExact(bytes, utf8(page.requestedUrl().toASCIIString())
                    + utf8(page.resolvedUrl().toASCIIString()) + utf8(page.mediaType()) + utf8(page.content()));
        }
        return bytes;
    }

    private static long utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    private record Key(RunId runId, WebEvidenceRef ref) {}
}
