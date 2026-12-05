package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.profile.*;
import io.github.ohyusu.longo.api.wire.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WorkspaceProfileContractTest {
    @Test void workspaceCapabilityPreservesActualBaseCapabilitiesAndAuthority() throws Exception {
        for(var original:baseProfiles().values()) {
            for(var base:List.of(original,EffectiveProfile.withSessionForks(original,EffectiveProfile.ForkLimits.standard()))) {
                byte[] before=wrapper(base);
                for(long allowance:List.of(1L,8L)) {
                    var profile=EffectiveProfile.withWorkspaceOperations(base,allowance);
                    var old=base.value();var next=profile.value();
                    assertEquals("pg-session",next.id());assertTrue(next.supports(EffectiveProfile.Capability.WORKSPACE_OPERATIONS));
                    assertEquals(allowance,next.limits().session().maxInteractionsPerTurn());
                    assertEquals(old.limits().session().maxAcceptedCommands()+old.limits().session().maxAcceptedTurns()*allowance,
                            next.limits().session().maxAcceptedCommands());
                    assertEquals(old.limits().session().maxAcceptedTurns(),next.limits().session().maxAcceptedTurns());
                    assertEquals(old.limits().session().maxInputBytesPerCommand(),next.limits().session().maxInputBytesPerCommand());
                    assertEquals(old.limits().memory(),next.limits().memory());assertEquals(old.limits().context(),next.limits().context());
                    assertEquals(old.limits().forks(),next.limits().forks());assertEquals(old.contextCapabilities(),next.contextCapabilities());
                    assertEquals(old.retention(),next.retention());assertEquals(old.controlRecovery(),next.controlRecovery());
                    var a=(EffectiveProfile.PgExecution)old.execution();var b=(EffectiveProfile.PgExecution)next.execution();
                    assertEquals(a.transactionDomainRef(),b.transactionDomainRef());assertEquals(a.qualificationRef(),b.qualificationRef());
                    assertEquals(a.actions(),b.actions().stream().filter(x->x!=EffectiveProfile.Action.RESPOND).toList());
                    assertEquals(profile,ProfileReaderV1.readEffective(wrapper(profile),1_048_576));
                    assertArrayEquals(before,wrapper(base));
                    assertFalse(next.guarantees().stream().anyMatch(g->g.id().equals("cfa.effect.target-transactional-authorization")
                            ||g.id().equals("cfa.effect.target-receipt-reconciliation")));
                    assertFalse(next.formats().materialReaders().stream().anyMatch(f->f.contains("refund-")||f.contains("target-receipt")));
                }
            }
        }
    }

    @Test void profilesCannotReceiveWorkspaceFormatsOrGuaranteesWithoutTheDeclaredCapability() throws Exception {
        var base=EffectiveProfile.withSessionForks(read("profile-contract/effective-pg-session.json"),EffectiveProfile.ForkLimits.standard());
        var next=EffectiveProfile.withWorkspaceOperations(base,2);String good=text(ProfileCodec.encode(next.value()).bytes());
        for(String bad:List.of(ProfileCapabilityContractTest.withoutCapability(good, "WORKSPACE_OPERATIONS"),
                good.replace("cfa.prepared-workspace-operation/1","compileflow-agent.prepared-call/v1"),
                good.replace("cfa.prepared-workspace-operation/1","compileflow-agent.prepared-call/v2"),
                good.replace("compileflow-agent.release/v1","compileflow-agent.release/v999"),
                good.replace("cfa.approval.exact-prepared-call","cfa.effect.target-transactional-authorization"),
                good.replace("\"maxInteractionsPerTurn\":\"2\"","\"maxInteractionsPerTurn\":\"3\""),
                good.replace("\"maxInteractionsPerTurn\":\"2\"","\"maxInteractionsPerTurn\":\"0\""))) {
            assertNotEquals(good,bad);
            assertThrows(ProfileReadException.class,()->ProfileReaderV1.readEffective(signed(bad),1_048_576));
        }
        for(var invalid:List.of(EffectiveProfile.withSessionForks(read("profile-contract/effective-pg-trusted-write.json"),EffectiveProfile.ForkLimits.standard()),
                EffectiveProfile.withSessionForks(read("profile-contract/effective-local-owner-session.json"),EffectiveProfile.ForkLimits.standard()),next))
            assertThrows(IllegalArgumentException.class,()->EffectiveProfile.withWorkspaceOperations(invalid,2));
        for(long count:List.of(0L,9L,Long.MAX_VALUE))
            assertThrows(IllegalArgumentException.class,()->EffectiveProfile.withWorkspaceOperations(base,count));
    }

    @Test void workspaceOfferIsExplicitAndCurrentCanonicalFactsRoundTrip() throws Exception {
        var offer=ProfileReaderV1.readOffer(bytes("{\"id\":\"pg-session\",\"capabilities\":[\"WORKSPACE_OPERATIONS\"],\"guarantees\":[]}"),4096);
        assertEquals(List.of(EffectiveProfile.Capability.WORKSPACE_OPERATIONS),offer.capabilities());
        for(String id:List.of("local-owner-session","pg-session","pg-trusted-write")) {
            var base=read("profile-contract/effective-"+id+".json");
            assertArrayEquals(resource("profile-contract/effective-"+id+".value.json"),ProfileCodec.encode(base.value()).bytes());
        }
        assertThrows(ProfileReadException.class,()->ProfileReaderV1.readOffer(bytes("{\"id\":\"pg-session\",\"capabilities\":[\"UNRECOGNIZED_CAPABILITY\"],\"guarantees\":[]}"),4096));
    }

    @Test void releaseWriterAcceptsOnlyTheCurrentGrammarWithoutLoadingAnything() {
        var declaration=Map.of("schema","compileflow-agent.release/v1","data",List.of("opaque",true));
        assertEquals("{\"data\":[\"opaque\",true],\"schema\":\"compileflow-agent.release/v1\"}",
                text(ReleaseManifestCodec.encode(declaration).bytes()));
        for(String schema:List.of("compileflow-agent.release/v2","compileflow-agent.release/v3","compileflow-agent.release/v999"))
            assertThrows(IllegalArgumentException.class,()->ReleaseManifestCodec.encode(Map.of("schema",schema)));
    }


    @Test void workspaceOnlyDeclaresNoUnrequestedCapabilitiesAndForkCompositionIsOrderIndependent() throws Exception {
        var profile=EffectiveProfile.withWorkspaceOperations(read("profile-contract/effective-pg-session.json"),2);
        var value=profile.value();
        assertTrue(value.limits().forks().isEmpty());
        assertTrue(value.limits().memory().isEmpty());
        assertTrue(value.limits().context().isEmpty());
        assertTrue(value.contextCapabilities().isEmpty());
        assertEquals(0,value.limits().session().maxChildSessions());
        assertEquals(0,value.limits().session().maxChildGoals());
        assertFalse(value.execution().actions().contains(EffectiveProfile.Action.FORK_SESSION));
        assertFalse(value.guarantees().stream().anyMatch(g->g.id().startsWith("cfa.session.fork-")));
        assertFalse(value.formats().materialReaders().stream().anyMatch(f->f.startsWith("cfa.fork-")));
        assertFalse(value.formats().materialWriters().stream().anyMatch(f->f.startsWith("cfa.fork-")));
        var withFork=EffectiveProfile.withSessionForks(profile,EffectiveProfile.ForkLimits.standard());
        var forkFirst=EffectiveProfile.withWorkspaceOperations(EffectiveProfile.withSessionForks(
                read("profile-contract/effective-pg-session.json"),EffectiveProfile.ForkLimits.standard()),2);
        assertEquals(forkFirst,withFork);
        assertArrayEquals(wrapper(forkFirst),wrapper(withFork));
        assertTrue(profile.value().limits().forks().isEmpty());
    }

    @Test void partialForkDeclarationsCannotBeHiddenInsideWorkspaceProfiles() throws Exception {
        var original=read("profile-contract/effective-pg-session.json");
        var plain=EffectiveProfile.withWorkspaceOperations(original,2);
        String good=text(ProfileCodec.encode(plain.value()).bytes());
        String forkLimits="\"forks\":{\"maxDepth\":\"1\",\"maxSourceBytes\":\"1024\",\"maxSourceFacts\":\"1\",\"maxSourceMessages\":\"1\"},";
        for(String bad:List.of(
                good.replace("\"CLOSE_NEW_WORK\",","\"CLOSE_NEW_WORK\",\"FORK_SESSION\","),
                good.replace("{\"id\":\"cfa.session.parent-create-recovery\"","{\"id\":\"cfa.session.fork-original-source\",\"version\":\"1\"},{\"id\":\"cfa.session.parent-create-recovery\""),
                good.replace("\"cfa.interaction-adoption/1\"","\"cfa.fork-source/1\",\"cfa.interaction-adoption/1\""),
                good.replace("\"limits\":{","\"limits\":{"+forkLimits))) {
            assertNotEquals(good,bad);
            assertThrows(ProfileReadException.class,()->ProfileReaderV1.readEffective(signed(bad),1_048_576));
        }
        var fork=EffectiveProfile.withSessionForks(original,new EffectiveProfile.ForkLimits(1,1,1,1024));
        String complete=text(ProfileCodec.encode(EffectiveProfile.withWorkspaceOperations(fork,2).value()).bytes());
        for(String bad:List.of(
                complete.replace("\"FORK_SESSION\",",""),
                complete.replace("{\"id\":\"cfa.session.fork-original-source\",\"version\":\"1\"},",""),
                complete.replace("\"cfa.fork-source/1\",",""),
                complete.replace(forkLimits,""))) {
            assertNotEquals(complete,bad);
            assertThrows(ProfileReadException.class,()->ProfileReaderV1.readEffective(signed(bad),1_048_576));
        }
    }

    @Test void forkWorkspaceOrderHasOneCanonicalIdentityAndCannotReuseTheOriginalDigest() throws Exception {
        for (var entry : baseProfiles().entrySet()) {
            var base = entry.getValue();
            byte[] original = wrapper(base);
            for (long allowance : List.of(1L, 8L)) {
                var forkFirst = EffectiveProfile.withWorkspaceOperations(
                        EffectiveProfile.withSessionForks(base, EffectiveProfile.ForkLimits.standard()), allowance);
                var workspaceFirst = EffectiveProfile.withSessionForks(
                        EffectiveProfile.withWorkspaceOperations(base, allowance), EffectiveProfile.ForkLimits.standard());
                assertEquals(forkFirst, workspaceFirst, entry.getKey());
                assertArrayEquals(wrapper(forkFirst), wrapper(workspaceFirst), entry.getKey());
                assertEquals(forkFirst, ProfileReaderV1.readEffective(wrapper(workspaceFirst), 1_048_576));
                assertNotEquals(base.digest(), forkFirst.digest());
                assertThrows(IllegalArgumentException.class, () -> EffectiveProfile.of(forkFirst.value(), base.digest()));
                String mixed = text(wrapper(forkFirst)).replace(forkFirst.digest(), base.digest());
                assertEquals(ProfileReadException.Reason.DIGEST_MISMATCH,
                        assertThrows(ProfileReadException.class,
                                () -> ProfileReaderV1.readEffective(bytes(mixed), 1_048_576)).reason());
            }
            assertArrayEquals(original, wrapper(base), entry.getKey());
        }
    }

    private static Map<String,EffectiveProfile> baseProfiles() throws Exception {
        var first=read("profile-contract/effective-pg-session.json");
        var updates=EffectiveProfile.withSessionUpdates(first,7);
        var pause=EffectiveProfile.withTurnPauseControls(updates,2);
        var publication=EffectiveProfile.withTurnPublication(pause);
        var reviewed=EffectiveProfile.withTurnPublication(EffectiveProfile.withReviewedSkills(pause));
        var retrieval=EffectiveProfile.withManagedRetrieval(reviewed,EffectiveProfile.ContextLimits.standard(),List.of("retrieval"));
        var summary=EffectiveProfile.withManagedSummaries(retrieval,List.of("summary"));
        var memory=EffectiveProfile.withManagedMemory(summary);
        var child=EffectiveProfile.withManagedChildSessions(memory,3,7);
        var bases=new LinkedHashMap<String,EffectiveProfile>();
        bases.put("base",first);bases.put("updates",updates);bases.put("pause",pause);
        bases.put("publication",publication);bases.put("reviewed",reviewed);bases.put("retrieval",retrieval);
        bases.put("summary",summary);bases.put("memory",memory);bases.put("child",child);
        return bases;
    }

    private static EffectiveProfile read(String path)throws Exception{return ProfileReaderV1.readEffective(resource(path),1_048_576);}
    private static byte[] resource(String path)throws Exception{try(var input=WorkspaceProfileContractTest.class.getResourceAsStream("/"+path)){return Objects.requireNonNull(input).readAllBytes();}}
    private static String text(byte[] bytes){return new String(bytes,StandardCharsets.UTF_8);}
    private static byte[] bytes(String text){return text.getBytes(StandardCharsets.UTF_8);}
    private static byte[] wrapper(EffectiveProfile p){return bytes("{\"digest\":\""+p.digest()+"\",\"value\":"+text(ProfileCodec.encode(p.value()).bytes())+"}");}
    private static byte[] signed(String value)throws Exception{return bytes("{\"digest\":\"sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes(value)))+"\",\"value\":"+value+"}");}
}
