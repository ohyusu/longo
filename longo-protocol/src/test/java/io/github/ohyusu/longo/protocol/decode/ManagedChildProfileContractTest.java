package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.profile.*;
import io.github.ohyusu.longo.api.wire.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static io.github.ohyusu.longo.protocol.decode.ManagedMemoryProfileContractTest.*;

class ManagedChildProfileContractTest {
    @Test void preservesTwentyActualBaseCombinationsAndOnlyAddsChildAllowance() throws Exception {
        for (String id : List.of("pg-session", "pg-trusted-write")) {
            var first=read("profile-contract/effective-"+id+".json");
            var pause=EffectiveProfile.withTurnPauseControls(EffectiveProfile.withSessionUpdates(first,7),2);
            var publication=EffectiveProfile.withTurnPublication(pause);
            var reviewed=EffectiveProfile.withTurnPublication(EffectiveProfile.withReviewedSkills(pause));
            var retrieval=EffectiveProfile.withManagedRetrieval(publication,EffectiveProfile.ContextLimits.standard(),List.of("retrieval"));
            var summary=EffectiveProfile.withManagedSummaries(retrieval,List.of("summary"));
            var reviewedSummary=EffectiveProfile.withManagedSummaries(EffectiveProfile.withManagedRetrieval(
                    reviewed,EffectiveProfile.ContextLimits.standard(),List.of("retrieval")),List.of("summary"));
            for (var original:List.of(publication,reviewed,retrieval,summary,reviewedSummary)) {
                for (var base:List.of(original,EffectiveProfile.withManagedMemory(original))) {
                    byte[] before=wrapper(base);
                    var child=EffectiveProfile.withManagedChildSessions(base,3,7);
                    var old=base.value();var next=child.value();
                    assertTrue(next.supports(EffectiveProfile.Capability.CHILD_SESSIONS));assertTrue(next.capabilities().containsAll(old.capabilities()));assertEquals(old.id(),next.id());
                    assertEquals(3,next.limits().session().maxChildSessions());assertEquals(7,next.limits().session().maxChildGoals());
                    assertEquals(old.limits().session().maxAcceptedCommands()+14,next.limits().session().maxAcceptedCommands());
                    assertEquals(old.limits().context(),next.limits().context());assertEquals(old.limits().memory(),next.limits().memory());
                    assertEquals(old.contextCapabilities(),next.contextCapabilities());
                    assertEquals(old.retention(),next.retention());assertEquals(old.controlRecovery(),next.controlRecovery());
                    var oldPg=(EffectiveProfile.PgExecution)old.execution();var newPg=(EffectiveProfile.PgExecution)next.execution();
                    assertEquals(oldPg.transactionDomainRef(),newPg.transactionDomainRef());assertEquals(oldPg.qualificationRef(),newPg.qualificationRef());
                    assertEquals(oldPg.actions(),newPg.actions().stream().filter(a->a!=EffectiveProfile.Action.SUBMIT_CHILD&&a!=EffectiveProfile.Action.SETTLE_CHILD_WORK).toList());
                    assertEquals(old.guarantees(),next.guarantees().stream().filter(g->!g.id().startsWith("cfa.child.")).toList());
                    assertEquals(old.formats().materialReaders(),next.formats().materialReaders().stream().filter(s->!s.startsWith("cfa.child-")).toList());
                    assertEquals(child,ProfileReaderV1.readEffective(wrapper(child),1048576));assertArrayEquals(before,wrapper(base));
                }
            }
        }
    }

    @Test void independentCanonicalVectorsRetainOriginalQualification() throws Exception {
        for (var pair:Map.of("publication", "turn-publication-contract/pg-session-v5.json",
                "reviewed-summary-memory", "managed-memory-profile/pg-session-reviewed-summary-v8.json").entrySet()) {
            var child=EffectiveProfile.withManagedChildSessions(read(pair.getValue()),3,7);
            assertArrayEquals(bytes("managed-child-profile/"+pair.getKey()+"-v9.json"),wrapper(child));
        }
    }

    @Test void incompleteOrContradictoryChildCapabilitiesAreRejected() throws Exception {
        var base=read("turn-publication-contract/pg-session-v5.json");
        var child=EffectiveProfile.withManagedChildSessions(base,3,7);
        String good=text(ProfileCodec.encode(child.value()).bytes());
        for (String bad:List.of(good.replace("cfa.child-adoption/1","cfa.child-adoption/2"),
                good.replace("cfa.child.required-work-barrier","vendor.unproved-barrier"),
                good.replace("SUBMIT_CHILD","USE_MEMORY"),
                good.replace("\"maxChildGoals\":\"7\"","\"maxChildGoals\":\"8\""),
                good.replace("\"maxChildSessions\":\"3\"","\"maxChildSessions\":\"0\""),
                ProfileCapabilityContractTest.withoutCapability(good, "CHILD_SESSIONS"))) {
            assertNotEquals(good,bad);
            assertEquals(ProfileReadException.Reason.INVALID_PROFILE,assertThrows(ProfileReadException.class,
                    ()->ProfileReaderV1.readEffective(signed(bad),1048576)).reason());
        }
        assertThrows(IllegalArgumentException.class,()->EffectiveProfile.withManagedChildSessions(child,3,7));
        assertThrows(IllegalArgumentException.class,()->EffectiveProfile.withManagedChildSessions(base,0,7));
        assertThrows(IllegalArgumentException.class,()->EffectiveProfile.withManagedChildSessions(base,65,7));
        assertThrows(IllegalArgumentException.class,()->EffectiveProfile.withManagedChildSessions(base,3,1025));
    }

    @Test void managedChildNeedsNoParentControlsOrForegroundPublication() throws Exception {
        for (String id:List.of("pg-session","pg-trusted-write")) {
            var base=read("profile-contract/effective-"+id+".json");
            byte[] before=wrapper(base);
            var child=EffectiveProfile.withManagedChildSessions(base,3,7);
            assertEquals(List.of(EffectiveProfile.Capability.CHILD_SESSIONS),child.value().capabilities());
            assertEquals(0,child.value().limits().session().maxSessionUpdates());
            assertEquals(0,child.value().limits().session().maxSessionPauseCauses());
            assertEquals(base.value().limits().session().maxAcceptedCommands()+14,child.value().limits().session().maxAcceptedCommands());
            assertEquals(child,ProfileReaderV1.readEffective(wrapper(child),1048576));
            assertEquals(child,ProfileReaderV1.readEffective(
                    io.github.ohyusu.longo.protocol.json.StrictJsonReader.read(wrapper(child),1048576).root()));
            assertArrayEquals(before,wrapper(base));
        }
        var memory=read("managed-memory-profile/pg-session-only-v8.json");
        var child=EffectiveProfile.withManagedChildSessions(memory,3,7);
        assertEquals(List.of(EffectiveProfile.Capability.CHILD_SESSIONS,EffectiveProfile.Capability.MEMORY),child.value().capabilities());
        assertEquals(child,ProfileReaderV1.readEffective(wrapper(child),1048576));
    }

    @Test void childRequiresManagedExecutionAndRejectsUnknownCapabilities() throws Exception {
        assertThrows(IllegalArgumentException.class,()->EffectiveProfile.withManagedChildSessions(
                read("profile-contract/effective-local-owner-session.json"),3,7));
        assertEquals(List.of(EffectiveProfile.Capability.CHILD_SESSIONS),
                ProfileOffer.of("unqualified-offer",List.of(EffectiveProfile.Capability.CHILD_SESSIONS),List.of()).capabilities());
        var child=EffectiveProfile.withManagedChildSessions(read("turn-publication-contract/pg-session-v5.json"),3,7);
        var unknown=text(ProfileCodec.encode(child.value()).bytes()).replace("\"CHILD_SESSIONS\"","\"UNRECOGNIZED_CAPABILITY\"");
        assertEquals(ProfileReadException.Reason.UNSUPPORTED_PROFILE,assertThrows(ProfileReadException.class,
                ()->ProfileReaderV1.readEffective(signed(unknown),1048576)).reason());
    }
}
