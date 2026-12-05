package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.CommandLookup;
import io.github.ohyusu.longo.api.session.CommandLookupRef;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.SessionAccess;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.Objects;
import java.util.concurrent.CompletionStage;

/** Borrowed access to the configured S1 authority; never creates a second Session. */
final class WorkspaceResourceCreation {
    private final SessionAccess authority;

    WorkspaceResourceCreation(SessionAccess trustedAuthority) {
        authority = Objects.requireNonNull(trustedAuthority, "trustedAuthority");
    }

    CompletionStage<Verified> verify(CommandLookupRef originalLookup, SessionRef expectedSession) {
        Objects.requireNonNull(originalLookup, "originalLookup");
        Objects.requireNonNull(expectedSession, "expectedSession");
        return authority.creationCommand(originalLookup).thenApply(observed -> {
            if (!observed.scope().equals(originalLookup.scope()) || observed.status() != CommandLookup.Status.FOUND)
                throw new IllegalStateException("Original creation acceptance is not confirmed");
            CommandReceipt receipt = observed.commandView().orElseThrow().receipt();
            SessionRef assigned;
            if (receipt.kind() == CommandReceipt.Kind.CREATE_SESSION
                    && receipt.result() instanceof CommandReceipt.SessionCreated created) assigned = created.sessionRef();
            else if (receipt.kind() == CommandReceipt.Kind.FORK_SESSION
                    && receipt.result() instanceof CommandReceipt.SessionForked forked) assigned = forked.sessionRef();
            else throw new IllegalStateException("Original command does not create this Session");
            if (!receipt.commandRef().scope().equals(originalLookup.scope()) || !assigned.equals(expectedSession))
                throw new IllegalStateException("Original creation target does not match the Product binding");
            return new Verified(originalLookup, assigned, receipt.commandRef(), receipt.kind(),
                    CommandReceiptCodec.encode(receipt).digest());
        });
    }

    /** Re-observes the retained original lookup; an on-disk receipt is never a current permission. */
    CompletionStage<WorkspaceResourcePreparation.CommittedResourcePlan> recover(ProductResourceStore store, SessionId originalOwner) {
        var retained = store.readResourceCreation(originalOwner);
        return verify(retained.lookup(), retained.session())
                .thenApply(verified -> store.readCommittedResourcePlan(originalOwner, verified));
    }

    /** Obtained only by an original lookup. This proves neither current resource authority nor Git readiness. */
    static final class Verified {
        private final CommandLookupRef lookup;
        private final SessionRef session;
        private final CommandRef command;
        private final CommandReceipt.Kind kind;
        private final String receiptDigest;
        private Verified(CommandLookupRef lookup, SessionRef session, CommandRef command, CommandReceipt.Kind kind, String receiptDigest) {
            this.lookup = lookup;
            this.session = session; this.command = command; this.kind = kind; this.receiptDigest = receiptDigest;
        }
        CommandLookupRef lookup() { return lookup; }
        SessionRef session() { return session; }
        CommandRef command() { return command; }
        CommandReceipt.Kind kind() { return kind; }
        String receiptDigest() { return receiptDigest; }
    }
}
