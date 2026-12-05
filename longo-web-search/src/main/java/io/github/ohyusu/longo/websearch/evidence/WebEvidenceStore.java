package io.github.ohyusu.longo.websearch.evidence;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.websearch.WebAdapterIdentity;
import io.github.ohyusu.longo.websearch.WebPage;
import java.util.Optional;

/**
 * Bounded owner of run-scoped canonical web evidence.
 *
 * <p>Implementations must never resolve a reference across runs. Attaching a page is first-writer-wins:
 * later retrievals return the already retained exact snapshot instead of rewriting evidence.</p>
 */
public interface WebEvidenceStore {
    /**
     * @return immutable retention implementation identity and executable revision
     */
    WebAdapterIdentity identity();

    /**
     * Retains one source observation idempotently.
     *
     * @param evidence canonical source evidence
     * @return retained evidence
     */
    WebEvidence retain(WebEvidence evidence);

    /**
     * Resolves evidence only inside its owning run.
     *
     * @param runId current run
     * @param ref opaque reference
     * @return retained evidence when still available
     */
    Optional<WebEvidence> find(RunId runId, WebEvidenceRef ref);

    /**
     * Retains the first exact page snapshot for an existing source.
     *
     * @param runId current run
     * @param ref source reference
     * @param page exact fetched page
     * @return evidence carrying the authoritative first snapshot
     */
    WebEvidence retainPage(RunId runId, WebEvidenceRef ref, WebPage page);
}
