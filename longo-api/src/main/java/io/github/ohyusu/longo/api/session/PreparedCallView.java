package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.time.Instant;
import java.util.Objects;

/**
 * Exact public structural view of one prepared PostgreSQL refund call.
 *
 * <p>This unstable first-party value represents only the PG_REFUND_EXACT
 * branch. It checks local relationships, not the view's actual association
 * with a PreparedCall, Interaction, Release, credentials or current authority.
 * Approval still refers to the original preparedCallRef, never the digest of
 * this view. All required information must be authorized for disclosure by
 * the producer; this value neither redacts nor grants access to that data.</p>
 */
public final class PreparedCallView implements PreparedOperationView {
    private final InteractionRef interactionRef;
    private final long interactionRevision;
    private final String preparedCallRef;
    private final Implementation implementation;
    private final TargetResource resource;
    private final RefundParameters finalParameters;
    private final Operation operation;
    private final Instant callExpiresAt;
    private final Instant approvalDeadline;

    private PreparedCallView(InteractionRef interactionRef, long interactionRevision, String preparedCallRef,
            Implementation implementation, TargetResource resource, RefundParameters finalParameters,
            Operation operation, Instant callExpiresAt, Instant approvalDeadline) {
        this.interactionRef = Objects.requireNonNull(interactionRef, "interactionRef");
        this.interactionRevision = WireScalars.positiveCount(interactionRevision, "interactionRevision");
        this.preparedCallRef = WireScalars.digest(preparedCallRef, "preparedCallRef");
        this.implementation = Objects.requireNonNull(implementation, "implementation");
        this.resource = Objects.requireNonNull(resource, "resource");
        this.finalParameters = Objects.requireNonNull(finalParameters, "finalParameters");
        this.operation = Objects.requireNonNull(operation, "operation");
        this.callExpiresAt = Objects.requireNonNull(callExpiresAt, "callExpiresAt");
        this.approvalDeadline = Objects.requireNonNull(approvalDeadline, "approvalDeadline");
        WireScalars.microInstant(callExpiresAt);
        WireScalars.microInstant(approvalDeadline);
        if (approvalDeadline.isAfter(callExpiresAt)) {
            throw new IllegalArgumentException("Approval deadline must not exceed call expiry");
        }
        if (!resource.resourceId().equals(finalParameters.orderId())) {
            throw new IllegalArgumentException("Target resource must match the final order");
        }
        BusinessKey identity = operation.identity();
        if (!resource.targetAuthorityId().equals(identity.targetAuthorityId())
                || !resource.tenantId().equals(identity.tenantId())
                || !resource.applicationId().equals(identity.applicationId())) {
            throw new IllegalArgumentException("Target and operation authority domains must match");
        }
        // Resource and operation namespaces have independent meanings.
    }

    /**
     * Creates the closed PG_REFUND_EXACT view without verifying external facts.
     *
     * @param interactionRef complete Interaction identity including scope
     * @param interactionRevision positive Interaction revision
     * @param preparedCallRef digest of the original PreparedCall being approved
     * @param implementation exact six-field implementation projection
     * @param resource final ORDER target
     * @param finalParameters exact CNY refund parameters
     * @param operation original business identity and intent digest
     * @param callExpiresAt strict microsecond call expiry
     * @param approvalDeadline strict microsecond deadline no later than call expiry
     * @return immutable structural view with WRITE and permanent-receipt recovery semantics
     */
    public static PreparedCallView pgRefundExact(InteractionRef interactionRef, long interactionRevision,
            String preparedCallRef, Implementation implementation, TargetResource resource,
            RefundParameters finalParameters, Operation operation, Instant callExpiresAt, Instant approvalDeadline) {
        return new PreparedCallView(interactionRef, interactionRevision, preparedCallRef, implementation, resource,
                finalParameters, operation, callExpiresAt, approvalDeadline);
    }

    /**
     * Returns the complete Interaction identity to which this disclosure refers.
     *
     * @return the complete Interaction identity to which this disclosure refers
     */
    public InteractionRef interactionRef() {
        return interactionRef;
    }

    /**
     * Returns the positive Interaction revision declared by this disclosure.
     *
     * @return the positive Interaction revision declared by this disclosure
     */
    public long interactionRevision() {
        return interactionRevision;
    }

    /**
     * Returns the original prepared-call digest targeted by approval.
     *
     * @return the original prepared-call digest targeted by approval
     */
    public String preparedCallRef() {
        return preparedCallRef;
    }

    /**
     * Returns the exact Release and tool implementation projection.
     *
     * @return the exact Release and tool implementation projection
     */
    public Implementation implementation() {
        return implementation;
    }

    /**
     * Returns the final ORDER resource target and its authority domain.
     *
     * @return the final ORDER resource target and its authority domain
     */
    public TargetResource resource() {
        return resource;
    }

    /**
     * Returns the exact CNY refund amount and optimistic order version.
     *
     * @return the exact CNY refund amount and optimistic order version
     */
    public RefundParameters finalParameters() {
        return finalParameters;
    }

    /**
     * Returns the original business identity and semantic intent digest.
     *
     * @return the original business identity and semantic intent digest
     */
    public Operation operation() {
        return operation;
    }

    /**
     * Returns the exact microsecond expiry of the prepared call.
     *
     * @return the exact microsecond expiry of the prepared call
     */
    public Instant callExpiresAt() {
        return callExpiresAt;
    }

    /**
     * Returns the exact approval deadline, no later than call expiry.
     *
     * @return the exact approval deadline, no later than call expiry
     */
    public Instant approvalDeadline() {
        return approvalDeadline;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof PreparedCallView that && interactionRef.equals(that.interactionRef)
                && interactionRevision == that.interactionRevision && preparedCallRef.equals(that.preparedCallRef)
                && implementation.equals(that.implementation) && resource.equals(that.resource)
                && finalParameters.equals(that.finalParameters) && operation.equals(that.operation)
                && callExpiresAt.equals(that.callExpiresAt) && approvalDeadline.equals(that.approvalDeadline);
    }

    @Override
    public int hashCode() {
        return Objects.hash(interactionRef, interactionRevision, preparedCallRef, implementation, resource,
                finalParameters, operation, callExpiresAt, approvalDeadline);
    }

    @Override
    public String toString() {
        return "PreparedCallView[redacted]";
    }

    /**
     * Exact implementation projection; the writer flattens these six fields.
     */
    public static final class Implementation {
        private final String releaseRef;
        private final String toolBindingId;
        private final String implementationArtifactRef;
        private final String implementationEntrypoint;
        private final String implementationAbi;
        private final String sqlTemplateRef;

        private Implementation(String releaseRef, String toolBindingId, String implementationArtifactRef,
                String implementationEntrypoint, String implementationAbi, String sqlTemplateRef) {
            this.releaseRef = WireScalars.digest(releaseRef, "releaseRef");
            this.toolBindingId = WireScalars.opaqueRef(toolBindingId, "toolBindingId");
            this.implementationArtifactRef = WireScalars.digest(implementationArtifactRef, "implementationArtifactRef");
            this.implementationEntrypoint = entrypoint(implementationEntrypoint);
            this.implementationAbi = WireScalars.opaqueRef(implementationAbi, "implementationAbi");
            this.sqlTemplateRef = WireScalars.digest(sqlTemplateRef, "sqlTemplateRef");
        }

        /**
         * Declares the exact implementation projection without loading its artifact or validating deployment authority.
         *
         * @param releaseRef the digest identifying the selected Release
         * @param toolBindingId the opaque binding identifying the tool within that Release
         * @param implementationArtifactRef the digest identifying the implementation artifact
         * @param implementationEntrypoint the exact nonempty implementation entrypoint text
         * @param implementationAbi the opaque implementation ABI identity
         * @param sqlTemplateRef the digest identifying the selected SQL template
         * @return immutable implementation metadata
         */
        public static Implementation of(String releaseRef, String toolBindingId, String implementationArtifactRef,
                String implementationEntrypoint, String implementationAbi, String sqlTemplateRef) {
            return new Implementation(releaseRef, toolBindingId, implementationArtifactRef, implementationEntrypoint,
                    implementationAbi, sqlTemplateRef);
        }

        /**
         * Returns the digest identifying the selected Release.
         *
         * @return the digest identifying the selected Release
         */
        public String releaseRef() {
            return releaseRef;
        }

        /**
         * Returns the opaque binding identifying the tool within that Release.
         *
         * @return the opaque binding identifying the tool within that Release
         */
        public String toolBindingId() {
            return toolBindingId;
        }

        /**
         * Returns the digest identifying the implementation artifact.
         *
         * @return the digest identifying the implementation artifact
         */
        public String implementationArtifactRef() {
            return implementationArtifactRef;
        }

        /**
         * Returns the exact nonempty implementation entrypoint text.
         *
         * @return the exact nonempty implementation entrypoint text
         */
        public String implementationEntrypoint() {
            return implementationEntrypoint;
        }

        /**
         * Returns the opaque implementation ABI identity.
         *
         * @return the opaque implementation ABI identity
         */
        public String implementationAbi() {
            return implementationAbi;
        }

        /**
         * Returns the digest identifying the selected SQL template.
         *
         * @return the digest identifying the selected SQL template
         */
        public String sqlTemplateRef() {
            return sqlTemplateRef;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Implementation that && releaseRef.equals(that.releaseRef)
                    && toolBindingId.equals(that.toolBindingId)
                    && implementationArtifactRef.equals(that.implementationArtifactRef)
                    && implementationEntrypoint.equals(that.implementationEntrypoint)
                    && implementationAbi.equals(that.implementationAbi) && sqlTemplateRef.equals(that.sqlTemplateRef);
        }

        @Override
        public int hashCode() {
            return Objects.hash(releaseRef, toolBindingId, implementationArtifactRef, implementationEntrypoint,
                    implementationAbi, sqlTemplateRef);
        }

        @Override
        public String toString() {
            return "Implementation[redacted]";
        }
    }

    /**
     * Final ORDER target. Its namespace is independent of the business operation namespace.
     */
    public static final class TargetResource {
        private final String targetAuthorityId;
        private final String tenantId;
        private final String applicationId;
        private final String accountId;
        private final String namespace;
        private final String resourceId;

        private TargetResource(String targetAuthorityId, String tenantId, String applicationId, String accountId,
                String namespace, String resourceId) {
            this.targetAuthorityId = WireScalars.opaqueRef(targetAuthorityId, "targetAuthorityId");
            this.tenantId = WireScalars.opaqueRef(tenantId, "tenantId");
            this.applicationId = WireScalars.opaqueRef(applicationId, "applicationId");
            this.accountId = WireScalars.opaqueRef(accountId, "accountId");
            this.namespace = WireScalars.opaqueRef(namespace, "namespace");
            this.resourceId = WireScalars.opaqueRef(resourceId, "resourceId");
        }

        /**
         * Declares the final ORDER resource independently of the operation's business-key namespace.
         *
         * @param targetAuthorityId the opaque identity of the target authority
         * @param tenantId the exact tenant identity within the target authority
         * @param applicationId the exact application identity within the target tenant
         * @param accountId the exact target account identity
         * @param namespace resource namespace, independent of the business-operation namespace
         * @param resourceId the final order resource identity
         * @return immutable final resource target
         */
        public static TargetResource of(String targetAuthorityId, String tenantId, String applicationId,
                String accountId, String namespace, String resourceId) {
            return new TargetResource(targetAuthorityId, tenantId, applicationId, accountId, namespace, resourceId);
        }

        /**
         * Returns the opaque identity of the target authority.
         *
         * @return the opaque identity of the target authority
         */
        public String targetAuthorityId() {
            return targetAuthorityId;
        }

        /**
         * Returns the exact tenant identity within the target authority.
         *
         * @return the exact tenant identity within the target authority
         */
        public String tenantId() {
            return tenantId;
        }

        /**
         * Returns the exact application identity within the target tenant.
         *
         * @return the exact application identity within the target tenant
         */
        public String applicationId() {
            return applicationId;
        }

        /**
         * Returns the exact target account identity.
         *
         * @return the exact target account identity
         */
        public String accountId() {
            return accountId;
        }

        /**
         * Returns the resource namespace, independent of the business-operation namespace.
         *
         * @return the resource namespace, independent of the business-operation namespace
         */
        public String namespace() {
            return namespace;
        }

        /**
         * Returns the final order resource identity.
         *
         * @return the final order resource identity
         */
        public String resourceId() {
            return resourceId;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof TargetResource that && targetAuthorityId.equals(that.targetAuthorityId)
                    && tenantId.equals(that.tenantId) && applicationId.equals(that.applicationId)
                    && accountId.equals(that.accountId) && namespace.equals(that.namespace)
                    && resourceId.equals(that.resourceId);
        }

        @Override
        public int hashCode() {
            return Objects.hash(targetAuthorityId, tenantId, applicationId, accountId, namespace, resourceId);
        }

        @Override
        public String toString() {
            return "TargetResource[redacted]";
        }
    }

    /**
     * Exact CNY minor-unit refund parameters; no floating-point amount is accepted.
     */
    public static final class RefundParameters {
        private final String orderId;
        private final long amountMinor;
        private final long expectedOrderVersion;

        private RefundParameters(String orderId, long amountMinor, long expectedOrderVersion) {
            this.orderId = WireScalars.opaqueRef(orderId, "orderId");
            this.amountMinor = WireScalars.positiveCount(amountMinor, "amountMinor");
            this.expectedOrderVersion = WireScalars.wideUInt(expectedOrderVersion, "expectedOrderVersion");
        }

        /**
         * Declares exact CNY minor-unit parameters without performing a refund.
         *
         * @param orderId the exact order identity to be refunded
         * @param amountMinor the positive CNY refund amount in integer minor units
         * @param expectedOrderVersion the nonnegative order version required by the prepared operation
         * @return immutable refund parameters
         */
        public static RefundParameters of(String orderId, long amountMinor, long expectedOrderVersion) {
            return new RefundParameters(orderId, amountMinor, expectedOrderVersion);
        }

        /**
         * Returns the exact order identity to be refunded.
         *
         * @return the exact order identity to be refunded
         */
        public String orderId() {
            return orderId;
        }

        /**
         * Returns the positive CNY refund amount in integer minor units.
         *
         * @return the positive CNY refund amount in integer minor units
         */
        public long amountMinor() {
            return amountMinor;
        }

        /**
         * Returns the nonnegative order version required by the prepared operation.
         *
         * @return the nonnegative order version required by the prepared operation
         */
        public long expectedOrderVersion() {
            return expectedOrderVersion;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof RefundParameters that && orderId.equals(that.orderId)
                    && amountMinor == that.amountMinor && expectedOrderVersion == that.expectedOrderVersion;
        }

        @Override
        public int hashCode() {
            return Objects.hash(orderId, amountMinor, expectedOrderVersion);
        }

        @Override
        public String toString() {
            return "RefundParameters[redacted]";
        }
    }

    /**
     * Original business identity, independent of any attempt or deployment.
     */
    public static final class BusinessKey {
        private final String targetAuthorityId;
        private final String tenantId;
        private final String applicationId;
        private final String namespace;
        private final String businessKey;

        private BusinessKey(String targetAuthorityId, String tenantId, String applicationId, String namespace,
                String businessKey) {
            this.targetAuthorityId = WireScalars.opaqueRef(targetAuthorityId, "targetAuthorityId");
            this.tenantId = WireScalars.opaqueRef(tenantId, "tenantId");
            this.applicationId = WireScalars.opaqueRef(applicationId, "applicationId");
            this.namespace = WireScalars.opaqueRef(namespace, "namespace");
            this.businessKey = WireScalars.opaqueRef(businessKey, "businessKey");
        }

        /**
         * Declares the original business key independently of attempts or deployment versions.
         *
         * @param targetAuthorityId the opaque identity of the target authority
         * @param tenantId the exact tenant identity within the target authority
         * @param applicationId the exact application identity within the target tenant
         * @param namespace business-operation namespace, independent of the target resource namespace
         * @param businessKey the original business key, independent of attempts and deployments
         * @return immutable scoped business key
         */
        public static BusinessKey of(String targetAuthorityId, String tenantId, String applicationId, String namespace,
                String businessKey) {
            return new BusinessKey(targetAuthorityId, tenantId, applicationId, namespace, businessKey);
        }

        /**
         * Returns the opaque identity of the target authority.
         *
         * @return the opaque identity of the target authority
         */
        public String targetAuthorityId() {
            return targetAuthorityId;
        }

        /**
         * Returns the exact tenant identity within the target authority.
         *
         * @return the exact tenant identity within the target authority
         */
        public String tenantId() {
            return tenantId;
        }

        /**
         * Returns the exact application identity within the target tenant.
         *
         * @return the exact application identity within the target tenant
         */
        public String applicationId() {
            return applicationId;
        }

        /**
         * Returns the business-operation namespace, independent of the target resource namespace.
         *
         * @return the business-operation namespace, independent of the target resource namespace
         */
        public String namespace() {
            return namespace;
        }

        /**
         * Returns the original business key, independent of attempts and deployments.
         *
         * @return the original business key, independent of attempts and deployments
         */
        public String businessKey() {
            return businessKey;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof BusinessKey that && targetAuthorityId.equals(that.targetAuthorityId)
                    && tenantId.equals(that.tenantId) && applicationId.equals(that.applicationId)
                    && namespace.equals(that.namespace) && businessKey.equals(that.businessKey);
        }

        @Override
        public int hashCode() {
            return Objects.hash(targetAuthorityId, tenantId, applicationId, namespace, businessKey);
        }

        @Override
        public String toString() {
            return "BusinessKey[redacted]";
        }
    }

    /**
     * Original business identity and exact semantic intent digest.
     */
    public static final class Operation {
        private final BusinessKey identity;
        private final String intentRef;

        private Operation(BusinessKey identity, String intentRef) {
            this.identity = Objects.requireNonNull(identity, "identity");
            this.intentRef = WireScalars.digest(intentRef, "intentRef");
        }

        /**
         * Pairs the original business identity with its exact semantic intent digest.
         *
         * @param identity the original scoped business-operation identity
         * @param intentRef the exact semantic intent digest paired with that business identity
         * @return immutable operation declaration
         */
        public static Operation of(BusinessKey identity, String intentRef) {
            return new Operation(identity, intentRef);
        }

        /**
         * Returns the original scoped business-operation identity.
         *
         * @return the original scoped business-operation identity
         */
        public BusinessKey identity() {
            return identity;
        }

        /**
         * Returns the exact semantic intent digest paired with that business identity.
         *
         * @return the exact semantic intent digest paired with that business identity
         */
        public String intentRef() {
            return intentRef;
        }

        @Override
        public boolean equals(Object other) {
            return this == other
                    || other instanceof Operation that && identity.equals(that.identity)
                    && intentRef.equals(that.intentRef);
        }

        @Override
        public int hashCode() {
            return Objects.hash(identity, intentRef);
        }

        @Override
        public String toString() {
            return "Operation[redacted]";
        }
    }

    private static String entrypoint(String value) {
        WireScalars.unicode(value, "implementationEntrypoint", 512);
        if (value.isEmpty()) {
            throw new IllegalArgumentException("implementationEntrypoint must not be empty");
        }
        return value;
    }
}
