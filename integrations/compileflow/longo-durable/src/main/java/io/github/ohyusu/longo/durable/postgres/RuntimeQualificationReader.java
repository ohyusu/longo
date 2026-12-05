package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.material.RuntimeCompatibility;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Read-only trusted qualification input; material syntax alone never grants admission.
 * @hidden
 */
public interface RuntimeQualificationReader {
    /**
     * Requires an active trusted qualification for the exact publication and actual runtime.
     * @param releaseRef digest of the publication to execute
     * @param actualDescriptorRef digest of the measured runtime descriptor
     * @param compatibilityRef digest of the original qualification record
     * @return the verified compatibility record, supporting bytes, and observed registry revision
     * @throws IllegalStateException if qualification is unavailable, inactive, or inconsistent
     */
    QualifiedRuntime requireActive(String releaseRef, String actualDescriptorRef, String compatibilityRef);

    /**
     * A qualification observation with defensively copied supporting bytes.
     * Construction checks structure; the reader owns the trust decision.
     * @param compatibility qualification record selected by the trusted reader
     * @param evidence supporting immutable content indexed by digest
     * @param registryRevision positive revision of the registry snapshot used for the decision
     */
    record QualifiedRuntime(RuntimeCompatibility compatibility, Map<String, byte[]> evidence, long registryRevision) {
        /**
         * Copies the evidence and requires a positive observed registry revision.
         * @param compatibility qualification record selected by the trusted reader
         * @param evidence supporting immutable content indexed by digest
         * @param registryRevision positive revision of the registry snapshot used for the decision
         */
        public QualifiedRuntime {
            Objects.requireNonNull(compatibility);
            evidence = copy(evidence);
            if (registryRevision < 1) throw new IllegalArgumentException("Qualification revision must be positive");
        }
        /**
         * Returns an isolated copy of the supporting evidence.
         * @return an immutable map containing fresh copies of each byte array
         */
        @Override public Map<String, byte[]> evidence() { return copy(evidence); }
        private static Map<String, byte[]> copy(Map<String, byte[]> input) {
            Map<String, byte[]> out = new LinkedHashMap<>();
            Objects.requireNonNull(input).forEach((key, value) -> out.put(Objects.requireNonNull(key), value.clone()));
            return Map.copyOf(out);
        }
        @Override public String toString() { return "QualifiedRuntime[redacted]"; }
    }
}
