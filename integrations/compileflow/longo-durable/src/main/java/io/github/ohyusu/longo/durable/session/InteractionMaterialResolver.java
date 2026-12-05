package io.github.ohyusu.longo.durable.session;

import io.github.ohyusu.longo.api.session.PreparedCallView;
import io.github.ohyusu.longo.durable.material.CommandTrust;
import io.github.ohyusu.longo.durable.material.PreparedCall;
import io.github.ohyusu.longo.durable.material.PreparedOperation;
import io.github.ohyusu.longo.durable.material.PreparedOperationSource;
import io.github.ohyusu.longo.durable.material.WorkspaceTarget;

/**
 * First-party local retained material / publication resolver; never trusts Wait attributes as code authority.
 * @hidden
 */
public interface InteractionMaterialResolver {
    /**
     * Resolver that fails every lookup with the closed UNSUPPORTED authority reason.
     */
    InteractionMaterialResolver UNAVAILABLE = new InteractionMaterialResolver() {
        public PreparedCall preparedCall(String ref) {
            throw unavailable();
        }

        public CommandTrust commandTrust(String ref) {
            throw unavailable();
        }

        public PreparedCallView.Implementation implementation(PreparedCall value) {
            throw unavailable();
        }

        private RuntimeException unavailable() {
            return new SessionAuthorityException(SessionAuthorityException.Reason.UNSUPPORTED);
        }
    };

    /**
     * Resolves the original immutable call from trusted retained material.
     *
     * @param ref exact content reference of the original PreparedCall
     * @return the decoded and verified original call, without granting current execution authority
     */
    PreparedCall preparedCall(String ref);

    /** Resolves a closed original preparation; the original PG resolver remains the default. */
    default PreparedOperation preparedOperation(String ref) {
        return preparedCall(ref);
    }

    /**
     * Resolves the retained Workspace relationship from the original full Session and registered slot.
     * The original creation receipt, store, plan and execution domain must be verified independently
     * of the proposed target. This historical association grants no current access or execution.
     */
    default WorkspaceTarget originalWorkspaceTarget(PreparedOperationSource original, String resourceSlot) {
        throw new SessionAuthorityException(SessionAuthorityException.Reason.UNSUPPORTED);
    }

    /** Current resource disclosure view for the actual authenticated approver, independent of Session ownership. */
    default String operationViewRef(TrustedInteractionActor viewer, PreparedOperation original) {
        throw new SessionAuthorityException(SessionAuthorityException.Reason.UNSUPPORTED);
    }

    /** Current permission for the original target and exact intent shown on an approval page. */
    default boolean permitsOperationView(TrustedInteractionActor viewer, PreparedOperation original) { return false; }

    /**
     * Resolves the retained authentication facts of the original command.
     *
     * @param ref exact content reference of the original command-trust material
     * @return verified original authentication facts, independent of current permission
     */
    CommandTrust commandTrust(String ref);

    /**
     * Resolves implementation identity from the trusted publication associated with the original call.
     *
     * @param value verified original PreparedCall whose published implementation is inspected
     * @return the publication-derived implementation descriptor
     */
    PreparedCallView.Implementation implementation(PreparedCall value);
}
