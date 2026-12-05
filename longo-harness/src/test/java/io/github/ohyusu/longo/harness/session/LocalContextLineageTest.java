package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import java.nio.charset.StandardCharsets;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LocalContextLineageTest {
    static final String D1="sha256:"+"1".repeat(64), D2="sha256:"+"2".repeat(64);

    @Test void freezesTransitiveContextAndMemoryEvenWhenOnlyLastMessageIsSelected() {
        try(var f=new Fixture()) {
            var claim=f.claim();
            var operation=f.operation("root",1);
            var first=f.message("first",new StepSourceEvidence(List.of(claim),List.of(),List.of(),List.of(),List.of(operation)));
            var second=f.message("second",new StepSourceEvidence(List.of(claim),List.of(),List.of(f.lineage(first)),List.of()));
            var last=f.message("last",new StepSourceEvidence(List.of(claim),List.of(),List.of(f.lineage(second)),List.of()));
            var closure=LocalContextLineage.freeze(f.session,List.of(AgentMessage.system(MessageId.of("system"),"system"),last),List.of());
            assertEquals(List.of(claim),closure.claims());
            assertEquals(List.of(operation),closure.operations());
            assertEquals(List.of(f.lineage(last).materialRef()),closure.rootMaterialRefs());
            assertThrows(UnsupportedOperationException.class,()->closure.claims().clear());
        }
    }

    @Test void repeatedAdoptionKeepsOneDependencyAndRetainsSeparateCanonicalRoots() {
        try(var f=new Fixture()) {
            var firstOp=f.operation("root",1);
            var first=f.message("first",f.evidence(firstOp));
            var nextOp=new ContextOperationEvidence(firstOp.kind(),firstOp.operation(),firstOp.candidateMaterialRef(),
                    firstOp.sourceManifestRef(),2,MessageId.of("projection-later"),D2,firstOp.sourceMessageDigests());
            var second=f.message("second",new StepSourceEvidence(List.of(),List.of(),List.of(f.lineage(first)),List.of(),List.of(nextOp)));
            var closure=LocalContextLineage.freeze(f.session,List.of(first,second),List.of());
            assertEquals(1,closure.operations().size());
            assertEquals(2,closure.rootMaterialRefs().size());
            assertEquals(firstOp.operation(),closure.operations().get(0).operation());
            var altered=new ContextOperationEvidence(nextOp.kind(),nextOp.operation(),D2,nextOp.sourceManifestRef(),
                    3,MessageId.of("bad-projection"),D1,List.of());
            var bad=f.message("bad",new StepSourceEvidence(List.of(),List.of(),List.of(f.lineage(second)),List.of(),List.of(altered)));
            assertThrows(SessionAppendRejectedException.class,()->LocalContextLineage.freeze(f.session,List.of(bad),List.of()));
        }
    }

    @Test void missingOrTamperedAncestorEvidenceCannotBecomeIndependent() {
        for(boolean tamper:List.of(false,true)) try(var f=new Fixture()) {
            var first=f.message("first",f.evidence(f.operation("root",1)));
            var last=f.message("last",new StepSourceEvidence(List.of(),List.of(),List.of(f.lineage(first)),List.of()));
            String ref=f.session.memoryLineage.get(first.id()).sourceEvidenceRef();
            if(tamper)f.session.privateEvidence.put(ref,"{}".getBytes(StandardCharsets.UTF_8));
            else f.session.privateEvidence.remove(ref);
            assertThrows(SessionAppendRejectedException.class,()->LocalContextLineage.freeze(f.session,List.of(last),List.of()));
        }
    }

    @Test void originalMessageAndOwnedSessionTargetsMustMatch() {
        try(var f=new Fixture()) {
            var value=f.message("first",StepSourceEvidence.NONE);
            assertThrows(SessionAppendRejectedException.class,()->LocalContextLineage.freeze(f.session,
                    List.of(AgentMessage.assistant(value.id(),"changed",List.of())),List.of()));
            var old=f.session.memoryLineage.get(value.id());
            var entry=f.session.committed.get(0);
            var wrong=InternalMaterialCodec.encode(Map.of("schema","cfa.owned-message-source/1",
                    "sessionRef",Map.of("scope",f.session.publicRef.scope(),"sessionId","other-session"),
                    "sequence","1","runId",entry.runId().value(),"messageDigest",old.value().messageDigest(),
                    "sourceEvidenceRef",old.sourceEvidenceRef()),4096);
            f.session.privateEvidence.put(wrong.digest(),wrong.bytes());
            f.session.memoryLineage.put(value.id(),new LocalMemorySources.OwnedLineage(new MessageSourceLineage(value.id(),
                    old.value().messageDigest(),wrong.digest(),List.of(),true,false),old.sourceEvidenceRef()));
            assertThrows(SessionAppendRejectedException.class,()->LocalContextLineage.freeze(f.session,List.of(value),List.of()));
        }
    }

    @Test void noneEvidenceIsVerifiedAndPendingTypedEvidenceIsNotWritten() {
        try(var f=new Fixture()) {
            var first=f.message("first",StepSourceEvidence.NONE);
            var before=new LinkedHashMap<>(f.session.privateEvidence);
            assertEquals(List.of(),LocalContextLineage.freeze(f.session,List.of(first),List.of()).operations());
            var typed=new StepSourceEvidence(List.of(),List.of(),List.of(f.lineage(first)),List.of());
            assertFalse(f.session.privateEvidence.containsKey(typed.digest()));
            var closure=LocalContextLineage.fromEvidence(f.session,typed);
            assertEquals(List.of(typed.digest()),closure.rootMaterialRefs());
            assertEquals(before.keySet(),f.session.privateEvidence.keySet());
            f.session.privateEvidence.remove(StepSourceEvidence.NONE.digest());
            assertThrows(SessionAppendRejectedException.class,()->LocalContextLineage.freeze(f.session,List.of(first),List.of()));
        }
    }

    @Test void omittedHistoryDoesNotReintroduceInvalidatedDependencies() {
        try(var f=new Fixture()) {
            var first=f.message("first",f.evidence(f.operation("old",1)));
            var lineage=f.lineage(first);
            var typed=new StepSourceEvidence(List.of(),List.of(),List.of(),List.of(new OmittedSourceMessage(first.id(),
                    lineage.messageDigest(),lineage.materialRef(),"context.source-invalidated")));
            assertTrue(LocalContextLineage.fromEvidence(f.session,typed).operations().isEmpty());
        }
    }

    @Test void absentOriginalOperationAndForwardHistoryReferencesFailClosed() {
        try(var f=new Fixture()) {
            var operation=f.operation("root",1);
            var first=f.message("first",f.evidence(operation));
            f.session.commands.clear();
            assertThrows(SessionAppendRejectedException.class,()->LocalContextLineage.freeze(f.session,List.of(first),List.of()));
        }
        try(var f=new Fixture()) {
            var earlier=f.message("earlier",StepSourceEvidence.NONE);
            var later=f.message("later",StepSourceEvidence.NONE);
            var proof=new StepSourceEvidence(List.of(),List.of(),List.of(f.lineage(later)),List.of());
            f.rebind(f.session.committed.get(0),proof);
            assertThrows(SessionAppendRejectedException.class,()->LocalContextLineage.freeze(f.session,List.of(earlier),List.of()));
        }
    }

    @Test void wellHashedButNoncanonicalSourceEvidenceIsRejected() {
        try(var f=new Fixture()) {
            var first=f.message("first",StepSourceEvidence.NONE);
            var fields=new LinkedHashMap<String,Object>(StepSourceEvidence.NONE.fields());
            fields.put("unrecognizedAuthority",true);
            var invalid=InternalMaterialCodec.encode(fields,4_194_304);
            f.session.privateEvidence.put(invalid.digest(),invalid.bytes());
            var entry=f.session.committed.get(0);
            var lineage=LocalMemorySources.lineageMaterial(f.session,entry,invalid.digest());
            f.session.privateEvidence.put(lineage.digest(),lineage.bytes());
            f.session.memoryLineage.put(first.id(),new LocalMemorySources.OwnedLineage(new MessageSourceLineage(
                    first.id(),SourceMessageDigests.messageDigest(first),lineage.digest(),List.of(),true,false),invalid.digest()));
            assertThrows(SessionAppendRejectedException.class,()->LocalContextLineage.freeze(f.session,List.of(first),List.of()));
        }
    }

    @Test void currentGrammarRetainsExplicitEmptyOperations() {
        assertCurrentGrammar(false);
    }

    @Test void currentGrammarRetainsOriginalOperationAuthority() {
        assertCurrentGrammar(true);
    }

    private void assertCurrentGrammar(boolean withOperation) {
        try (var f = new Fixture()) {
            var evidence = withOperation ? f.evidence(f.operation("current", 1)) : StepSourceEvidence.NONE;
            var message = f.message("current", evidence);
            var fields = new LinkedHashMap<String, Object>(evidence.fields());
            fields.put("format", "cfa.step-source/1");
            fields.put("operations", evidence.operations().stream().map(ContextOperationEvidence::fields).toList());
            replaceRetainedEvidence(f, message, fields);
            var closure = LocalContextLineage.freeze(f.session, List.of(message), List.of());
            assertEquals(evidence.operations(), closure.operations());
            assertEquals(List.of(f.lineage(message).materialRef()), closure.rootMaterialRefs());
            assertEquals(evidence.operations(), LocalContextLineage.fromEvidence(f.session, evidence).operations());
            if (withOperation) {
                f.session.commands.clear();
                var failure = assertThrows(SessionAppendRejectedException.class,
                        () -> LocalContextLineage.freeze(f.session, List.of(message), List.of()));
                assertEquals("context.provenance-unavailable", failure.reasonCode());
            }
        }
    }

    @Test void missingOperationsIsRejectedWithOtherwiseValidHashAndOwnerBinding() {
        try (var f = new Fixture()) {
            var message = f.message("empty", StepSourceEvidence.NONE);
            var fields = new LinkedHashMap<String, Object>(StepSourceEvidence.NONE.fields());
            fields.remove("operations");
            replaceRetainedEvidence(f, message, fields);
            var failure = assertThrows(SessionAppendRejectedException.class,
                    () -> LocalContextLineage.freeze(f.session, List.of(message), List.of()));
            assertEquals("context.provenance-unavailable", failure.reasonCode());
        }
    }

    @Test void alternateFormatIsRejectedWithOriginalOperationAndOwnerBinding() {
        try (var f = new Fixture()) {
            var evidence = f.evidence(f.operation("current", 1));
            var message = f.message("operation", evidence);
            var fields = new LinkedHashMap<String, Object>(evidence.fields());
            fields.put("format", "cfa.step-source/2");
            replaceRetainedEvidence(f, message, fields);
            var failure = assertThrows(SessionAppendRejectedException.class,
                    () -> LocalContextLineage.freeze(f.session, List.of(message), List.of()));
            assertEquals("context.provenance-unavailable", failure.reasonCode());
        }
    }

    private static void replaceRetainedEvidence(Fixture f, AgentMessage message, Map<String, Object> fields) {
        var material = InternalMaterialCodec.encode(fields, 4_194_304);
        f.session.privateEvidence.put(material.digest(), material.bytes());
        var entry = f.session.committed.stream().filter(value -> value.message().equals(message)).findFirst().orElseThrow();
        var lineage = LocalMemorySources.lineageMaterial(f.session, entry, material.digest());
        f.session.privateEvidence.put(lineage.digest(), lineage.bytes());
        f.session.memoryLineage.put(message.id(), new LocalMemorySources.OwnedLineage(new MessageSourceLineage(
                message.id(), SourceMessageDigests.messageDigest(message), lineage.digest(), List.of(), true, false),
                material.digest()));
    }

    @Test void transitiveOperationBoundIsEnforcedAcrossIndividuallySmallEvidence() {
        try(var f=new Fixture()) {
            AgentMessage last=null;
            for(int n=0;n<65;n++) {
                var history=last==null?List.<MessageSourceLineage>of():List.of(f.lineage(last));
                last=f.message("message-"+n,new StepSourceEvidence(List.of(),List.of(),history,List.of(),List.of(f.operation("op-"+n,1))));
            }
            AgentMessage finalMessage=last;
            assertThrows(SessionAppendRejectedException.class,()->LocalContextLineage.freeze(f.session,List.of(finalMessage),List.of()));
        }
    }

    static final class Fixture implements AutoCloseable {
        final AgentSession session;
        Fixture() {
            AgentModel model=new AgentModel() {
                public String id(){return "lineage-unused";}
                public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingModel();}
                public CompletionStage<ModelResponse> generate(ModelRequest r,ModelCallContext c,Consumer<ModelStreamEvent> s){throw new AssertionError("No model call permitted");}
            };
            session=new AgentSession(Agent.builder().id(AgentId.of("lineage-agent")).instructions("Verify lineage only").model(model).build(),AgentHarness.builder().build(),AgentRunnerOptions.defaults(),8);
            session.profile=EffectiveProfile.withContextOperations(session.profile,EffectiveProfile.ContextLimits.standard());
        }
        MemoryClaimVersion claim(){return new MemoryClaimVersion(new MemoryClaimRef(new MemoryScopeRef("memory-scope"),
                CommandRef.of(session.publicRef.scope(),"memory-contribution")),1,D1);}
        ContextOperationEvidence operation(String key,long revision) {
            var target=TurnRef.of(session.publicRef,"origin-turn");
            var request=new ContextPreparationRequest.Retrieval(target,0,0,"policy",Optional.empty(),"query",1);
            var intent=CommandIntentCodec.encode(new CommandIntentInput.PrepareContext(session.publicRef,session.actor,request,Optional.empty()));
            var accepted=new CommandReceipt.ContextWorkAccepted(request.kind(),target,
                    RunId.of("original-run"),Optional.empty(),0,0);
            var receipt=session.original(CommandReceipt.Kind.PREPARE_CONTEXT,accepted,intent);
            // This proof-only fixture does not exercise the legacy receipt projection.
            session.commands.put(key,new AgentSession.CommandEntry(null,null,receipt,intent));
            return new ContextOperationEvidence(ContextOperationEvidence.Kind.RETRIEVAL,receipt.commandRef(),D1,D2,
                    revision,MessageId.of("projection-"+key),D1,List.of());
        }
        StepSourceEvidence evidence(ContextOperationEvidence operation){return new StepSourceEvidence(List.of(),List.of(),List.of(),List.of(),List.of(operation));}
        AgentMessage message(String id,StepSourceEvidence source) {
            var message=AgentMessage.assistant(MessageId.of(id),id,List.of());
            var entry=new SessionEntry(session.committed.size()+1,RunId.of("run-"+id),message,Instant.parse("2026-10-27T00:00:00Z"),Map.of());
            rebind(entry,source);session.committed.add(entry);return message;
        }
        void rebind(SessionEntry entry,StepSourceEvidence source) {
            var material=InternalMaterialCodec.encode(source.fields(),4_194_304);
            session.privateEvidence.put(material.digest(),material.bytes());
            session.memoryLineageSlots.put(material.digest(),session.memoryLineageSlots.getOrDefault(material.digest(),0)+1);
            session.memoryLineage.put(entry.message().id(),LocalMemorySources.committed(session,entry,material.digest()));
        }
        MessageSourceLineage lineage(AgentMessage message){return session.memoryLineage.get(message.id()).value();}
        public void close(){session.close();}
    }
}
