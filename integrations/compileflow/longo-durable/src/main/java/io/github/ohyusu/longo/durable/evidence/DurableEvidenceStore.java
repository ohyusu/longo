package io.github.ohyusu.longo.durable.evidence;

import java.util.Optional;

/**
 * Host-owned immutable business evidence, scoped to one authorized tenant.
 * A receipt proves an observation, never a Durable control-state transition.
 * Missing receipts do not prove non-execution. All operations must be bounded.
 */
public interface DurableEvidenceStore {
    /**
     * Stores content under its SHA-256; identical writes are idempotent.
     *
     * @param digest the exact content SHA-256
     * @param content the immutable evidence bytes matching the digest
     */
    void put(String digest, byte[] content);

    /**
     * Reads exact content, failing when unavailable. Implementations return detached bytes.
     *
     * @param digest the exact content SHA-256
     * @return a detached copy of the retained evidence bytes
     */
    byte[] get(String digest);

    /**
     * Finds an exact observation receipt, failing on a different request identity.
     *
     * @param runId the owning Agent Run identity
     * @param effectId the stable Effect occurrence identity
     * @param operation the business boundary within the Effect
     * @param requestDigest the exact original request evidence digest
     * @return the original result digest, or empty when no receipt is retained; absence does not prove non-execution
     */
    Optional<String> receipt(String runId, String effectId, String operation, String requestDigest);

    /**
     * Durably confirms one immutable result reference; conflicting confirmations fail.
     *
     * @param runId the owning Agent Run identity
     * @param effectId the stable Effect occurrence identity
     * @param operation the business boundary within the Effect
     * @param requestDigest the exact original request evidence digest
     * @param resultDigest the immutable observed result evidence digest
     */
    void confirm(String runId, String effectId, String operation, String requestDigest, String resultDigest);
}
