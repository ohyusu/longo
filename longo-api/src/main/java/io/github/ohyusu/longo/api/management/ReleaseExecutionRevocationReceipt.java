package io.github.ohyusu.longo.api.management;

import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.Objects;

/** Original permanent revocation result. It does not undo prior adoption or prove remote work stopped. */
public record ReleaseExecutionRevocationReceipt(String domainRef, String commandId, String commandKey,
        IntentActor actor, String intentDigest, Instant acceptedAt, String resultRef, Result result)
        implements ManagementReceipt {
    /**
     * Wire schema identifier for this original management-command receipt variant.
     */
    public static final String SCHEMA = "compileflow-agent.release-execution-revocation-receipt/v1";
    /**
     * Validates the original revocation command and result references without reapplying the command.
     * The value retains an original result; it does not undo prior work or prove physical stopping.
     *
     * @param domainRef management authority domain
     * @param commandId original admitted command identity
     * @param commandKey original caller-selected key in that domain
     * @param actor non-null actor recorded by the original authority
     * @param intentDigest digest of the exact original intent
     * @param acceptedAt original microsecond-aligned acceptance instant
     * @param resultRef digest identifying the retained original result
     * @param result non-null exact release execution-revocation result
     * @throws NullPointerException if a required value is null
     * @throws IllegalArgumentException if an identifier, digest or instant is malformed
     */
    public ReleaseExecutionRevocationReceipt {
        domainRef = ManagementValues.domain(domainRef);
        commandId = WireScalars.opaqueRef(commandId, "commandId");
        commandKey = ManagementValues.commandKey(commandKey);
        actor = Objects.requireNonNull(actor, "actor");
        intentDigest = WireScalars.digest(intentDigest, "intentDigest");
        acceptedAt = Objects.requireNonNull(acceptedAt, "acceptedAt");
        WireScalars.microInstant(acceptedAt);
        resultRef = WireScalars.digest(resultRef, "resultRef");
        result = Objects.requireNonNull(result, "result");
    }
    @Override public String schema() { return SCHEMA; }
    @Override public String toString() { return "ReleaseExecutionRevocationReceipt[redacted]"; }

    /** Closed revocation result; subjectRef is minted by authority from the exact retained Release subject. */
    public record Result(String releaseRef, long executionRevision, String subjectRef) {
        /**
         * Closed wire discriminator for permanent exact-Release execution revocation.
         */
        public static final String KIND = "RELEASE_EXECUTION_REVOKED";
        /**
         * Validates the exact Release, positive execution-facet revision and authority-minted subject digest.
         *
         * @param releaseRef digest of the revoked Release
         * @param executionRevision positive revision recording permanent execution revocation
         * @param subjectRef digest of the exact retained Release subject minted by the authority
         * @throws IllegalArgumentException if a digest or revision is invalid
         */
        public Result {
            releaseRef = WireScalars.digest(releaseRef, "releaseRef");
            WireScalars.positiveCount(executionRevision, "executionRevision");
            subjectRef = WireScalars.digest(subjectRef, "subjectRef");
        }
        @Override public String toString() { return "ReleaseExecutionRevocationResult[redacted]"; }
    }
}
