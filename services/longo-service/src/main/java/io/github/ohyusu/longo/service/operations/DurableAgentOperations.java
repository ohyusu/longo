package io.github.ohyusu.longo.service.operations;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.durable.DurableAgentHost;
import io.github.ohyusu.longo.durable.DurableAgentRecovery.ToolInspection;
import io.github.ohyusu.longo.durable.DurableAgentRecovery.ToolResultResolution;
import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import io.github.ohyusu.longo.durable.business.BusinessOperation;
import io.github.ohyusu.longo.durable.business.BusinessProof;
import io.github.ohyusu.longo.http.ManagementPrincipal;
import io.github.ohyusu.longo.http.ManagementPrincipal.Permission;
import io.github.ohyusu.longo.service.DomainKey;
import com.alibaba.compileflow.durable.api.DurableOperatorService;
import com.alibaba.compileflow.durable.api.work.ActiveWorkPage;
import com.alibaba.compileflow.durable.api.work.ActiveWorkQuery;
import com.alibaba.compileflow.durable.api.audit.AuditPrincipal;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.api.timeline.ProcessTimelinePage;
import com.alibaba.compileflow.durable.api.timeline.ProcessTimelineQuery;
import com.alibaba.compileflow.durable.api.validation.DurableIdentifiers;
import com.alibaba.compileflow.durable.api.validation.DurableNumbers;
import java.util.Objects;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Borrowed enterprise operations for one registered execution domain.
 *
 * <p>Use this same gate from HTTP, Spring controllers or RPC. Authentication, original Run/resource
 * ownership, exact-version business proof queries and audit export belong to the Host. This class
 * does not dispatch Tools, create workers, own resources or maintain another command/result ledger.
 * CF remains the authority for revision conflicts, idempotent resolution and termination.</p>
 *
 * <p>The current-authority predicate must reauthenticate the original credential and require the
 * same stable identity and requested permission. It is checked after external reads and immediately
 * before retained-result mutations. This is not an atomic transaction with an external authorization
 * service: revocation or response loss after a commit never means that committed facts were undone.</p>
 */
public final class DurableAgentOperations {
    private final DomainKey domain;
    private final DurableOperatorService operator;
    private final BiFunction<RunId, String, ToolInspection> inspection;
    private final BiFunction<ToolResultResolution, Runnable, ProcessRun> confirmation;
    private final AccessPolicy access;
    private final ProofResolver proofs;
    private final AuditSink audit;

    /**
     * Creates a gate over an already assembled Host; all collaborators remain borrowed.
     * @param domain exact registered tenant/application
     * @param host original domain Host, never selected from untrusted request fields
     * @param access current original-Run and business-resource authorization
     * @param proofs resolver for the original frozen binding, never a latest-version fallback
     * @param audit required bounded audit export; CF also retains its own resolution audit
     */
    public DurableAgentOperations(DomainKey domain, DurableAgentHost host, AccessPolicy access,
            ProofResolver proofs, AuditSink audit) {
        this(domain, Objects.requireNonNull(host, "host").operator(), host.recovery()::inspectTool,
                host.recovery()::confirmToolResult, access, proofs, audit);
    }

    /**
     * Creates a gate from two capabilities borrowed from the same original application's Host.
     * Trusted assembly must supply both from the same registered domain; no caller may select them.
     * @param domain exact registered tenant/application
     * @param operator original native operator, without lifecycle ownership
     * @param recovery original Longo recovery retaining Managed result-selection semantics
     * @param access current original-Run and resource authorization
     * @param proofs original frozen binding proof resolver
     * @param audit existing enterprise audit export
     */
    public DurableAgentOperations(DomainKey domain, DurableOperatorService operator,
            io.github.ohyusu.longo.durable.DurableAgentRecovery recovery, AccessPolicy access,
            ProofResolver proofs, AuditSink audit) {
        this(domain, operator, Objects.requireNonNull(recovery, "recovery")::inspectTool,
                recovery::confirmToolResult, access, proofs, audit);
    }

    // Finite boundary seam for authorization/routing tests; production always borrows the original Host.
    DurableAgentOperations(DomainKey domain, DurableOperatorService operator,
            BiFunction<RunId, String, ToolInspection> inspection,
            BiFunction<ToolResultResolution, Runnable, ProcessRun> confirmation, AccessPolicy access,
            ProofResolver proofs, AuditSink audit) {
        this.domain = Objects.requireNonNull(domain, "domain");
        this.operator = Objects.requireNonNull(operator, "operator");
        this.inspection = Objects.requireNonNull(inspection, "inspection");
        this.confirmation = Objects.requireNonNull(confirmation, "confirmation");
        this.access = Objects.requireNonNull(access, "access");
        this.proofs = Objects.requireNonNull(proofs, "proofs");
        this.audit = Objects.requireNonNull(audit, "audit");
    }

    /** @return the fixed domain; this value does not authenticate a caller */
    public DomainKey domain() {
        return domain;
    }

    /**
     * Reads payload-blind state after original-Run authorization.
     * @param principal already authenticated management identity
     * @param runId exact original Run
     * @param currentAuthority current stable-identity and permission check
     * @return retained state; absence does not prove that admission never committed
     */
    public Optional<ProcessRun> getRun(ManagementPrincipal principal, RunId runId,
            Predicate<Permission> currentAuthority) {
        checkRun(principal, runId, Permission.READ_OPERATIONS, currentAuthority);
        Optional<ProcessRun> result = operator.getRun(nativeId(runId));
        checkRun(principal, runId, Permission.READ_OPERATIONS, currentAuthority);
        return result.map(run -> requireOwner(runId, run));
    }

    /**
     * Lists a bounded native unresolved-work page for an authorized original Run.
     * @param principal already authenticated management identity
     * @param query native bounded Run query; no global enumeration is exposed
     * @param currentAuthority current stable-identity and permission check
     * @return native page, without input or result payloads
     */
    public ActiveWorkPage listActiveWork(ManagementPrincipal principal, ActiveWorkQuery query,
            Predicate<Permission> currentAuthority) {
        RunId runId = new RunId(Objects.requireNonNull(query, "query").runId().value());
        checkRun(principal, runId, Permission.READ_OPERATIONS, currentAuthority);
        ActiveWorkPage result = operator.listActiveWork(query);
        checkRun(principal, runId, Permission.READ_OPERATIONS, currentAuthority);
        return result;
    }

    /**
     * Lists a bounded native Timeline page for an authorized original Run.
     * @param principal already authenticated management identity
     * @param query native frozen-snapshot query
     * @param currentAuthority current stable-identity and permission check
     * @return native payload-blind page
     */
    public ProcessTimelinePage listTimeline(ManagementPrincipal principal, ProcessTimelineQuery query,
            Predicate<Permission> currentAuthority) {
        RunId runId = new RunId(Objects.requireNonNull(query, "query").runId().value());
        checkRun(principal, runId, Permission.READ_OPERATIONS, currentAuthority);
        ProcessTimelinePage result = operator.listTimeline(query);
        checkRun(principal, runId, Permission.READ_OPERATIONS, currentAuthority);
        return result;
    }

    /**
     * Inspects the original final Tool payload under its independent permission and resource policy.
     * @param principal already authenticated management identity
     * @param runId original Run
     * @param effectId original canonical native Effect identity
     * @param currentAuthority current stable-identity and permission check
     * @return original immutable invocation and binding; never current replacement configuration
     */
    public ToolInspection inspectTool(ManagementPrincipal principal, RunId runId, String effectId,
            Predicate<Permission> currentAuthority) {
        String exact = DurableIdentifiers.requireCanonicalUuid(effectId, "effectId");
        checkRun(principal, runId, Permission.INSPECT_RECOVERY_PAYLOAD, currentAuthority);
        ToolInspection original = Objects.requireNonNull(inspection.apply(runId, exact), "original inspection");
        if (!original.invocation().runId().equals(runId)) {
            throw new IllegalStateException("Original Tool inspection belongs to another Run");
        }
        checkTool(principal, original, Permission.INSPECT_RECOVERY_PAYLOAD, currentAuthority);
        return original;
    }

    /**
     * Queries server-selected original-operation proof and submits a known result through Longo/CF.
     * An Effect need not still appear in ActiveWork: an ACK-loss retry must reach native idempotence.
     * Unknown, missing, conflicting or non-execution evidence never grants a new dispatch here.
     * @param principal already authenticated management identity; never a body-supplied actor
     * @param command original occurrence/revision and bounded audit metadata only
     * @param currentAuthority current stable-identity and permission check
     * @return current native Run plus the separate Tool outcome, without the result payload
     */
    public Reconciliation reconcile(ManagementPrincipal principal, ReconcileCommand command,
            Predicate<Permission> currentAuthority) {
        ReconcileCommand request = Objects.requireNonNull(command, "command");
        checkRun(principal, request.runId(), Permission.RECONCILE_TOOL_RESULT, currentAuthority);
        ToolInspection original = inspectTool(principal, request.runId(), request.effectId(), currentAuthority);
        Runnable guard = () -> {
            checkTool(principal, original, Permission.INSPECT_RECOVERY_PAYLOAD, currentAuthority);
            checkTool(principal, original, Permission.RECONCILE_TOOL_RESULT, currentAuthority);
        };
        guard.run();
        BoundProofQuery bound = proofs.resolve(domain, original);
        guard.run();
        if (bound == null || !original.bindingDigest().equals(bound.bindingDigest())) {
            throw new IllegalStateException("Original business recovery binding is unavailable or different");
        }
        BusinessOperation expected = bound.operation();
        if (!expected.equals(BusinessOperation.of(expected.scope(), expected.resourceKey(), expected.businessKey(),
                original.invocation()))) {
            throw new IllegalStateException("Business recovery identity does not bind the original final invocation");
        }
        BusinessProof proof = bound.query().get();
        guard.run();
        if (proof == null) proof = BusinessProof.unresolved(expected, BusinessProof.Kind.UNVERIFIABLE);
        if (!expected.equals(proof.operation())) {
            throw new IllegalStateException("Business proof belongs to another original operation");
        }
        if (proof.kind() != BusinessProof.Kind.OPERATION_RESULT) {
            ProcessRun run = currentRun(request.runId());
            guard.run();
            audit.record(new AuditEvent(domain, principal, request, AuditStage.PROOF_UNRESOLVED, proof.kind(),
                    Optional.empty()));
            guard.run();
            return new Reconciliation(run, proof.kind(), Optional.empty(), false);
        }
        ToolResult result = proof.result().orElseThrow();
        Optional<ToolResult.Outcome> outcome = Optional.of(result.outcome());
        audit.record(new AuditEvent(domain, principal, request, AuditStage.CONFIRMING_RESULT, proof.kind(), outcome));
        guard.run();
        ProcessRun run = confirmation.apply(new ToolResultResolution(original.invocation(), request.effectId(),
                request.expectedReviewRevision(), result, actor(principal), request.reason(), request.auditContextId()),
                guard);
        guard.run();
        run = requireOwner(request.runId(), run);
        audit.record(new AuditEvent(domain, principal, request, AuditStage.RESULT_SUBMITTED, proof.kind(), outcome));
        guard.run();
        return new Reconciliation(run, proof.kind(), outcome, true);
    }

    private ProcessRun currentRun(RunId runId) {
        return requireOwner(runId, operator.getRun(nativeId(runId))
                .orElseThrow(() -> new IllegalStateException("Original Run is not available")));
    }

    private void checkRun(ManagementPrincipal principal, RunId runId, Permission permission,
            Predicate<Permission> currentAuthority) {
        Objects.requireNonNull(runId, "runId");
        requireCurrent(principal, permission, currentAuthority);
        if (!access.mayAccessRun(principal, domain, runId, permission)) {
            throw new SecurityException("Original Run access denied");
        }
        requireCurrent(principal, permission, currentAuthority);
    }

    private void checkTool(ManagementPrincipal principal, ToolInspection original, Permission permission,
            Predicate<Permission> currentAuthority) {
        checkRun(principal, original.invocation().runId(), permission, currentAuthority);
        if (!access.mayAccessTool(principal, domain, original, permission)) {
            throw new SecurityException("Original business resource access denied");
        }
        requireCurrent(principal, permission, currentAuthority);
    }

    private void requireCurrent(ManagementPrincipal principal, Permission permission,
            Predicate<Permission> currentAuthority) {
        Objects.requireNonNull(principal, "principal");
        Objects.requireNonNull(currentAuthority, "currentAuthority");
        if (!domain.tenant().equals(principal.tenant()) || !domain.application().equals(principal.application())
                || !principal.permissions().contains(permission)) {
            throw new SecurityException("Management domain or permission denied");
        }
        final boolean current;
        try {
            current = currentAuthority.test(permission);
        } catch (RuntimeException unavailable) {
            throw new SecurityException("Current management authority is unavailable");
        }
        if (!current) throw new SecurityException("Current management authority denied");
    }

    private AuditPrincipal actor(ManagementPrincipal principal) {
        var actor = principal.actor();
        return new AuditPrincipal("management:" + BusinessOperation.digest(domain.tenant(), domain.application(),
                actor.issuerId(), actor.subjectId(), actor.kind().name()));
    }

    private static ProcessRunId nativeId(RunId runId) {
        return new ProcessRunId(Objects.requireNonNull(runId, "runId").value());
    }

    private static ProcessRun requireOwner(RunId runId, ProcessRun run) {
        if (run == null || !nativeId(runId).equals(run.runId())) {
            throw new IllegalStateException("Native result belongs to another Run");
        }
        return run;
    }

    /** Host checks current ownership; UUID knowledge alone never establishes access. */
    public interface AccessPolicy {
        /**
         * @param principal authenticated stable actor
         * @param domain fixed registered domain
         * @param runId original Run, before any native read
         * @param permission requested operation
         * @return whether this actor may access the original Run in this domain now
         */
        boolean mayAccessRun(ManagementPrincipal principal, DomainKey domain, RunId runId, Permission permission);

        /**
         * @param principal authenticated stable actor
         * @param domain fixed registered domain
         * @param original retained final invocation and original binding
         * @param permission requested payload/reconciliation operation
         * @return whether this actor may access the invocation's original business resource now
         */
        boolean mayAccessTool(ManagementPrincipal principal, DomainKey domain, ToolInspection original,
                Permission permission);
    }

    /** Resolves original metadata only; the query remains a separate borrowed read operation. */
    @FunctionalInterface
    public interface ProofResolver {
        /**
         * @param domain fixed registered domain
         * @param original exact original binding and final invocation
         * @return matching versioned proof query, or null if the original binding is unavailable
         */
        BoundProofQuery resolve(DomainKey domain, ToolInspection original);
    }

    /**
     * Server-selected original-operation query. Its creation does not authenticate evidence.
     * @param bindingDigest exact registered original binding, never a latest alias
     * @param operation original trusted scope/resource/key bound to the exact final input
     * @param query bounded read of that operation; no dispatch, retry or cancellation side effect
     */
    public record BoundProofQuery(String bindingDigest, BusinessOperation operation, Supplier<BusinessProof> query) {
        /** Validates supplied trusted adapter metadata, not its authorization. */
        public BoundProofQuery {
            bindingDigest = DurableBindingIdentities.requireDigest(bindingDigest, "bindingDigest");
            operation = Objects.requireNonNull(operation, "operation");
            query = Objects.requireNonNull(query, "query");
        }

        @Override
        public String toString() {
            return "BoundProofQuery[redacted]";
        }
    }

    /**
     * External command contains no actor, result, continuation or business identity override.
     * @param runId exact original Run
     * @param effectId canonical original Effect
     * @param expectedReviewRevision original observed authority generation
     * @param reason bounded operator reason
     * @param auditContextId optional external audit correlation
     */
    public record ReconcileCommand(RunId runId, String effectId, long expectedReviewRevision, String reason,
            String auditContextId) {
        /** Validates native occurrence and audit bounds before any I/O. */
        public ReconcileCommand {
            nativeId(runId);
            effectId = DurableIdentifiers.requireCanonicalUuid(effectId, "effectId");
            expectedReviewRevision = DurableNumbers.requireNonNegative(expectedReviewRevision, "expectedReviewRevision");
            reason = DurableIdentifiers.requireHumanText(reason, "reason", DurableIdentifiers.MAX_REASON_CHARACTERS);
            auditContextId = DurableIdentifiers.optionalIdentity(auditContextId, "auditContextId",
                    DurableIdentifiers.MAX_AUDIT_CONTEXT_ID_CHARACTERS);
        }

        @Override
        public String toString() {
            return "ReconcileCommand[redacted]";
        }
    }

    /**
     * Result submission is distinct from domain business success, Agent adoption and Run continuation.
     * @param run current native Run, including its unchanged terminal state when stopped
     * @param proofKind business evidence classification
     * <p>A SUCCEEDED Tool may carry a domain REJECTED receipt. Interpret business status through the
     * original business contract; neither this value nor Run SUCCEEDED proves business success.</p>
     * @param toolOutcome known original Tool outcome, absent for unresolved proof
     * @param resultSubmitted whether native result submission returned; not a new dispatch or adoption assertion
     */
    public record Reconciliation(ProcessRun run, BusinessProof.Kind proofKind,
            Optional<ToolResult.Outcome> toolOutcome, boolean resultSubmitted) {
        /** Checks the closed relationship between submitted results and evidence. */
        public Reconciliation {
            Objects.requireNonNull(run, "run");
            Objects.requireNonNull(proofKind, "proofKind");
            toolOutcome = Objects.requireNonNull(toolOutcome, "toolOutcome");
            if (resultSubmitted != (proofKind == BusinessProof.Kind.OPERATION_RESULT)
                    || resultSubmitted != toolOutcome.isPresent()
                    || toolOutcome.filter(value -> value == ToolResult.Outcome.UNKNOWN).isPresent()) {
                throw new IllegalArgumentException("Invalid reconciliation outcome");
            }
        }
    }

    /** Audit notifications describe boundaries; they are not an additional result ledger. */
    public enum AuditStage {
        /** No known result was available; no resolution was submitted. */
        PROOF_UNRESOLVED,
        /** A verified original result is about to enter the existing native protocol. */
        CONFIRMING_RESULT,
        /** Native submission returned, without asserting business success or Agent adoption. */
        RESULT_SUBMITTED
    }

    /**
     * Payload-free export to the Host's existing audit system.
     * @param domain fixed original domain
     * @param principal authenticated actor whose stable identity also derives the native audit digest
     * @param command exact original occurrence/revision and audit metadata
     * @param stage observed boundary
     * @param proofKind business evidence classification
     * @param toolOutcome known Tool outcome, if any
     */
    public record AuditEvent(DomainKey domain, ManagementPrincipal principal, ReconcileCommand command,
            AuditStage stage, BusinessProof.Kind proofKind, Optional<ToolResult.Outcome> toolOutcome) {}

    /** Required Host export; a failed pre-submission export prevents native submission. */
    @FunctionalInterface
    public interface AuditSink {
        /**
         * @param event bounded metadata, without Tool input, proof or result payloads
         */
        void record(AuditEvent event);
    }
}
