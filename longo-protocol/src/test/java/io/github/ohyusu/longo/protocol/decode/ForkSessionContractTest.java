package io.github.ohyusu.longo.protocol.decode;

import io.github.ohyusu.longo.api.profile.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static io.github.ohyusu.longo.protocol.decode.ManagedMemoryProfileContractTest.*;

class ForkSessionContractTest {
    private static final SessionRef SOURCE=SessionRef.of("source-scope","source-session");
    private static final CommandIntentInput.IntentActor ACTOR=new CommandIntentInput.IntentActor("issuer","owner",CommandIntentInput.ActorKind.HUMAN);
    private static final String PREFIX="{\"selection\":{\"historyHead\":\"7\",\"kind\":\"PREFIX\"},\"source\":{\"scope\":\"source-scope\",\"sessionId\":\"source-session\"},\"target\":{}}";
    private static final String REPLACE="{\"selection\":{\"expectedSourceHistoryHead\":\"9\",\"expectedSourceRevision\":\"4\",\"kind\":\"REPLACE_TURN\",\"turn\":{\"sessionRef\":{\"scope\":\"source-scope\",\"sessionId\":\"source-session\"},\"turnId\":\"last-turn\"}},\"source\":{\"scope\":\"source-scope\",\"sessionId\":\"source-session\"},\"target\":{}}";

    @Test void independentRequestsPreserveOriginalParentActorAndAbsentTargetFields() {
        for(String json:List.of(PREFIX,REPLACE)) {
            var request=ForkSessionReader.request(utf8(json));
            var input=new CommandIntentInput.ForkSession("parent-scope",ACTOR,request,Optional.empty());
            assertArrayEquals(utf8(json),CommandIntentCodec.encodeRequest(input).bytes());
            var decoded=SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION).read(io.github.ohyusu.longo.protocol.json.StrictJsonReader.read(utf8(json),1048576),new CommandReadContext.Fork("parent-scope",ACTOR,Optional.empty()));
            assertArrayEquals(CommandIntentCodec.encode(input).bytes(),decoded.canonicalIntent().bytes());
            assertNotEquals(decoded.canonicalIntent().digest(),CommandIntentCodec.encode(new CommandIntentInput.ForkSession("another-parent",ACTOR,request,Optional.empty())).digest());
            assertTrue(request.target().releaseRef().isEmpty());assertTrue(request.target().requestedLimits().isEmpty());
        }
    }
    @Test void malformedSelectionCannotSilentlyBecomePrefixOrSelectForeignTurn() {
        for(String bad:List.of(PREFIX.replace("\"7\"","0"),PREFIX.replace("\"7\"","\"0\""),PREFIX.replace("\"7\"","\"07\""),PREFIX.replace("\"target\":{}","\"target\":null"),PREFIX.replace("\"target\":{}","\"target\":{},\"manifestRef\":\"secret\""),REPLACE.replace("\"4\"","\"0\""),REPLACE.replace("\"last-turn\"","null"),REPLACE.replace("\"turnId\":\"last-turn\"","\"turnId\":\"last-turn\",\"keepSuffix\":true"))) {
            assertThrows(RuntimeException.class,()->ForkSessionReader.request(utf8(bad)),bad);
        }
        var foreign=new ForkSessionRequest.ReplaceTurn(TurnRef.of(SessionRef.of("foreign","other"),"turn"),9,4);
        assertThrows(IllegalArgumentException.class,()->new ForkSessionRequest(SOURCE,foreign,CreateSessionRequest.defaults()));
    }
    @Test void exactPublicViewDigestAllowsZeroRevisionWithoutExposingProtectedManifest() {
        var source=ForkSource.of(SOURCE,new ForkSessionRequest.Prefix(7),9,0,7);
        assertEquals(source.viewRef(),ForkCodec.sourceView(source).digest());
        var text=text(ForkCodec.sourceView(source).bytes());
        assertFalse(text.contains("manifest"));assertFalse(text.contains("viewRef"));
        assertThrows(IllegalArgumentException.class,()->new ForkSource(SOURCE,source.selection(),9,1,7,source.viewRef()));
        assertThrows(IllegalArgumentException.class,()->ForkSource.of(SOURCE,source.selection(),9,0,6));
        var replace=new ForkSessionRequest.ReplaceTurn(TurnRef.of(SOURCE,"first-turn"),9,4);
        assertEquals(0,ForkSource.of(SOURCE,replace,9,4,0).retainedHistoryHead());
        assertThrows(IllegalArgumentException.class,()->ForkSource.of(SOURCE,replace,9,5,0));
    }
    @Test void originalForkReceiptSupportsActualLocalAndPgHeadsAndRejectsKindScopeOrViewTamper()throws Exception {
        var request=ForkSessionReader.request(utf8(REPLACE));var input=new CommandIntentInput.ForkSession("parent",ACTOR,request,Optional.empty());
        var profile=EffectiveProfile.withSessionForks(read("profile-contract/effective-local-owner-session.json"),EffectiveProfile.ForkLimits.standard());
        var source=ForkSource.of(SOURCE,request.selection(),9,4,0);
        for(long head:List.of(0L,1L,7L)) {
            var receipt=CommandReceipt.of(CommandRef.of("parent","fork-command"),CommandReceipt.Kind.FORK_SESSION,
                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION,CommandIntentCodec.encode(input).digest()),1,Instant.parse("2026-10-29T00:00:00Z"),profile,
                new CommandReceipt.SessionForked(SessionRef.of("new-scope","target"),source,head));
            byte[] bytes=CommandReceiptCodec.encode(receipt).bytes();assertEquals(receipt,CommandReceiptReader.read(bytes));
            String json=text(bytes);
            for(String bad:List.of(json.replace("\"kind\":\"FORK_SESSION\"","\"kind\":\"CREATE_SESSION\""),json.replace(source.viewRef(),"sha256:"+"b".repeat(64)),json.replace("\"sourceRevision\":\"4\"","\"sourceRevision\":\"5\"")))
                assertThrows(ReceiptReadException.class,()->CommandReceiptReader.read(utf8(bad)));
        }
        assertThrows(IllegalArgumentException.class,()->new CommandReceipt.SessionForked(SOURCE,source,1));
    }
    @Test void forkExtensionPreservesActualCapabilitiesAcrossAllLocalAndManagedBases()throws Exception {
        var local=read("profile-contract/effective-local-owner-session.json");
        var local2=EffectiveProfile.withSessionUpdates(local,3);var local3=EffectiveProfile.withTurnPauseControls(local2,2);
        var local4=EffectiveProfile.withChildSessions(local3,2,4);var local5=EffectiveProfile.withMemory(local4);
        var bases=new ArrayList<EffectiveProfile>(List.of(local,local2,local3,local4,local5,EffectiveProfile.withContextOperations(local5,EffectiveProfile.ContextLimits.standard())));
        for(String id:List.of("pg-session","pg-trusted-write")) {
            var pg=read("profile-contract/effective-"+id+".json");var updates=EffectiveProfile.withSessionUpdates(pg,3);
            var pause=EffectiveProfile.withTurnPauseControls(updates,2);var reviewed=EffectiveProfile.withReviewedSkills(pause);
            var publication=EffectiveProfile.withTurnPublication(pause);var reviewedPublication=EffectiveProfile.withTurnPublication(reviewed);
            var retrieval=EffectiveProfile.withManagedRetrieval(publication,EffectiveProfile.ContextLimits.standard(),List.of("retrieve"));
            var summary=EffectiveProfile.withManagedSummaries(retrieval,List.of("summarize"));
            bases.addAll(List.of(pg,updates,pause,reviewed,publication,reviewedPublication,retrieval,summary,EffectiveProfile.withManagedMemory(pg),EffectiveProfile.withManagedMemory(summary),EffectiveProfile.withManagedChildSessions(publication,2,4),EffectiveProfile.withManagedChildSessions(EffectiveProfile.withManagedMemory(summary),2,4)));
        }
        for(var base:bases) {
            byte[] old=wrapper(base);var next=EffectiveProfile.withSessionForks(base,EffectiveProfile.ForkLimits.standard());
            assertTrue(next.value().supports(EffectiveProfile.Capability.SESSION_FORKS));assertTrue(next.value().capabilities().containsAll(base.value().capabilities()));
            assertEquals(base.value().execution().actions(),next.value().execution().actions().stream().filter(a->a!=EffectiveProfile.Action.FORK_SESSION).toList());
            assertEquals(base.value().limits().session(),next.value().limits().session());assertEquals(base.value().limits().memory(),next.value().limits().memory());
            assertEquals(base.value().limits().context(),next.value().limits().context());assertEquals(base.value().contextCapabilities(),next.value().contextCapabilities());
            assertEquals(base.value().retention(),next.value().retention());assertEquals(base.value().controlRecovery(),next.value().controlRecovery());
            assertEquals(next,ProfileReaderV1.readEffective(wrapper(next),1048576));assertArrayEquals(old,wrapper(base));
        }
        assertEquals(30,bases.size());
    }
    @Test void forkCapabilityRequiresFullShapeWhileUnknownCapabilityRemainsUnsupported()throws Exception {
        var base=read("profile-contract/effective-pg-session.json");var fork=EffectiveProfile.withSessionForks(base,EffectiveProfile.ForkLimits.standard());
        String good=text(ProfileCodec.encode(fork.value()).bytes());
        for(String bad:List.of(text(ProfileCodec.encode(base.value()).bytes()).replace("\"capabilities\":[]","\"capabilities\":[\"SESSION_FORKS\"]"),good.replace("cfa.session.fork-no-effect-replay","vendor.unproved"),good.replace("cfa.fork-source/1","vendor.source/1"),good.replace("\"maxDepth\":\"16\"","\"maxDepth\":\"17\"")))
            assertEquals(ProfileReadException.Reason.INVALID_PROFILE,assertThrows(ProfileReadException.class,()->ProfileReaderV1.readEffective(signed(bad),1048576)).reason());
        String future=good.replace("\"SESSION_FORKS\"","\"UNRECOGNIZED_CAPABILITY\"");
        assertEquals(ProfileReadException.Reason.UNSUPPORTED_PROFILE,assertThrows(ProfileReadException.class,()->ProfileReaderV1.readEffective(signed(future),1048576)).reason());
        assertThrows(IllegalArgumentException.class,()->EffectiveProfile.withSessionForks(fork,EffectiveProfile.ForkLimits.standard()));
    }
    private static byte[] utf8(String value){return value.getBytes(StandardCharsets.UTF_8);}
}
