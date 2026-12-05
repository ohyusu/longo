package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.DurableStepEvidence;
import io.github.ohyusu.longo.durable.session.EffectDisclosure;
import com.alibaba.compileflow.durable.api.effect.EffectReconcileOutcome;
import com.alibaba.compileflow.durable.runtime.worker.EffectInvocation;
import java.util.Objects;

/** Trusted first-party Workspace composition. Historical identity and current resource permission remain distinct. @hidden */
public interface ManagedWorkspaceHost extends ManagedExecutionHost, ManagedMaterialHost, EffectDisclosure {
    ScopeContext sourceScope();
    SecurityAuthority securityAuthority();
    ActorRef executor();
    /**
     * Authenticates an original Session's local resource association before its materialization
     * becomes observable. Called outside Session transactions; grants neither READY nor execution
     * permission. Hosts without retained local associations need no preload.
     * Implementations must return promptly and bound any synchronous I/O themselves.
     * The bridge limits only the wait for the returned stage by the original Effect deadline;
     * it does not bound work performed before this method returns or cancel the Host's future.
     */
    default java.util.concurrent.CompletionStage<Void> preload(SessionRef original) {
        Objects.requireNonNull(original, "original");
        return java.util.concurrent.CompletableFuture.completedFuture(null);
    }
    /** Original-frame read authority is supplied only by the source runtime; no request resolves a Session. */
    default ToolResult executeRead(VerifiedWorkspaceRead read) {
        throw new IllegalStateException("Workspace reads are not registered");
    }
    RuntimeEvidence materializationRuntime(ReleaseManifest release, DurableStepEvidence actualStep,
            EffectInvocation actual);
    RuntimeEvidence dispatchRuntime(PreparedWorkspaceMutation original, EffectInvocation actual);

    /** Explicit concrete Host support; existing mutation-only Hosts never inherit command authority. */
    default boolean supportsCommands() { return false; }
    default RuntimeEvidence dispatchRuntime(PreparedWorkspaceCommand original, EffectInvocation actual) {
        throw new IllegalStateException("Workspace command runtime is unavailable");
    }

    /**
     * Called only outside the Session transaction. May authenticate/recover and preload the original creation
     * association for later historical lookup; it grants no current Workspace write permission.
     */
    default WorkspaceTarget prepareWorkspaceTarget(PreparedOperationSource original, String resourceSlot) {
        return originalWorkspaceTarget(original, resourceSlot);
    }

    /**
     * Called while the original authority may hold Session/inbox locks. Must use an already authenticated original
     * association without reentering SessionAccess, acquiring current execution permission or testing READY.
     */
    WorkspaceTarget originalWorkspaceTarget(PreparedOperationSource original, String resourceSlot);

    /** Pure original proposal preparation: no recovery, write, command or target execution is allowed. */
    PreparedWorkspaceMutation prepareMutation(Preparation original);

    /** Rechecks current full resource identity and permission at every write boundary. */
    ToolResult executeMutation(VerifiedWorkspaceDispatch<PreparedWorkspaceMutation> dispatch);

    /** Observes only the original attempt. Absence/ambiguity remains unknown and never invokes executeMutation. */
    EffectReconcileOutcome<ToolResult> observeMutation(VerifiedWorkspaceReconciliation<PreparedWorkspaceMutation> original);

    /** Pure exact command preparation, without process, recovery or runner probes. */
    default PreparedWorkspaceCommand prepareCommand(Preparation original) {
        throw new IllegalStateException("Workspace command preparation is unavailable");
    }
    default ToolResult executeCommand(VerifiedWorkspaceDispatch<PreparedWorkspaceCommand> dispatch) {
        throw new IllegalStateException("Workspace command execution is unavailable");
    }
    default EffectReconcileOutcome<ToolResult> observeCommand(VerifiedWorkspaceReconciliation<PreparedWorkspaceCommand> original) {
        throw new IllegalStateException("Workspace command observation is unavailable");
    }

    record Preparation(PreparedOperationSource source, WorkspaceTarget target, ToolCall sourceCall) {
        public Preparation {
            Objects.requireNonNull(source);
            Objects.requireNonNull(target);
            Objects.requireNonNull(sourceCall);
        }
        @Override public String toString() { return "WorkspacePreparation[redacted]"; }
    }
}
