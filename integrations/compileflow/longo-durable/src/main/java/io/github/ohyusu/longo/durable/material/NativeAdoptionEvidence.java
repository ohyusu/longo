package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/**
 * Application adoption of a committed Wait outcome for an exact prepared request.
 * CALL_ACK cannot be represented as an ApprovalFact source; notification coordinates are transport provenance.
 * @hidden
 */
public record NativeAdoptionEvidence(CommandRef commandRef, InteractionRef interactionRef, RunRef runRef,
        String sourceRef, String requestRef, String preparedCallRef, String decisionRef, String waitId,
        long waitOccurrenceSequence, String originalObservationRef, Instant observedAt, String observedResultDigest, long deliverySeqAtCut,
        AuthorityCut observedCut, Instant projectedAt) implements Material {
    public static final String SCHEMA = "cfa.interaction-adoption/1";
    private static final String ADOPTION_KIND = "PREPARED_REQUEST_OUTCOME";
    private static final String FACT_SOURCE = "CFA_WAIT_OUTCOME_ADOPTION";

    /**
     * Validates native tool-approval adoption evidence and requires matching command, Interaction and cut scopes.
     *
     * @param commandRef original response command
     * @param interactionRef Interaction whose native Wait result was adopted
     * @param runRef original native Run and transaction domain
     * @param sourceRef digest of the original Interaction source
     * @param requestRef digest of the retained approval request
     * @param preparedCallRef digest of the exact prepared business call
     * @param decisionRef digest of the adopted approval decision
     * @param waitId exact native Wait identity
     * @param originalObservationRef digest of the retained original native observation
     * @param waitOccurrenceSequence original notification sequence, retained only as transport provenance
     * @param observedAt first retained application observation time, never a native completion timestamp
     * @param observedResultDigest digest of the observed native Wait result
     * @param deliverySeqAtCut positive native delivery sequence at the observation cut
     * @param observedCut retained authority observation cut in the command scope
     * @param projectedAt retained Session projection time at microsecond precision
     */
    public NativeAdoptionEvidence {
        Objects.requireNonNull(commandRef, "commandRef");
        Objects.requireNonNull(interactionRef, "interactionRef");
        Objects.requireNonNull(runRef, "runRef");
        sourceRef = WireScalars.digest(sourceRef, "sourceRef");
        requestRef = WireScalars.digest(requestRef, "requestRef");
        preparedCallRef = WireScalars.digest(preparedCallRef, "preparedCallRef");
        decisionRef = WireScalars.digest(decisionRef, "decisionRef");
        waitId = WireScalars.opaqueRef(waitId, "waitId");
        originalObservationRef = WireScalars.digest(originalObservationRef, "originalObservationRef");
        waitOccurrenceSequence = WireScalars.positiveCount(waitOccurrenceSequence, "waitOccurrenceSequence");
        observedAt = MaterialValues.instant(observedAt);
        observedResultDigest = WireScalars.digest(observedResultDigest, "observedResultDigest");
        deliverySeqAtCut = WireScalars.positiveCount(deliverySeqAtCut, "deliverySeqAtCut");
        Objects.requireNonNull(observedCut, "observedCut");
        projectedAt = MaterialValues.instant(projectedAt);
        MaterialValues.same(commandRef.scope(), interactionRef.turnRef().sessionRef().scope(), "response scope");
        MaterialValues.same(commandRef.scope(), observedCut.scope(), "authority cut scope");
    }

    public String schema() {
        return SCHEMA;
    }

    public String adoptionKind() {
        return ADOPTION_KIND;
    }

    public String factSource() {
        return FACT_SOURCE;
    }

    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    /**
     * Decodes original native Wait adoption evidence.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated adoption associations; the original observation source still requires authentication
     */
    public static NativeAdoptionEvidence read(byte[] bytes) {
        return MaterialValues.read(bytes, null, NativeAdoptionEvidence::from);
    }

    /**
     * Decodes original native Wait adoption evidence and optionally verifies the material digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param digest expected canonical digest reference, or null to omit comparison
     * @return validated adoption associations; the original observation source still requires authentication
     */
    public static NativeAdoptionEvidence read(byte[] bytes, String digest) {
        return MaterialValues.read(bytes, digest, NativeAdoptionEvidence::from);
    }

    static NativeAdoptionEvidence from(RawJsonValue value) {
        Set<String> names = Set.of("schema", "commandRef", "interactionRef", "runRef", "sourceRef", "requestRef",
                "preparedCallRef", "decisionRef", "waitId", "adoptionKind", "factSource", "originalObservationRef",
                "observedAt", "waitOccurrenceSequence", "observedResultDigest", "deliverySeqAtCut", "observedCut",
                "projectedAt");
        var f = MaterialValues.object(value, names);
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        MaterialValues.same(ADOPTION_KIND, MaterialValues.string(f.get("adoptionKind")), "adoptionKind");
        MaterialValues.same(FACT_SOURCE, MaterialValues.string(f.get("factSource")), "factSource");
        return new NativeAdoptionEvidence(MaterialValues.commandRef(f.get("commandRef")),
                MaterialValues.interactionRef(f.get("interactionRef")), RunRef.from(f.get("runRef")),
                MaterialValues.string(f.get("sourceRef")), MaterialValues.string(f.get("requestRef")),
                MaterialValues.string(f.get("preparedCallRef")), MaterialValues.string(f.get("decisionRef")),
                MaterialValues.string(f.get("waitId")), WireScalars.parsePositiveCount(MaterialValues.string(f.get("waitOccurrenceSequence")), "waitOccurrenceSequence"),
                MaterialValues.string(f.get("originalObservationRef")), WireScalars.parseMicroInstant(MaterialValues.string(f.get("observedAt"))), MaterialValues.string(f.get("observedResultDigest")),
                WireScalars.parsePositiveCount(MaterialValues.string(f.get("deliverySeqAtCut")), "deliverySeqAtCut"),
                AuthorityCut.from(f.get("observedCut")),
                WireScalars.parseMicroInstant(MaterialValues.string(f.get("projectedAt"))));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "commandRef", commandRef, "interactionRef", interactionRef,
                "runRef", runRef, "sourceRef", sourceRef, "requestRef", requestRef, "preparedCallRef", preparedCallRef,
                "decisionRef", decisionRef, "waitId", waitId, "adoptionKind", adoptionKind(), "factSource", factSource(),
                "waitOccurrenceSequence", waitOccurrenceSequence, "originalObservationRef", originalObservationRef, "observedAt", observedAt, "observedResultDigest",
                observedResultDigest, "deliverySeqAtCut", deliverySeqAtCut,
                "observedCut", observedCut, "projectedAt", projectedAt);
    }

    @Override
    public String toString() {
        return "NativeAdoptionEvidence[redacted]";
    }
}
