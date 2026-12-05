package io.github.ohyusu.longo.harness.step;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.wire.MemoryCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.harness.context.ContextSummaryCandidate;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Original owner-selected Context operation references, never permission inferred from message metadata.
 * Material references correlate retained facts; this value does not resolve or authorize them.
 */
public record ContextOperationEvidence(Kind kind, CommandRef operation, String candidateMaterialRef, String sourceManifestRef,
        long contextRevision, MessageId projectedMessageId, String projectedMessageDigest,
        List<String> sourceMessageDigests) {
    /** Preparation kind selected by the original owner for this projection. */
    public enum Kind {
        /** An accounted summary of an exact original source prefix. */
        SUMMARY,
        /** An exact selection from authorized retrieval sources. */
        RETRIEVAL
    }

    /**
     * Copies and validates structural references for an original owner-selected Context operation.
     * These identities correlate retained material; they do not resolve it or grant use authority.
     *
     * @param kind selected preparation kind
     * @param operation original preparation command
     * @param candidateMaterialRef digest of the original candidate material
     * @param sourceManifestRef digest of the original source manifest
     * @param contextRevision positive Context revision of the selection
     * @param projectedMessageId identity of the exact projected message
     * @param projectedMessageDigest digest of that projected message
     * @param sourceMessageDigests distinct source-message digests within the absolute conversation bound; a summary requires at least two
     * @throws IllegalArgumentException if a digest, revision, or bounded source-prefix constraint is invalid
     */
    public ContextOperationEvidence {
        Objects.requireNonNull(kind, "kind");
        Objects.requireNonNull(operation, "operation");
        candidateMaterialRef = WireScalars.digest(candidateMaterialRef, "candidateMaterialRef");
        sourceManifestRef = WireScalars.digest(sourceManifestRef, "sourceManifestRef");
        WireScalars.positiveCount(contextRevision, "contextRevision");
        Objects.requireNonNull(projectedMessageId, "projectedMessageId");
        projectedMessageDigest = WireScalars.digest(projectedMessageDigest, "projectedMessageDigest");
        sourceMessageDigests = List.copyOf(sourceMessageDigests);
        if ((kind == Kind.SUMMARY && sourceMessageDigests.size() < 2)
                || sourceMessageDigests.size() > HarnessStepContext.ABSOLUTE_MAX_CONVERSATION_MESSAGES
                || new HashSet<>(sourceMessageDigests).size() != sourceMessageDigests.size()) {
            throw new IllegalArgumentException("Context operation source prefix is outside its distinct bounded range");
        }
        sourceMessageDigests.forEach(value -> WireScalars.digest(value, "sourceMessageDigest"));
    }

    /**
     * Creates exact summary shape bindings through the first-party owner bridge.
     * The caller remains responsible for the original receipt and selection authority.
     * This factory accepts an already selected internal candidate; the record's
     * immutable evidence fields remain available for public observation.
     *
     * @param operation original summary preparation command
     * @param candidateMaterialRef digest of the original summary candidate material
     * @param sourceManifestRef digest of the original source manifest
     * @param contextRevision positive Context selection revision
     * @param projectedMessageId identity assigned to the original projected summary message
     * @param candidate original selected summary with its exact source-message digests
     * @return structural SUMMARY evidence matching the candidate and projected message
     * @hidden
     */
    public static ContextOperationEvidence of(CommandRef operation, String candidateMaterialRef,
            String sourceManifestRef, long contextRevision, MessageId projectedMessageId,
            ContextSummaryCandidate candidate) {
        Objects.requireNonNull(candidate, "candidate");
        return new ContextOperationEvidence(Kind.SUMMARY, operation, candidateMaterialRef, sourceManifestRef, contextRevision,
                projectedMessageId, SourceMessageDigests.messageDigest(
                        AgentMessage.context(projectedMessageId, candidate.summary(), Map.of())),
                candidate.sourceMessageDigests());
    }

    /** {@return bounded canonical fields included in the actual Step source digest} */
    public Map<String, Object> fields() {
        return Map.of("kind", kind.name(), "operation", MemoryCodec.command(operation), "candidateMaterialRef", candidateMaterialRef,
                "sourceManifestRef", sourceManifestRef, "contextRevision", Long.toString(contextRevision),
                "projectedMessageId", projectedMessageId.value(), "projectedMessageDigest", projectedMessageDigest,
                "sourceMessageDigests", sourceMessageDigests);
    }
}
