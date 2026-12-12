package io.github.ohyusu.longo.durable.business;

import java.time.temporal.ChronoUnit;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.VerifiedAppliedApproval;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.jdbc.PostgresConnectionScope;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Objects;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * Exact CNY refund authority for one explicitly configured target domain and account.
 * It preserves the existing business-receipt responsibility, with a separate guarded schema
 * and lock order: security guard, original business identity, order. It never calls CF,
 * Session, a model, a network authority or an arbitrary mutation callback inside a transaction.
 * Schema/bootstrap and SQL role confinement are deployment responsibilities.
 * @hidden
 */
public final class PostgresRefundAuthority {
    private static final String MUTATION_SQL =
            "UPDATE cfa_refund.orders SET refundable_minor=refundable_minor-?,version=version+1 "
            + "WHERE authority_id=? AND tenant_id=? AND application_id=? AND account_id=? AND order_id=? AND currency='CNY' "
            + "AND version=? AND refundable_minor>=?";
    private static final String REFUND_SQL =
            "INSERT INTO cfa_refund.refund(authority_id,tenant_id,application_id,operation_namespace,business_key,"
            + "account_id,order_id,refund_id,amount_minor,currency,prepared_ref,approval_ref) VALUES (?,?,?,?,?,?,?,?,?,'CNY',?,?)";

    /**
     * Exact ordered business mutation templates executed by this fixed adapter; publication must retain these bytes.
     *
     * @return fresh UTF-8 bytes of the ordered order-update and refund-insert statements
     */
    public static byte[] sqlTemplateBytes() {
        return (MUTATION_SQL + ";\n" + REFUND_SQL + ";\n").getBytes(StandardCharsets.UTF_8);
    }

    public static String sqlTemplateRef() {
        return "sha256:" + EvidenceDigests.sha256(sqlTemplateBytes());
    }

    /** Current target permissions, independently checked for the actor and configured CNY account. */
    public enum Action {
        /** Change grants or revoke approvals under the exclusive security guard. */
        TARGET_ADMIN,
        /** Execute an approved refund through the trusted service actor. */
        TARGET_EXECUTE,
        /** Read an original refund receipt through the reconciliation service actor. */
        TARGET_RECONCILE,
        /** Register a source-adopted approval through the trusted service actor. */
        TARGET_REGISTER_APPROVAL,
        /** Submit or validate an original refund request within the actor's amount limit. */
        REFUND_REQUEST,
        /** Approve the exact refund amount within the actor's current limit. */
        REFUND_APPROVE,
        /** Disclose target facts to the authenticated reader. */
        REFUND_DISCLOSE
    }

    /** Result of this authority call; a failed attempt does not settle earlier business occurrences. */
    public enum Status {
        /** The requested observation or transaction has an authoritative result. */
        CONFIRMED,
        /** A current authority or business precondition refused this attempt. */
        DENIED,
        /** Retained identity, intent, material or expected revision differs. */
        CONFLICT,
        /** This attempt failed before commit and was rolled back or never began. */
        ATTEMPT_ROLLED_BACK,
        /** This attempt's transaction resolution could not be established. */
        UNCONFIRMED,
        /** No definitive target result was observed; absence is not proof of non-execution. */
        UNKNOWN
    }

    /**
     * Closed observation with a value only when the requested result is confirmed.
     *
     * @param <T> confirmed result type for this authority operation
     * @param status classification of this call's observed outcome
     * @param value original confirmed result, absent for every other status
     * @param reason diagnostic associated with this observation
     */
    public record Result<T>(Status status, Optional<T> value, String reason) {
        /**
         * Requires value presence to agree with confirmation, without inferring a business outcome.
         *
         * @param status classification of this call's observed outcome
         * @param value original confirmed result, absent for every other status
         * @param reason diagnostic associated with this observation
         * @throws IllegalArgumentException if value presence differs from the confirmation status
         */
        public Result {
            Objects.requireNonNull(status);
            Objects.requireNonNull(value);
            Objects.requireNonNull(reason);
            if ((status == Status.CONFIRMED) != value.isPresent()) {
                throw new IllegalArgumentException("Result shape mismatch");
            }
        }

        static <T> Result<T> confirmed(T value) {
            return new Result<>(Status.CONFIRMED, Optional.of(value), "CONFIRMED");
        }

        static <T> Result<T> failed(Status status, String reason) {
            return new Result<>(status, Optional.empty(), reason);
        }

        @Override
        public String toString() {
            return "RefundResult[status=" + status + ",reason=" + reason + "]";
        }
    }

    /**
     * Immutable exact materials from the original committed target transaction.
     */
    public record Receipt(TargetReceipt receipt, RefundResult result, DispatchEvidence dispatch) {
        /**
         * Checks the immutable receipt, result and dispatch associations from one original transaction.
         *
         * @param receipt authoritative target receipt binding the operation, resource and material digests
         * @param result original refund result named by the receipt
         * @param dispatch original dispatch evidence named by the receipt
         * @throws IllegalArgumentException if the operation, resource, preparation, approval or digests disagree
         */
        public Receipt {
            Objects.requireNonNull(receipt);
            Objects.requireNonNull(result);
            Objects.requireNonNull(dispatch);
            if (!receipt.resultRef().equals(result.digest()) || !receipt
                .dispatchEvidenceRef()
                .equals(dispatch.digest()) || !receipt.operation().equals(result.operation())
                    || !receipt.operation().equals(dispatch.operation())
                    || !receipt.resource().equals(result.resource())
                    || !receipt.preparedCallRef().equals(dispatch.preparedCallRef())
                    || !receipt.approvalFactRef().equals(dispatch.approvalFactRef())) {
                throw new IllegalArgumentException("Original target material association mismatch");
            }
        }

        @Override
        public String toString() {
            return "Receipt[redacted]";
        }
    }

    private final DataSource dataSource;
    private final ScopeContext domain;
    private final String account, sourceAuthority;
    private final TargetAccess access;
    private final MaterialProtection protection;
    private final int timeoutMillis;
    private final PostgresRefundDeployment.Binding deployment;

    /**
     * Exact binding of the configured target connection, verified by trusted assembly.
     */
    public record TargetAccess(String resourceNamespace, String credentialSlot, String credentialAuthorityId,
            String logicalCredentialId, String audience) {
        /**
         * Validates logical handle identities; construction does not authenticate a credential.
         *
         * @param resourceNamespace trusted namespace of target resources
         * @param credentialSlot configured credential slot used by this target handle
         * @param credentialAuthorityId authority owning that logical credential
         * @param logicalCredentialId retained logical credential identity, never a secret
         * @param audience target audience bound by trusted assembly
         */
        public TargetAccess {
            resourceNamespace = WireScalars.opaqueRef(resourceNamespace, "resourceNamespace");
            credentialSlot = WireScalars.opaqueRef(credentialSlot, "credentialSlot");
            credentialAuthorityId = WireScalars.opaqueRef(credentialAuthorityId, "credentialAuthorityId");
            logicalCredentialId = WireScalars.opaqueRef(logicalCredentialId, "logicalCredentialId");
            audience = WireScalars.opaqueRef(audience, "audience");
        }
    }

    /**
     * Component-only construction does not qualify a Managed deployment.
     *
     * @param dataSource borrowed connections to the actual target account's database
     * @param targetDomain exact target authority, tenant and application scope
     * @param account configured CNY business account, never taken from provider arguments
     * @param trustedCfaAuthority source authority whose adopted approvals this target accepts
     * @param access trusted logical resource and credential binding for the actual target handle
     * @param protection material envelope protection belonging to the same target domain
     * @param timeoutSeconds statement and lock timeout for target transactions, from 1 through 300
     */
    public PostgresRefundAuthority(DataSource dataSource, ScopeContext targetDomain, String account,
            String trustedCfaAuthority, TargetAccess access, MaterialProtection protection, int timeoutSeconds) {
        this(dataSource, targetDomain, account, trustedCfaAuthority, access, protection, timeoutSeconds, Optional.empty());
    }

    /**
     * Explicit target SQL deployment; its actual permissions are verified before Managed workers start.
     *
     * @param dataSource borrowed connections to the actual target account's database
     * @param targetDomain exact target authority, tenant and application scope
     * @param account configured CNY business account, never taken from provider arguments
     * @param trustedCfaAuthority source authority whose adopted approvals this target accepts
     * @param access trusted logical resource and credential binding for the actual target handle
     * @param protection material envelope protection belonging to the same target domain
     * @param timeoutSeconds statement and lock timeout for target transactions, from 1 through 300
     * @param deployment exact target database and SQL role assignment to verify at Managed assembly
     */
    public PostgresRefundAuthority(DataSource dataSource, ScopeContext targetDomain, String account,
            String trustedCfaAuthority, TargetAccess access, MaterialProtection protection, int timeoutSeconds,
            PostgresRefundDeployment.Binding deployment) {
        this(dataSource, targetDomain, account, trustedCfaAuthority, access, protection, timeoutSeconds,
                Optional.of(Objects.requireNonNull(deployment, "deployment")));
    }

    private PostgresRefundAuthority(DataSource dataSource, ScopeContext targetDomain, String account,
            String trustedCfaAuthority, TargetAccess access, MaterialProtection protection, int timeoutSeconds,
            Optional<PostgresRefundDeployment.Binding> deployment) {
        this.deployment = deployment.orElse(null);
        this.dataSource = Objects.requireNonNull(dataSource);
        this.domain = Objects.requireNonNull(targetDomain);
        this.account = WireScalars.opaqueRef(account, "account");
        this.sourceAuthority = WireScalars.opaqueRef(trustedCfaAuthority, "trustedCfaAuthority");
        this.access = Objects.requireNonNull(access, "access");
        this.protection = Objects.requireNonNull(protection, "protection");
        if (!domain.equals(protection.identity().scopeContext())) {
            throw new IllegalArgumentException("Target material protection belongs to another domain");
        }
        if (timeoutSeconds < 1 || timeoutSeconds > 300) {
            throw new IllegalArgumentException("Invalid transaction bound");
        }
        timeoutMillis = timeoutSeconds * 1000;
    }

    /**
     * Verifies both actual runtime connections. An unqualified target-only component cannot enter
     * strong Managed assembly. No grant, schema, role or business state is changed here.
     *
     * @param actualSourceDatabase borrowed source database actually used by the Managed application
     */
    public void verifyManagedDeployment(DataSource actualSourceDatabase) {
        if (deployment == null) {
            throw new IllegalStateException("Managed refund requires an explicit target SQL deployment");
        }
        PostgresRefundDatabaseAccess.verify(dataSource, Objects.requireNonNull(actualSourceDatabase), deployment,
                domain, account, timeoutMillis / 1000);
    }

    /**
     * Freezes the logical resource of this actual registered target handle. The resolver contract is
     * a trusted publication input; endpoint, account and credential identity cannot come from a request.
     *
     * @param resourceSlot logical resource slot in the exact published Tool binding
     * @param resolverContractRef digest of the trusted resolver contract selected by publication
     * @return immutable resource binding derived from this configured target handle
     */
    public ResourceBinding resourceBinding(String resourceSlot, String resolverContractRef) {
        return new ResourceBinding(resourceSlot, domain.authorityId(), domain.tenantId(), domain.applicationId(),
                account, access.resourceNamespace(), access.credentialSlot(),
                new CredentialRef(access.credentialAuthorityId(), access.logicalCredentialId()),
                resolverContractRef, access.audience());
    }

    /**
     * Observes a successful authentication through the actual target DataSource during dispatch.
     * This is a logical credential observation, not business authorization or a reusable permission.
     * The subsequent target transaction independently checks the current H/A/B grants.
     *
     * @return credential-resolution evidence when the target connection is observed, or the current refusal or uncertainty
     */
    public Result<CredentialResolutionEvidence> observeCredential() {
        if (deployment == null) {
            throw new IllegalStateException("Managed credential observation requires a target SQL deployment");
        }
        return transaction(true, c -> {
            guard(c, false);
            return new CredentialResolutionEvidence(access.credentialSlot(), access.credentialAuthorityId(),
                    access.logicalCredentialId(), account, domain.authorityId(), access.audience(),
                    Instant.now().truncatedTo(ChronoUnit.MICROS));
        });
    }

    /**
     * Authorized application ingress creates the immutable request selected by original SUBMIT metadata.
     *
     * @param actor authenticated original requester whose current target grant is checked
     * @param identity original business namespace and request key in this target domain
     * @param resource exact order within the configured account and resource namespace
     * @param parameters immutable requested amount, currency and expected order version
     * @return original request key after confirmed creation or exact replay, otherwise the attempt's status
     */
    public Result<String> createRefundRequest(ActorRef actor, BusinessKey identity, TargetResource resource,
            RefundParameters parameters) {
        requireDomain(identity, resource);
        requireOrder(resource, parameters);
        return transaction(false, c -> {
            guard(c, false);
            permission(c, actor, Action.REFUND_REQUEST, parameters.amountMinor());
            try (var s = statement(c,
                    "INSERT INTO cfa_refund.refund_request(authority_id,tenant_id,application_id,"
                    + "operation_namespace,request_id,issuer_id,subject_id,subject_kind,account_id,order_id,amount_minor,"
                    + "currency,expected_order_version) VALUES (?,?,?,?,?,?,?,?,?,?,?,'CNY',?) ON CONFLICT DO NOTHING")) {
                bind(s, domain.authorityId(), domain.tenantId(), domain.applicationId(), identity.namespace(),
                        identity.businessKey(), actor.issuerId(), actor.subjectId(), actor.kind().name(), account,
                        parameters.orderId(), parameters.amountMinor(), parameters.expectedOrderVersion());
                s.executeUpdate();
            }
            requireRequest(c, identity, resource, parameters, actor);
            return identity.businessKey();
        });
    }

    /**
     * Prepare uses the same current target request/authorization facts, without changing the request or order.
     *
     * @param actor authenticated original requester whose current grant must still cover the amount
     * @param identity exact retained business request key
     * @param resource exact target order from the original request
     * @param parameters proposed parameters required to equal the retained request
     * @return the verified parameters on a confirmed observation, otherwise the current refusal or uncertainty
     */
    public Result<RefundParameters> checkRefundRequest(ActorRef actor, BusinessKey identity, TargetResource resource,
            RefundParameters parameters) {
        requireDomain(identity, resource);
        requireOrder(resource, parameters);
        return transaction(true, c -> {
            guard(c, false);
            permission(c, actor, Action.REFUND_REQUEST, parameters.amountMinor());
            requireRequest(c, identity, resource, parameters, actor);
            return parameters;
        });
    }

    /**
     * Only the first-party Session authority's native-adoption verifier produces this approval capability.
     *
     * @param executor authenticated service actor allowed to register target approvals
     * @param verified exact prepared call and source-adopted approval with verified command trust
     * @return approval digest after confirmed registration or exact replay, otherwise the attempt's status
     */
    public Result<String> registerAppliedApproval(ActorRef executor, VerifiedAppliedApproval verified) {
        validate(verified);
        PreparedCall p = verified.preparedCall();
        ApprovalFact af = verified.approvalFact();
        return transaction(false, c -> {
            guard(c, false);
            permission(c, executor, Action.TARGET_REGISTER_APPROVAL, null);
            permission(c, verified.approverTrust().actor(), Action.REFUND_APPROVE, p.finalParameters().amountMinor());
            // Replaying the exact retained approval cannot extend its lifetime or authorize dispatch.
            if (registeredApproval(c, verified)) return af.digest();
            requireBefore(now(c), p.source().expiresAt(), af.expiresAt());
            try (var s = statement(c,
                    "INSERT INTO cfa_refund.approval_registry(authority_id,tenant_id,application_id,"
                    + "approval_ref,prepared_ref,approver_issuer,approver_subject,approver_kind,wait_observed_at,expires_at,"
                    + "source_authority_id,source_scope,source_command_id,approval_bytes) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?) "
                    + "ON CONFLICT DO NOTHING")) {
                ActorRef b = verified.approverTrust().actor();
                bind(s, domain.authorityId(), domain.tenantId(), domain.applicationId(), af.digest(), p.digest(),
                        b.issuerId(), b.subjectId(), b.kind().name(), af.waitObservedAt(), af.expiresAt(),
                        sourceAuthority, af.responseCommandRef().scope(), af.responseCommandRef().commandId(), seal(af));
                s.executeUpdate();
            }
            requireApproval(c, verified);
            return af.digest();
        });
    }

    /**
     * Checks current target authority and commits the exact refund together with its immutable receipt.
     * An existing matching committed receipt is returned without another business mutation.
     *
     * @param verified native-adopted approval for the original prepared call
     * @param attempt actual trusted invocation, executor, credential and budget observations
     * @return original receipt on confirmation; unresolved statuses never establish non-execution
     * @throws IllegalArgumentException if the approval or actual attempt identifies a different call or target
     */
    public Result<Receipt> executeRefund(VerifiedAppliedApproval verified, TrustedRefundAttempt attempt) {
        validate(verified);
        Objects.requireNonNull(attempt);
        PreparedCall p = verified.preparedCall();
        ApprovalFact af = verified.approvalFact();
        InvocationAuthority invocation = attempt.invocation();
        if (!p.digest().equals(attempt.preparedCallRef()) || !p.source().sourceToolCallId().equals(attempt.sourceToolCallId())
                || !p.source().toolBindingId().equals(attempt.toolBindingId())
                || !p.source().occurrenceRef().runRef().equals(invocation.occurrenceRef().runRef())
                || !account.equals(attempt.credential().resolvedAccountId())
                || !domain.authorityId().equals(attempt.credential().targetAuthorityId())
                || !access.credentialSlot().equals(attempt.credential().credentialSlot())
                || !access.credentialAuthorityId().equals(attempt.credential().credentialAuthorityId())
                || !access.logicalCredentialId().equals(attempt.credential().logicalCredentialId())
                || !access.audience().equals(attempt.credential().audience())) {
            throw new IllegalArgumentException("Actual execution does not identify the approved call and target");
        }
        return transaction(false, c -> {
            long revision = guard(c, false);
            // These are new statements after the guard; READ COMMITTED sees a preceding revocation commit.
            permission(c, attempt.executor(), Action.TARGET_EXECUTE, null);
            permission(c, verified.submitTrust().actor(), Action.REFUND_REQUEST, p.finalParameters().amountMinor());
            permission(c, verified.approverTrust().actor(), Action.REFUND_APPROVE, p.finalParameters().amountMinor());
            requireApproval(c, verified);
            requireRequest(c, p.operation().identity(), p.resource(), p.finalParameters(),
                    verified.submitTrust().actor());
            requireBefore(now(c), p.source().expiresAt(), af.expiresAt(), attempt.budget().deadlineAt(), attempt.deadline());
            boolean inserted = insertPreparing(c, p);
            Optional<Receipt> existing = receipt(c, p.operation(), p.resource(), true, inserted);
            if (!inserted) {
                return existing.orElseThrow(() -> reject(Status.UNKNOWN, "PERSISTED_PREPARING"));
            }
            if (existing.isPresent()) {
                throw reject(Status.CONFLICT, "NEW_IDENTITY_ALREADY_COMMITTED");
            }
            lockOrder(c, p);
            Instant checkedAt = now(c);
            requireBefore(checkedAt, p.source().expiresAt(), af.expiresAt(), attempt.budget().deadlineAt(), attempt.deadline());
            TargetAuthEvidence authority = new TargetAuthEvidence(domain.authorityId(), domain.tenantId(),
                    domain.applicationId(), revision, checkedAt, verified.submitTrust().actor(),
                    verified.approverTrust().actor(), attempt.executor(), af.digest());
            String dispatchId = UUID.randomUUID().toString();
            ExecutionAuthorityEvidence execution = new ExecutionAuthorityEvidence(invocation.occurrenceRef().runRef(),
                    invocation.occurrenceRef().effectId(), dispatchId, invocation.digest());
            DispatchEvidence dispatch = new DispatchEvidence(invocation.occurrenceRef(), dispatchId, p.digest(),
                    af.digest(), p.source().commandTrustRef(), p.source().sessionBindingRef(), p.source().releaseRef(), p.operation(), authority,
                    attempt.credential(), attempt.budget(), execution, attempt.runtimeAttestationRef(),
                    p.source().sourceVisibilityRevision());
            mutate(c, p);
            String refundId = UUID.randomUUID().toString();
            insertRefund(c, p, af, refundId);
            RefundResult result = new RefundResult(p.operation(), p.resource(), refundId,
                    p.finalParameters().amountMinor(), Math.addExact(p.finalParameters().expectedOrderVersion(), 1));
            TargetReceipt receipt = new TargetReceipt(p.operation(), p.resource(), p.digest(), af.digest(),
                    dispatch.digest(), result.digest(), now(c));
            try (var s = statement(c,
                    "UPDATE cfa_refund.refund_receipt SET state='COMMITTED',prepared_ref=?,approval_ref=?,"
                    + "dispatch_ref=?,dispatch_bytes=?,result_ref=?,result_bytes=?,receipt_ref=?,receipt_bytes=? "
                    + "WHERE authority_id=? AND tenant_id=? AND application_id=? AND operation_namespace=? AND business_key=? AND state='PREPARING'")) {
                BusinessKey key = p.operation().identity();
                bind(s, p.digest(), af.digest(), dispatch.digest(), seal(dispatch), result.digest(), seal(result),
                        receipt.digest(), seal(receipt), key.targetAuthorityId(), key.tenantId(), key.applicationId(),
                        key.namespace(), key.businessKey());
                requireOne(s.executeUpdate());
            }
            return new Receipt(receipt, result, dispatch);
        });
    }

    /**
     * Missing receipt or missing current query authority never proves that the original operation did not execute.
     *
     * @param operation original business identity and exact intent reference
     * @param resource original target order within the configured account
     * @param executor authenticated service actor with current reconciliation permission
     * @return the retained original receipt when confirmed, or the current refusal, conflict or uncertainty
     */
    public Result<Receipt> queryRefund(BusinessOperationIdentity operation, TargetResource resource, ActorRef executor) {
        requireDomain(operation.identity(), resource);
        return transaction(true, c -> {
            guard(c, false);
            permission(c, executor, Action.TARGET_RECONCILE, null);
            return receipt(c, operation, resource, false, false)
                .orElseThrow(() -> reject(Status.UNKNOWN, "RECEIPT_NOT_OBSERVED"));
        });
    }

    /**
     * Stable permission-view identity for the configured target and actual reader. This is not a
     * disclosure grant: even a currently denied viewer needs a fresh identity for an omitted/PARTIAL
     * view. Changes to data or newly registered approvals do not advance the security guard.
     *
     * @param viewer authenticated reader whose target permission view is identified
     * @return digest binding the target, viewer and observed security revision, without granting disclosure
     */
    public Result<String> disclosureViewRef(ActorRef viewer) {
        Objects.requireNonNull(viewer, "viewer");
        return transaction(true, c -> {
            long revision = guard(c, false);
            byte[] exact = InternalMaterialCodec
                .encode(Map.of("schema", "cfa.refund-disclosure-view/1", "targetAuthorityId", domain.authorityId(),
                                "tenantId", domain.tenantId(), "applicationId", domain.applicationId(), "accountId",
                                account, "resourceNamespace", access.resourceNamespace(), "viewerIssuerId",
                                viewer.issuerId(), "viewerSubjectId", viewer.subjectId(), "viewerKind",
                                viewer.kind().name(), "securityRevision", Long.toString(revision)), 4096)
                .bytes();
            return "sha256:" + EvidenceDigests.sha256(exact);
        });
    }

    /**
     * A separate current disclosure check; recovery access does not grant end-user disclosure.
     *
     * @param operation original operation whose target domain must match this authority
     * @param resource original target resource within the configured account
     * @param reader authenticated end user whose current disclosure permission is checked
     * @return confirmed true only for the current permission observation; this is not a retained grant
     */
    public Result<Boolean> authorizeDisclosure(BusinessOperationIdentity operation, TargetResource resource, ActorRef reader) {
        requireDomain(operation.identity(), resource);
        return transaction(true, c -> {
            guard(c, false);
            permission(c, reader, Action.REFUND_DISCLOSE, null);
            return true;
        });
    }

    /**
     * Current disclosure of an actual read resource. No business operation or future write proposal is required.
     * The trusted observation adapter must verify the original read's frozen resource binding before this call.
     *
     * @param resource original read resource verified by the trusted adapter
     * @param reader authenticated reader whose current target permission is checked
     * @return confirmed true only for this current disclosure observation, otherwise refusal or uncertainty
     */
    public Result<Boolean> authorizeReadDisclosure(TargetResource resource, ActorRef reader) {
        requireResource(resource);
        Objects.requireNonNull(reader, "reader");
        return transaction(true, c -> {
            guard(c, false);
            permission(c, reader, Action.REFUND_DISCLOSE, null);
            return true;
        });
    }

    /**
     * Trusted admin ingress; grant, limit changes and revocation use the same exclusive guard and expected revision.
     *
     * @param administrator authenticated actor whose current target-admin permission is checked
     * @param subject exact actor receiving or losing the configured account's permission
     * @param action target permission to replace
     * @param amountLimit positive minor-unit ceiling, required for request and approval actions and otherwise nullable
     * @param enabled whether the resulting grant permits this action
     * @param expectedRevision original security revision on which this administrative intent was based
     * @return advanced security revision after confirmed commit, otherwise conflict, refusal or uncertainty
     */
    public Result<Long> setPermission(ActorRef administrator, ActorRef subject, Action action, Long amountLimit,
            boolean enabled, long expectedRevision) {
        Objects.requireNonNull(subject);
        Objects.requireNonNull(action);
        if (expectedRevision < 0 || amountLimit != null && amountLimit <= 0
                || (action == Action.REFUND_APPROVE || action == Action.REFUND_REQUEST) && amountLimit == null) {
            throw new IllegalArgumentException("Invalid permission change");
        }
        return transaction(false, c -> {
            long revision = guard(c, true);
            permission(c, administrator, Action.TARGET_ADMIN, null);
            requireRevision(revision, expectedRevision);
            try (var s = statement(c,
                    "INSERT INTO cfa_refund.permission_grant(authority_id,tenant_id,application_id,issuer_id,"
                    + "subject_id,subject_kind,action,account_id,currency,amount_limit,enabled) VALUES (?,?,?,?,?,?,?,?,'CNY',?,?) "
                    + "ON CONFLICT (authority_id,tenant_id,application_id,issuer_id,subject_id,subject_kind,action,account_id,currency) "
                    + "DO UPDATE SET amount_limit=excluded.amount_limit,enabled=excluded.enabled")) {
                bind(s, domain.authorityId(), domain.tenantId(), domain.applicationId(), subject.issuerId(),
                        subject.subjectId(), subject.kind().name(), action.name(), account, amountLimit, enabled);
                s.executeUpdate();
            }
            return advance(c, revision);
        });
    }

    /**
     * Revokes an active exact approval under the same security guard used by refund execution.
     *
     * @param administrator authenticated actor with current target-admin permission
     * @param approvalRef digest of the retained approval to revoke in this target domain
     * @param expectedRevision original security revision for this administrative intent
     * @return advanced security revision on confirmed revocation, otherwise the attempt's status
     */
    public Result<Long> revokeApproval(ActorRef administrator, String approvalRef, long expectedRevision) {
        WireScalars.digest(approvalRef, "approvalRef");
        if (expectedRevision < 0) {
            throw new IllegalArgumentException("Negative revision");
        }
        return transaction(false, c -> {
            long revision = guard(c, true);
            permission(c, administrator, Action.TARGET_ADMIN, null);
            requireRevision(revision, expectedRevision);
            try (var s = statement(c,
                    "UPDATE cfa_refund.approval_registry SET revoked_at=clock_timestamp() WHERE authority_id=? "
                    + "AND tenant_id=? AND application_id=? AND approval_ref=? AND revoked_at IS NULL")) {
                bind(s, domain.authorityId(), domain.tenantId(), domain.applicationId(), approvalRef);
                if (s.executeUpdate() != 1) {
                    throw reject(Status.CONFLICT, "APPROVAL_NOT_ACTIVE");
                }
            }
            return advance(c, revision);
        });
    }

    private void validate(VerifiedAppliedApproval value) {
        Objects.requireNonNull(value);
        PreparedCall p = value.preparedCall();
        ApprovalFact af = value.approvalFact();
        CommandTrust a = value.submitTrust(), b = value.approverTrust();
        requireDomain(p.operation().identity(), p.resource());
        requireOrder(p.resource(), p.finalParameters());
        if (!sqlTemplateRef().equals(p.sqlTemplateRef()) || !sourceAuthority.equals(a.scopeContext().authorityId())
                || !sourceAuthority.equals(b.scopeContext().authorityId())
                || !domain.tenantId().equals(a.scopeContext().tenantId())
                || !domain.applicationId().equals(a.scopeContext().applicationId())
                || !a.scopeContext().equals(b.scopeContext()) || !p.source().commandTrustRef().equals(a.digest())
                || !af.approverTrustRef().equals(b.digest()) || !p.digest().equals(af.preparedCallRef())
                || !p.source().approvalPolicyRef().equals(af.approvalPolicyRef())
                || !p.source().turnRef().equals(af.interactionRef().turnRef()) || !af
            .responseCommandRef()
            .equals(b.commandRef()) || !p.source().submitCommandRef().equals(a.commandRef())
                || af.expiresAt().isAfter(p.source().expiresAt())
                || !af.adoptionEvidenceRef().equals(value.adoptionEvidence().digest())
                || !(af.decision() instanceof ApprovalDecision.Approve approved)
                || !approved.preparedCallRef().equals(p.digest())) {
            throw new IllegalArgumentException(
                    "Native adopted approval does not match the original call and trusted source");
        }
    }

    private long guard(Connection c, boolean exclusive) throws SQLException {
        try (var s = statement(c,
                "SELECT security_revision FROM cfa_refund.security_guard WHERE authority_id=? AND tenant_id=? "
                + "AND application_id=? FOR " + (exclusive ? "UPDATE" : "SHARE"))) {
            bind(s, domain.authorityId(), domain.tenantId(), domain.applicationId());
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    throw reject(Status.DENIED, "AUTHORITY_NOT_CONFIGURED");
                }
                return r.getLong(1);
            }
        }
    }

    private void permission(Connection c, ActorRef actor, Action action, Long amount) throws SQLException {
        Objects.requireNonNull(actor);
        if (action.name().startsWith("TARGET_") && action != Action.TARGET_ADMIN
                && actor.kind() != ActorRef.Kind.SERVICE) {
            throw reject(Status.DENIED, "SERVICE_ACTOR_REQUIRED");
        }
        try (var s = statement(c,
                "SELECT enabled,amount_limit FROM cfa_refund.permission_grant WHERE authority_id=? AND tenant_id=? "
                + "AND application_id=? AND issuer_id=? AND subject_id=? AND subject_kind=? AND action=? AND account_id=? AND currency='CNY'")) {
            bind(s, domain.authorityId(), domain.tenantId(), domain.applicationId(), actor.issuerId(), actor.subjectId(),
                    actor.kind().name(), action.name(), account);
            try (var r = s.executeQuery()) {
                if (!r.next() || !r.getBoolean(1)) {
                    throw reject(Status.DENIED, "CURRENT_PERMISSION_DENIED");
                }
                long limit = r.getLong(2);
                boolean absent = r.wasNull();
                if (amount != null && (absent || limit < amount)) {
                    throw reject(Status.DENIED, "CURRENT_AMOUNT_LIMIT_DENIED");
                }
            }
        }
    }

    private void requireRequest(Connection c, BusinessKey key, TargetResource resource, RefundParameters params,
            ActorRef actor) throws SQLException {
        try (var s = statement(c,
                "SELECT issuer_id,subject_id,subject_kind,account_id,order_id,amount_minor,currency,expected_order_version "
                + "FROM cfa_refund.refund_request WHERE authority_id=? AND tenant_id=? AND application_id=? AND operation_namespace=? AND request_id=?")) {
            bindKey(s, key);
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    throw reject(Status.DENIED, "ORIGINAL_REFUND_REQUEST_MISSING");
                }
                if (!actor.issuerId().equals(r.getString(1)) || !actor.subjectId().equals(r.getString(2))
                        || !actor.kind().name().equals(r.getString(3)) || !resource.accountId().equals(r.getString(4))
                        || !params.orderId().equals(r.getString(5)) || params.amountMinor() != r.getLong(6)
                        || !"CNY".equals(r.getString(7)) || params.expectedOrderVersion() != r.getLong(8)) {
                    throw reject(Status.CONFLICT, "ORIGINAL_REFUND_REQUEST_CONFLICT");
                }
            }
        }
    }

    private void requireApproval(Connection c, VerifiedAppliedApproval verified) throws SQLException {
        if (!registeredApproval(c, verified)) throw reject(Status.DENIED, "APPROVAL_NOT_REGISTERED");
    }

    private boolean registeredApproval(Connection c, VerifiedAppliedApproval verified) throws SQLException {
        ApprovalFact af = verified.approvalFact();
        ActorRef b = verified.approverTrust().actor();
        try (var s = statement(c,
                "SELECT prepared_ref,approver_issuer,approver_subject,approver_kind,wait_observed_at,expires_at,"
                + "revoked_at,source_authority_id,source_scope,source_command_id,approval_bytes FROM cfa_refund.approval_registry "
                + "WHERE authority_id=? AND tenant_id=? AND application_id=? AND approval_ref=?")) {
            bind(s, domain.authorityId(), domain.tenantId(), domain.applicationId(), af.digest());
            try (var r = s.executeQuery()) {
                if (!r.next()) return false;
                if (r.getTimestamp(7) != null) {
                    throw reject(Status.DENIED, "APPROVAL_REVOKED");
                }
                if (!verified.preparedCall().digest().equals(r.getString(1)) || !b.issuerId().equals(r.getString(2))
                        || !b.subjectId().equals(r.getString(3)) || !b.kind().name().equals(r.getString(4))
                        || !af.waitObservedAt().equals(r.getTimestamp(5).toInstant())
                        || !af.expiresAt().equals(r.getTimestamp(6).toInstant())
                        || !sourceAuthority.equals(r.getString(8))
                        || !af.responseCommandRef().scope().equals(r.getString(9))
                        || !af.responseCommandRef().commandId().equals(r.getString(10))
                        || !Arrays.equals(af.bytes(), open(r.getBytes(11), af.digest(), ApprovalFact.SCHEMA))) {
                    throw reject(Status.CONFLICT, "ORIGINAL_APPROVAL_CONFLICT");
                }
                return true;
            }
        }
    }

    private boolean insertPreparing(Connection c, PreparedCall p) throws SQLException {
        BusinessKey k = p.operation().identity();
        try (var s = statement(c,
                "INSERT INTO cfa_refund.refund_receipt(authority_id,tenant_id,application_id,operation_namespace,"
                + "business_key,account_id,resource_id,resource_namespace,intent_ref,state) VALUES (?,?,?,?,?,?,?,?,?,'PREPARING') ON CONFLICT DO NOTHING")) {
            bind(s, k.targetAuthorityId(), k.tenantId(), k.applicationId(), k.namespace(), k.businessKey(), account,
                    p.resource().resourceId(), p.resource().namespace(), p.operation().intentRef());
            return s.executeUpdate() == 1;
        }
    }

    private Optional<Receipt> receipt(Connection c, BusinessOperationIdentity operation, TargetResource resource, boolean lock,
            boolean ownPreparing) throws SQLException {
        try (var s = statement(c,
                "SELECT account_id,resource_id,resource_namespace,intent_ref,state,receipt_ref,receipt_bytes,"
                + "result_ref,result_bytes,dispatch_ref,dispatch_bytes FROM cfa_refund.refund_receipt WHERE authority_id=? AND tenant_id=? "
                + "AND application_id=? AND operation_namespace=? AND business_key=?" + (lock ? " FOR UPDATE" : ""))) {
            bindKey(s, operation.identity());
            try (var r = s.executeQuery()) {
                if (!r.next()) {
                    return Optional.empty();
                }
                if (!resource.accountId().equals(r.getString(1)) || !resource.resourceId().equals(r.getString(2))
                        || !resource.namespace().equals(r.getString(3)) || !operation
                    .intentRef()
                    .equals(r.getString(4))) {
                    throw reject(Status.CONFLICT, "ORIGINAL_OPERATION_CONFLICT");
                }
                if (!"COMMITTED".equals(r.getString(5))) {
                    if (!ownPreparing) {
                        throw reject(Status.UNKNOWN, "PERSISTED_PREPARING");
                    }
                    return Optional.empty();
                }
                Receipt value = new Receipt(TargetReceipt.read(open(r.getBytes(7), r.getString(6), TargetReceipt.SCHEMA),
                                r.getString(6)),
                        RefundResult.read(open(r.getBytes(9), r.getString(8), RefundResult.SCHEMA), r.getString(8)),
                        DispatchEvidence.read(open(r.getBytes(11), r.getString(10), DispatchEvidence.SCHEMA),
                                r.getString(10)));
                if (!value.receipt().operation().equals(operation) || !value.receipt().resource().equals(resource)) {
                    throw reject(Status.CONFLICT, "ORIGINAL_RECEIPT_CONFLICT");
                }
                return Optional.of(value);
            }
        }
    }

    private void lockOrder(Connection c, PreparedCall p) throws SQLException {
        try (var s = statement(c,
                "SELECT currency,refundable_minor,version FROM cfa_refund.orders WHERE authority_id=? AND tenant_id=? "
                + "AND application_id=? AND account_id=? AND order_id=? FOR UPDATE")) {
            bind(s, domain.authorityId(), domain.tenantId(), domain.applicationId(), account,
                    p.finalParameters().orderId());
            try (var r = s.executeQuery()) {
                if (!r.next() || !"CNY".equals(r.getString(1)) || r.getLong(2) < p.finalParameters().amountMinor()
                        || r.getLong(3) != p.finalParameters().expectedOrderVersion() || r.getLong(3) == Long.MAX_VALUE) {
                    throw reject(Status.DENIED, "ORDER_PRECONDITION_FAILED");
                }
            }
        }
    }

    private void mutate(Connection c, PreparedCall p) throws SQLException {
        try (var s = statement(c, MUTATION_SQL)) {
            RefundParameters v = p.finalParameters();
            bind(s, v.amountMinor(), domain.authorityId(), domain.tenantId(), domain.applicationId(), account,
                    v.orderId(), v.expectedOrderVersion(), v.amountMinor());
            requireOne(s.executeUpdate());
        }
    }

    private void insertRefund(Connection c, PreparedCall p, ApprovalFact af, String refundId) throws SQLException {
        BusinessKey k = p.operation().identity();
        try (var s = statement(c, REFUND_SQL)) {
            bind(s, k.targetAuthorityId(), k.tenantId(), k.applicationId(), k.namespace(), k.businessKey(), account,
                    p.finalParameters().orderId(), refundId, p.finalParameters().amountMinor(), p.digest(), af.digest());
            requireOne(s.executeUpdate());
        }
    }

    private long advance(Connection c, long prior) throws SQLException {
        try (var s = statement(c,
                "UPDATE cfa_refund.security_guard SET security_revision=? WHERE authority_id=? AND tenant_"
                + "id=? AND application_id=? AND security_revision=?")) {
            bind(s, Math.addExact(prior, 1), domain.authorityId(), domain.tenantId(), domain.applicationId(), prior);
            requireOne(s.executeUpdate());
            return prior + 1;
        }
    }

    private void requireDomain(BusinessKey key, TargetResource resource) {
        Objects.requireNonNull(key);
        if (!domain.authorityId().equals(key.targetAuthorityId()) || !domain.tenantId().equals(key.tenantId())
                || !domain.applicationId().equals(key.applicationId())) {
            throw new IllegalArgumentException("Business key outside configured target authority");
        }
        requireResource(resource);
    }

    private void requireResource(TargetResource resource) {
        Objects.requireNonNull(resource);
        if (!"ORDER".equals(resource.kind()) || !domain.authorityId().equals(resource.targetAuthorityId())
                || !domain.tenantId().equals(resource.tenantId())
                || !domain.applicationId().equals(resource.applicationId()) || !account.equals(resource.accountId())
                || !access.resourceNamespace().equals(resource.namespace())) {
            throw new IllegalArgumentException("Target outside configured authority/account/resource namespace");
        }
    }

    private static void requireOrder(TargetResource resource, RefundParameters parameters) {
        if (!resource.resourceId().equals(parameters.orderId())) {
            throw new IllegalArgumentException("Wrong exact order resource");
        }
    }

    private static void requireRevision(long actual, long expected) {
        if (actual != expected || actual == Long.MAX_VALUE) {
            throw reject(Status.CONFLICT, "SECURITY_REVISION_CONFLICT");
        }
    }

    private static void requireBefore(Instant now, Instant... deadlines) {
        for (Instant limit : deadlines) {
            if (!now.isBefore(limit)) {
                throw reject(Status.DENIED, "AUTHORIZATION_DEADLINE_ELAPSED");
            }
        }
    }

    private static void requireOne(int rows) {
        if (rows != 1) {
            throw reject(Status.CONFLICT, "TARGET_UPDATE_CONFLICT");
        }
    }

    private byte[] seal(Material material) {
        return MaterialEnvelope.seal(material, protection.identity(), protection.writeKey());
    }

    private byte[] open(byte[] stored, String digest, String schema) {
        byte[] bytes = MaterialEnvelope.open(stored, protection.identity(), digest, schema, protection.readKeys());
        if (bytes.length > 256 * 1024) {
            throw reject(Status.CONFLICT, "TARGET_MATERIAL_BOUND");
        }
        return bytes;
    }

    private static Instant now(Connection c) throws SQLException {
        try (var s = c.prepareStatement("SELECT clock_timestamp()");
                var r = s.executeQuery()) {
            r.next();
            return r.getTimestamp(1).toInstant();
        }
    }

    private PreparedStatement statement(Connection c, String sql) throws SQLException {
        PreparedStatement s = c.prepareStatement(sql);
        s.setQueryTimeout(timeoutMillis / 1000);
        return s;
    }

    private static void bindKey(PreparedStatement s, BusinessKey k) throws SQLException {
        bind(s, k.targetAuthorityId(), k.tenantId(), k.applicationId(), k.namespace(), k.businessKey());
    }

    private static void bind(PreparedStatement s, Object... values) throws SQLException {
        for (int i = 0; i < values.length; i++) {
            Object value = values[i];
            s.setObject(i + 1, value instanceof Instant instant ? instant.atOffset(ZoneOffset.UTC) : value);
        }
    }

    // observational work performs no mutation but still needs a read-write transaction for FOR SHARE.
    private <T> Result<T> transaction(boolean observational, SqlWork<T> work) {
        Connection c = null;
        boolean active = false, commitStarted = false, resolved = false;
        int isolation = Connection.TRANSACTION_READ_COMMITTED;
        boolean originalReadOnly = false;
        T observed = null;
        boolean readCompleted = false;
        try {
            c = dataSource.getConnection();
            if (deployment != null) {
                PostgresRefundDatabaseAccess.verifyBorrowed(c, deployment, timeoutMillis / 1000);
            }
            if (!c.getAutoCommit()) {
                throw new SQLException("Borrowed connection already has an owner");
            }
            isolation = c.getTransactionIsolation();
            originalReadOnly = c.isReadOnly();
            c.setReadOnly(false);
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            c.setAutoCommit(false);
            active = true;
            try (var s = c.prepareStatement(
                    "SELECT set_config('search_path','pg_catalog',true),set_config('statement_timeout',?,true),"
                    + "set_config('lock_timeout',?,true)")) {
                bind(s, Integer.toString(timeoutMillis), Integer.toString(timeoutMillis));
                s.execute();
            }
            PostgresConnectionScope.requireDurableCommit(c, timeoutMillis / 1000);
            observed = Objects.requireNonNull(work.apply(c));
            readCompleted = observational;
            commitStarted = true;
            c.commit();
            resolved = true;
            return Result.confirmed(observed);
        } catch (Rejected rejected) {
            resolved = rollback(c, active);
            return resolved
                    ? Result.failed(rejected.status, rejected.code)
                    : Result.failed(Status.UNCONFIRMED, "TRANSACTION_UNCONFIRMED");
        } catch (SQLException | RuntimeException failure) {
            boolean rolledBack = rollback(c, active);
            // A rollback after an uncertain commit cannot establish whether that commit succeeded.
            resolved = !commitStarted && rolledBack;
            if (readCompleted) {
                return Result.confirmed(observed);
            }
            if (observational) {
                return Result.failed(Status.UNKNOWN, "TARGET_OBSERVATION_UNAVAILABLE");
            }
            return Result.failed(commitStarted || !resolved ? Status.UNCONFIRMED : Status.ATTEMPT_ROLLED_BACK,
                    commitStarted ? "COMMIT_UNCONFIRMED" : "TARGET_ATTEMPT_FAILED");
        } finally {
            // A confirmed commit/result is never replaced by restoration/close failure.
            // An uncertain handle is aborted before it can be returned to a pool.
            if (c != null) {
                boolean safe = resolved;
                if (safe) {
                    try {
                        c.setAutoCommit(true);
                        c.setReadOnly(originalReadOnly);
                        c.setTransactionIsolation(isolation);
                    } catch (SQLException | RuntimeException failure) {
                        safe = false;
                    }
                }
                if (!safe) {
                    try {
                        c.abort(Runnable::run);
                        safe = true;
                    } catch (SQLException | RuntimeException ignored) {
                    }
                }
                if (safe) {
                    try {
                        c.close();
                    } catch (SQLException | RuntimeException ignored) {
                    }
                }
            }
        }
    }

    private static boolean rollback(Connection c, boolean active) {
        if (c == null) {
            return true;
        }
        if (!active) {
            return false;
        }
        try {
            c.rollback();
            return true;
        } catch (SQLException | RuntimeException ignored) {
            return false;
        }
    }

    private static Rejected reject(Status status, String code) {
        return new Rejected(status, code);
    }

    private static final class Rejected extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final Status status;
        final String code;

        Rejected(Status status, String code) {
            super(code);
            this.status = status;
            this.code = code;
        }
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T apply(Connection c) throws SQLException;
    }

    @Override
    public String toString() {
        return "PostgresRefundAuthority[redacted]";
    }
}
