package io.github.ohyusu.longo.durable;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import java.time.Instant;
import java.util.Objects;

/**
 * Immutable admission facts for a caller-persisted, recoverable Agent start.
 *
 * <p>The Host atomically retains this value with its input identity before
 * starting the Process. Its evidence reference is a retention root even before
 * the Process exists. This value is not a permanent idempotency key: absence
 * after retention or a storage restore never proves that execution did not occur.</p>
 *
 * @param runId unique occurrence identity, never reused after retention
 * @param acceptedAt frozen budget origin selected by the Host
 * @param deadline frozen business deadline, or null for a Session without an absolute deadline
 * @param bindingDigest exact historical capability binding
 * @param applicationArtifactDigest Host-resolved application and runtime artifact identity
 * @param processDefinitionDigest exact bundled Process source identity
 * @param continuation immutable initial input reference
 */
public record DurableAgentPreparedStart(RunId runId, Instant acceptedAt, Instant deadline, String bindingDigest,
        String applicationArtifactDigest, String processDefinitionDigest, DurableAgentContinuation continuation) {
    /**
     * Validates the immutable admission envelope.
     *
     * @param runId unique occurrence identity matching the initial continuation
     * @param acceptedAt frozen budget origin selected by the Host
     * @param deadline exclusive deadline after admission, or null without an absolute deadline
     * @param bindingDigest exact historical capability binding digest
     * @param applicationArtifactDigest resolved application and runtime artifact digest
     * @param processDefinitionDigest exact bundled Process source digest
     * @param continuation matching initial STEP continuation
     */
    public DurableAgentPreparedStart {
        runId = Objects.requireNonNull(runId, "runId");
        new ProcessRunId(runId.value());
        acceptedAt = Objects.requireNonNull(acceptedAt, "acceptedAt");
        if (deadline != null && !deadline.isAfter(acceptedAt)) {
            throw new IllegalArgumentException("Prepared start deadline must follow its budget origin");
        }
        bindingDigest = EvidenceDigests.require(bindingDigest);
        applicationArtifactDigest = EvidenceDigests.require(applicationArtifactDigest);
        processDefinitionDigest = EvidenceDigests.require(processDefinitionDigest);
        continuation = Objects.requireNonNull(continuation, "continuation");
        if (!continuation.runId().equals(runId.value())
                || !continuation.route().equals(DurableAgentContinuation.Route.STEP.name())) {
            throw new IllegalArgumentException("Prepared start requires the matching initial continuation");
        }
    }
}
