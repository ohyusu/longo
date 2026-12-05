package io.github.ohyusu.longo.governance.attestation;

import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.Map;

/**
 * Immutable semantic digest committed before an external model boundary.
 */
public record StepAttestation(String kind, String digest, Map<String, String> metadata) {
    /**
     * @param kind stable attestation kind identifying the semantic projection
     * @param digest lowercase SHA-256 digest of that projection
     * @param metadata bounded evidence describing the projection implementation
     */
    public StepAttestation {
        kind = ApiValues.requireText(kind, "kind", 128);
        if (digest == null || !digest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("digest must be lowercase SHA-256");
        }
        metadata = ApiValues.immutableStringMap(metadata, "metadata", 64, 240, 8_192, 48_000);
    }
}
