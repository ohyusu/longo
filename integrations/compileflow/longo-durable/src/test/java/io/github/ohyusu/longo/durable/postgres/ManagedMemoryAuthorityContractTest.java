package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.durable.session.TrustedOwner;
import io.github.ohyusu.longo.protocol.decode.CommandReadContext;
import java.util.EnumSet;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Admission dispatch and current policy regression; no database execution is claimed here. */
class ManagedMemoryAuthorityContractTest {
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor(
            "memory-authority-test", "owner", CommandIntentInput.ActorKind.SERVICE);
    @Test void contributionAndRevocationRetainTheirOwnOriginalSessionContext() {
        var target = SessionRef.of("memory-command-scope", "memory-session");
        var contribute = new CommandReadContext.ContributeMemory(target, ACTOR, Optional.empty());
        var revoke = new CommandReadContext.RevokeMemorySource(target, ACTOR, Optional.empty());
        assertEquals(CommandReceipt.Kind.CONTRIBUTE_MEMORY, PostgresSessionCommands.kind(contribute));
        assertEquals(CommandReceipt.Kind.REVOKE_MEMORY_SOURCE, PostgresSessionCommands.kind(revoke));
        assertEquals(target, PostgresSessionCommands.session(contribute));
        assertEquals(target, PostgresSessionCommands.session(revoke));
        assertEquals(target.scope(), PostgresSessionCommands.scope(contribute));
        assertEquals(target.scope(), PostgresSessionCommands.scope(revoke));
    }
    @Test void readAndUseNeverGrantContributionOrRevocation() {
        var grants = EnumSet.of(TrustedOwner.Action.READ, TrustedOwner.Action.USE_MEMORY);
        var owner = new TrustedOwner(ACTOR, "sha256:" + "a".repeat(64), grants::contains);
        owner.require(TrustedOwner.Action.READ); owner.require(TrustedOwner.Action.USE_MEMORY);
        for (var action : new TrustedOwner.Action[]{TrustedOwner.Action.CONTRIBUTE_MEMORY, TrustedOwner.Action.REVOKE_MEMORY_SOURCE})
            assertEquals(Reason.UNAUTHORIZED, assertThrows(SessionAuthorityException.class, () -> owner.require(action)).reason());
        grants.add(TrustedOwner.Action.CONTRIBUTE_MEMORY); owner.require(TrustedOwner.Action.CONTRIBUTE_MEMORY);
        grants.remove(TrustedOwner.Action.USE_MEMORY);
        assertEquals(Reason.UNAUTHORIZED, assertThrows(SessionAuthorityException.class, () -> owner.require(TrustedOwner.Action.USE_MEMORY)).reason());
    }
    @Test void memoryPreconditionsRetainTheirDistinctDomainReasons() {
        assertReason("memory.revision-conflict", Reason.MEMORY_REVISION_CONFLICT);
        assertReason("memory.source-invalidated", Reason.MEMORY_SOURCE_INVALIDATED);
        assertReason("memory.scope-closed", Reason.MEMORY_SCOPE_CLOSED);
        assertReason("memory.provenance-unavailable", Reason.MEMORY_PROVENANCE_UNAVAILABLE);
    }
    @Test void observationCapacityAndUnknownIntegrityDoNotBecomeKnownCommandPreconditions() {
        for (var code : new String[]{"memory.capacity-exceeded", "memory.source-closure-capacity"}) {
            var refused = PostgresSessionMemory.refused(code);
            assertEquals(Reason.CAPACITY_EXCEEDED, PostgresSessionAuthority.memoryFailure(refused, false).reason());
            assertEquals(Reason.OBSERVATION_CAPACITY, PostgresSessionAuthority.memoryFailure(refused, true).reason());
        }
        assertReason("memory.unrecognized-failure", Reason.INTEGRITY_FAILURE);
    }
    private static void assertReason(String code, Reason reason) {
        assertEquals(reason, PostgresSessionAuthority.memoryFailure(PostgresSessionMemory.refused(code), false).reason());
    }
}
