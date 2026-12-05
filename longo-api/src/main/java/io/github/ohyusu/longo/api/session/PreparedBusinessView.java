package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.Objects;

/**
 * Authorized disclosure of the exact original business proposal. Approval targets preparedCallRef.
 * The resource, stable business key and exact final JSON are shown together; this value grants no access.
 */
public record PreparedBusinessView(InteractionRef interactionRef, long interactionRevision, String preparedCallRef,
        Implementation implementation, Target target, String businessScope, String businessKey,
        String intentDigest, String finalInput, Instant callExpiresAt, Instant approvalDeadline)
        implements PreparedOperationView {
    /** Wire schema of the prepared business disclosure. */
    public static final String SCHEMA = "cfa.prepared-business-view/1";
    /** Discriminator for a queryable business write. */
    public static final String KIND = "BUSINESS_QUERYABLE_WRITE";
    /** Recovery queries the original permanent receipt; it does not authorize a new write. */
    public static final String RECOVERY_KIND = "QUERY_ORIGINAL_PERMANENT_RECEIPT";
    /**
     * Validates the original proposal identities, bounded input and approval lifetime.
     *
     * @param interactionRef original interaction identity
     * @param interactionRevision positive interaction revision
     * @param preparedCallRef digest of the prepared call
     * @param implementation exact captured implementation identities
     * @param target exact business resource identity
     * @param businessScope exact business scope key
     * @param businessKey stable key of the original business operation
     * @param intentDigest digest of the original business intent
     * @param finalInput exact final JSON input, bounded to 32 KiB in UTF-8
     * @param callExpiresAt expiry of the original intent
     * @param approvalDeadline approval deadline no later than the intent expiry
     */
    public PreparedBusinessView {
        Objects.requireNonNull(interactionRef); WireScalars.positiveCount(interactionRevision, "interactionRevision");
        preparedCallRef = WireScalars.digest(preparedCallRef, "preparedCallRef");
        Objects.requireNonNull(implementation); Objects.requireNonNull(target);
        businessScope = exactKey(businessScope, "businessScope");
        businessKey = exactKey(businessKey, "businessKey");
        intentDigest = WireScalars.digest(intentDigest, "intentDigest");
        finalInput = WireScalars.unicode(finalInput, "finalInput", 32_768);
        if (finalInput.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 32_768)
            throw new IllegalArgumentException("Business input exceeds 32 KiB");
        WireScalars.microInstant(Objects.requireNonNull(callExpiresAt));
        WireScalars.microInstant(Objects.requireNonNull(approvalDeadline));
        if (approvalDeadline.isAfter(callExpiresAt)) throw new IllegalArgumentException("Approval outlives business intent");
    }
    private static String exactKey(String value, String name) {
        String exact = WireScalars.unicode(value, name, 256);
        if (exact.isBlank() || exact.length() > 256 || exact.indexOf('\0') >= 0) throw new IllegalArgumentException("Invalid exact business key");
        return exact;
    }
    /**
     * Exact implementation identities captured with the prepared business call.
     *
     * @param releaseRef digest of the selected release
     * @param toolBindingId opaque tool binding identity
     * @param implementationArtifactRef digest of the implementation artifact
     * @param implementationEntrypoint declared implementation entrypoint
     * @param implementationAbi opaque implementation ABI identity
     */
    public record Implementation(String releaseRef, String toolBindingId, String implementationArtifactRef,
            String implementationEntrypoint, String implementationAbi) {
        /**
         * Validates the frozen implementation reference fields.
         *
         * @param releaseRef digest of the selected release
         * @param toolBindingId opaque tool binding identity
         * @param implementationArtifactRef digest of the implementation artifact
         * @param implementationEntrypoint declared implementation entrypoint
         * @param implementationAbi opaque implementation ABI identity
         */
        public Implementation {
            releaseRef = WireScalars.digest(releaseRef, "releaseRef");
            toolBindingId = WireScalars.opaqueRef(toolBindingId, "toolBindingId");
            implementationArtifactRef = WireScalars.digest(implementationArtifactRef, "implementationArtifactRef");
            implementationEntrypoint = ApiValues.requireText(implementationEntrypoint, "implementationEntrypoint", 512);
            implementationAbi = WireScalars.opaqueRef(implementationAbi, "implementationAbi");
        }
        @Override public String toString() { return "Implementation[redacted]"; }
    }
    /**
     * Exact resource identity to which the original proposal is addressed.
     *
     * @param authorityId owning authority identity
     * @param tenantId tenant identity
     * @param applicationId application identity
     * @param accountId account identity
     * @param namespace resource namespace
     * @param kind resource kind
     * @param resourceId resource identity
     */
    public record Target(String authorityId, String tenantId, String applicationId, String accountId,
            String namespace, String kind, String resourceId) {
        /**
         * Validates each opaque component of the exact target identity.
         *
         * @param authorityId owning authority identity
         * @param tenantId tenant identity
         * @param applicationId application identity
         * @param accountId account identity
         * @param namespace resource namespace
         * @param kind resource kind
         * @param resourceId resource identity
         */
        public Target {
            authorityId = WireScalars.opaqueRef(authorityId, "authorityId");
            tenantId = WireScalars.opaqueRef(tenantId, "tenantId");
            applicationId = WireScalars.opaqueRef(applicationId, "applicationId");
            accountId = WireScalars.opaqueRef(accountId, "accountId");
            namespace = WireScalars.opaqueRef(namespace, "namespace");
            kind = WireScalars.opaqueRef(kind, "kind");
            resourceId = WireScalars.opaqueRef(resourceId, "resourceId");
        }
        @Override public String toString() { return "Target[redacted]"; }
    }
    @Override public String toString() { return "PreparedBusinessView[redacted]"; }
}
