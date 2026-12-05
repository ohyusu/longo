package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.profile.*;
import io.github.ohyusu.longo.api.wire.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ManagedMemoryProfileContractTest {
    @Test void sixteenActualBasesPreserveCapabilitiesAndReserveExactMemoryCommands() throws Exception {
        for (String id : List.of("pg-session", "pg-trusted-write")) {
            var first = read("profile-contract/effective-" + id + ".json");
            var second = EffectiveProfile.withSessionUpdates(first, 7);
            var third = EffectiveProfile.withTurnPauseControls(second, 2);
            var reviewed = EffectiveProfile.withReviewedSkills(third);
            var publication = EffectiveProfile.withTurnPublication(third);
            var retrieval = EffectiveProfile.withManagedRetrieval(publication, EffectiveProfile.ContextLimits.standard(), List.of("retrieval"));
            var summary = EffectiveProfile.withManagedSummaries(retrieval, List.of("summary"));
            var reviewedSummary = EffectiveProfile.withManagedSummaries(EffectiveProfile.withManagedRetrieval(
                    EffectiveProfile.withTurnPublication(reviewed), EffectiveProfile.ContextLimits.standard(), List.of("retrieval")), List.of("summary"));
            for (var base : List.of(first, second, third, reviewed, publication, retrieval, summary, reviewedSummary)) {
                byte[] before = wrapper(base); var memory = EffectiveProfile.withManagedMemory(base);
                var old = base.value(); var next = memory.value();
                assertTrue(next.supports(EffectiveProfile.Capability.MEMORY)); assertTrue(next.capabilities().containsAll(old.capabilities())); assertEquals(old.id(), next.id());
                assertEquals(((EffectiveProfile.PgExecution) old.execution()).transactionDomainRef(), ((EffectiveProfile.PgExecution) next.execution()).transactionDomainRef());
                assertEquals(((EffectiveProfile.PgExecution) old.execution()).qualificationRef(), ((EffectiveProfile.PgExecution) next.execution()).qualificationRef());
                assertEquals(old.retention(), next.retention()); assertEquals(old.controlRecovery(), next.controlRecovery());
                assertEquals(old.contextCapabilities(), next.contextCapabilities()); assertEquals(old.limits().context(), next.limits().context());
                assertEquals(old.limits().session().maxAcceptedCommands()+384, next.limits().session().maxAcceptedCommands());
                assertEquals(EffectiveProfile.MemoryLimits.standard(), next.limits().memory().orElseThrow());
                assertEquals(old.execution().actions(), next.execution().actions().stream().filter(a -> !Set.of(EffectiveProfile.Action.CONTRIBUTE_MEMORY, EffectiveProfile.Action.REVOKE_MEMORY_SOURCE, EffectiveProfile.Action.USE_MEMORY).contains(a)).toList());
                assertEquals(old.guarantees(), next.guarantees().stream().filter(g -> !g.id().startsWith("cfa.memory.")).toList());
                assertEquals(old.formats().materialReaders(), next.formats().materialReaders().stream().filter(s -> !s.startsWith("cfa.memory-")).toList());
                assertEquals(memory, ProfileReaderV1.readEffective(wrapper(memory), 1048576)); assertArrayEquals(before, wrapper(base));
            }
        }
    }
    @Test void independentVectorsIncludeBothPersistentMemoryProofSchemas() throws Exception {
        for (var entry : Map.of("pg-session-only","profile-contract/effective-pg-session.json", "pg-trusted-write-only","profile-contract/effective-pg-trusted-write.json", "pg-session-retrieval","managed-retrieval-profile/pg-session-v6.json", "pg-session-reviewed-summary","managed-summary-profile/pg-session-reviewed-v7.json").entrySet()) {
            var p=EffectiveProfile.withManagedMemory(read(entry.getValue()));
            assertArrayEquals(bytes("managed-memory-profile/"+entry.getKey()+"-v8.json"),wrapper(p));
            assertTrue(p.value().formats().materialReaders().containsAll(List.of("cfa.memory-scope-identity/1","cfa.memory-source-evidence/1")));
        }
    }
    @Test void memoryOnlyDoesNotGrantContextPublicationOrReviewedExecution() throws Exception {
        var p=EffectiveProfile.withManagedMemory(read("profile-contract/effective-pg-session.json")).value();
        assertTrue(p.contextCapabilities().isEmpty());assertTrue(p.limits().context().isEmpty());
        assertEquals(0,p.limits().session().maxSessionUpdates());assertEquals(0,p.limits().session().maxSessionPauseCauses());
        assertFalse(p.execution().actions().contains(EffectiveProfile.Action.PREPARE_CONTEXT));
        assertFalse(p.guarantees().stream().anyMatch(g->g.id().startsWith("cfa.context.")||g.id().startsWith("cfa.release.current")||g.id().startsWith("cfa.turn.publication")));
    }
    @Test void incompleteMemoryOrFalseCapabilityIsRejected() throws Exception {
        var p=EffectiveProfile.withManagedMemory(read("profile-contract/effective-pg-session.json"));
        String good=text(ProfileCodec.encode(p.value()).bytes());
        for(String bad:List.of(good.replace("cfa.memory-scope-identity/1","cfa.unproved-scope/1"),good.replace("cfa.memory-source-evidence/1","cfa.unproved-evidence/1"),good.replace("cfa.memory.current-use-fence","vendor.unproved-memory"),good.replace("CONTRIBUTE_MEMORY","PREPARE_CONTEXT"),good.replace("\"maxContributions\":\"128\"","\"maxContributions\":\"129\""),good.replace("\"id\":\"pg-session\"","\"id\":\"local-owner-session\""))) {
            assertNotEquals(good,bad);assertEquals(ProfileReadException.Reason.INVALID_PROFILE,assertThrows(ProfileReadException.class,()->ProfileReaderV1.readEffective(signed(bad),1048576)).reason());
        }
        assertThrows(IllegalArgumentException.class,()->EffectiveProfile.withManagedMemory(p));
        assertThrows(IllegalArgumentException.class,()->EffectiveProfile.withManagedMemory(read("profile-contract/effective-local-owner-session.json")));
    }
    @Test void memoryAdvertisementAndUnknownCapabilityStayDistinctFromFrozenFacts() throws Exception {
        var p=EffectiveProfile.withManagedMemory(read("profile-contract/effective-pg-session.json"));
        assertEquals(List.of(EffectiveProfile.Capability.MEMORY),
                ProfileOffer.of("unqualified-offer",List.of(EffectiveProfile.Capability.MEMORY),List.of()).capabilities());
        assertThrows(IllegalArgumentException.class,()->ProfileOffer.of("unqualified-offer",
                List.of(EffectiveProfile.Capability.MEMORY,EffectiveProfile.Capability.MEMORY),List.of()));
        String future=text(ProfileCodec.encode(p.value()).bytes()).replace("\"MEMORY\"","\"UNRECOGNIZED_CAPABILITY\"");
        assertEquals(ProfileReadException.Reason.UNSUPPORTED_PROFILE,assertThrows(ProfileReadException.class,()->ProfileReaderV1.readEffective(signed(future),1048576)).reason());
        for(String path:List.of("profile-contract/effective-local-owner-session.json","profile-contract/effective-pg-session.json","reviewed-skill-profile/pg-session-v4.json","managed-retrieval-profile/local-v1-memory-context.json","managed-summary-profile/pg-session-reviewed-v7.json"))assertArrayEquals(bytes(path),wrapper(read(path)));
    }
    static EffectiveProfile read(String path)throws Exception{return ProfileReaderV1.readEffective(bytes(path),1048576);}
    static byte[] bytes(String path)throws Exception{try(var in=ManagedMemoryProfileContractTest.class.getResourceAsStream("/"+path)){assertNotNull(in,path);return in.readAllBytes();}}
    static String text(byte[] bytes){return new String(bytes,StandardCharsets.UTF_8);}
    static byte[] wrapper(EffectiveProfile p){return ("{\"digest\":\""+p.digest()+"\",\"value\":"+text(ProfileCodec.encode(p.value()).bytes())+"}").getBytes(StandardCharsets.UTF_8);}
    static byte[] signed(String value)throws Exception{return ("{\"digest\":\"sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)))+"\",\"value\":"+value+"}").getBytes(StandardCharsets.UTF_8);}
}
