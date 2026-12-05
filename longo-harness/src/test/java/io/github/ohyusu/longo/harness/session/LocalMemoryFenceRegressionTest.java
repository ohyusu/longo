package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import java.nio.charset.StandardCharsets;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.harness.*;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** Real Local owner regressions; the executor wrapper only holds the next invocation
 * after the original intent is durably present. It does not fake a source or permit. */
class LocalMemoryFenceRegressionTest {
    @Test void reusedProviderCallIdKeepsTheLaterInvocationMemoryAncestry() throws Exception {
        AtomicInteger providers=new AtomicInteger(),tools=new AtomicInteger();
        Tool read=Tool.builder("read").description("read then complete").effect(EffectKind.READ_ONLY)
            .completesRun().handler((i,c)->{tools.incrementAndGet();return CompletableFuture.completedFuture(ToolResult.success("derived"));}).build();
        AgentModel model=new AgentModel(){
            public String id(){return "reused-call-memory";}
            public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingModel();}
            public CompletionStage<ModelResponse> generate(ModelRequest request,ModelCallContext context,Consumer<ModelStreamEvent> sink){
                int n=providers.incrementAndGet();
                var calls=n==1?List.<ToolCall>of():List.of(new ToolCall(ToolCallId.of("reused-call"),"read","{}"));
                return CompletableFuture.completedFuture(ModelResponse.completed(
                    AgentMessage.assistant(MessageId.of("reused_answer_"+n),calls.isEmpty()?"source":"",calls)));
            }
        };
        try(HarnessAgent owner=HarnessAgent.builder(Agent.builder().id("reused-call-memory-agent")
                .instructions("answer").model(model).tool(read).build(),AgentHarness.builder().build())
                .memory(MemoryOptions.enabled()).maxSessionUpdates(1).build()){
            LocalSessionAccess access=owner.sessionAccess();
            SessionHandle source=create(access,"source"),target=create(access,"target");
            MemoryScopeRef scope=get(source.memory()).scope();
            var input=accepted(get(source.submit(SubmitRequest.text("source"),CommandKey.of("source-input"))));
            Fixture.settle(source,((CommandReceipt.TurnAccepted)input.result()).turnRef());
            MemorySourceRef originalSource=new MemorySourceRef.SubmissionSource(source.ref(),input.commandRef());
            var write=new MemoryWriteRequest(scope,Optional.empty(),MemoryWriteRequest.Kind.PREFERENCE,
                "original claim",Optional.empty(),Optional.empty(),List.of(originalSource));
            var claim=((CommandReceipt.MemoryClaimCommitted)accepted(get(source.contributeMemory(write,CommandKey.of("claim")))).result()).claim();
            // A bounded history suffix excludes the prior closed Tool group, so the Provider can
            // legitimately reuse its raw call ID in a later Run.
            accepted(get(target.updateSession(new UpdateSessionRequest(0,OptionalLong.empty(),OptionalLong.empty(),
                OptionalLong.empty(),OptionalLong.of(4),Set.of()),CommandKey.of("history-window"))));
            var first=((CommandReceipt.TurnAccepted)accepted(get(target.submit(SubmitRequest.text("first"),CommandKey.of("first")))).result()).turnRef();
            assertThat(Fixture.settle(target,first).progress().termination().orElseThrow().reason()).isEqualTo(TurnView.Termination.Reason.COMPLETED);
            var second=((CommandReceipt.TurnAccepted)accepted(get(target.submit(SubmitRequest.text("second")
                .withMemory(new MemoryUse(scope,List.of(claim.version()))),CommandKey.of("second")))).result()).turnRef();
            var secondDone=Fixture.settle(target,second).progress().termination().orElseThrow();
            assertThat(secondDone.reason()).as("second termination: %s",secondDone.code()).isEqualTo(TurnView.Termination.Reason.COMPLETED);
            var resolve=LocalSessionAccess.class.getDeclaredMethod("resolve",SessionRef.class,LocalSessionAccess.Permission.class);
            resolve.setAccessible(true);
            AgentSession session=(AgentSession)resolve.invoke(access,target.ref(),LocalSessionAccess.Permission.READ);
            MemorySourceRef derivedSource;
            String proposalSource,resultSource;
            synchronized(session.lock){
                var run=session.turns.get(second.turnId()).executionId;
                var proposal=session.committed.stream().filter(e->e.runId().value().equals(run)&&!e.message().toolCalls().isEmpty()).findFirst().orElseThrow();
                var result=session.committed.stream().filter(e->e.runId().value().equals(run)&&e.message().role()==MessageRole.TOOL).findFirst().orElseThrow();
                proposalSource=session.memoryLineage.get(proposal.message().id()).sourceEvidenceRef();
                resultSource=session.memoryLineage.get(result.message().id()).sourceEvidenceRef();
                var material=io.github.ohyusu.longo.api.wire.PublicContentCodec.toolResultPayload(result.message().toolResultPayload().orElseThrow());
                derivedSource=new MemorySourceRef.OutputSource(second,OutputRef.of("output_"+result.sequence(),
                    OutputRef.Kind.TOOL_RESULT,material.digest(),material.byteLength(),"application/json"));
            }
            var derivedWrite=new MemoryWriteRequest(scope,Optional.empty(),MemoryWriteRequest.Kind.INFERENCE,
                "derived claim",Optional.empty(),Optional.empty(),List.of(derivedSource));
            var derived=((CommandReceipt.MemoryClaimCommitted)accepted(get(target.contributeMemory(derivedWrite,CommandKey.of("derived")))).result()).claim();
            accepted(get(source.revokeMemorySource(new MemoryRevokeRequest(scope,originalSource,1),CommandKey.of("revoke-original"))));
            var state=get(target.memory()).claims().stream().filter(c->c.claim().version().equals(derived.version())).findFirst().orElseThrow();
            var reply=get(target.submit(SubmitRequest.text("revoked descendant")
                .withMemory(new MemoryUse(scope,List.of(derived.version()))),CommandKey.of("revoked-descendant")));
            if(reply instanceof CommandReply.Accepted<?> admitted)
                Fixture.settle(target,((CommandReceipt.TurnAccepted)admitted.receipt().result()).turnRef());
            org.junit.jupiter.api.Assertions.assertAll(
                ()->assertThat(resultSource).isEqualTo(proposalSource),
                ()->assertThat(derived.sources().get(0).inheritedClaims()).contains(claim.version()),
                ()->assertThat(state.usable()).isFalse(),
                ()->assertThat(reply).isNotInstanceOf(CommandReply.Accepted.class),
                ()->assertThat(providers).hasValue(3),
                ()->assertThat(tools).hasValue(2));
        }
    }
    @Test void revocationAfterCommittedIntentPreventsActualHandlerEntry() throws Exception {
        try(Fixture f=new Fixture(true)) {
            AgentSession session=f.original();
            Object invoker=field(field(field(session,"runner"),"loopRunner"),"boundaries");
            Field executorField=invoker.getClass().getDeclaredField("executor");executorField.setAccessible(true);
            Executor delegate=(Executor)executorField.get(invoker);
            CompletableFuture<Runnable> gated=new CompletableFuture<>();AtomicBoolean held=new AtomicBoolean();
            executorField.set(invoker,(Executor)task->{
                boolean committed;
                synchronized(session.lock){committed=session.committed.stream().anyMatch(e->e.message().toolCalls().stream().anyMatch(c->c.id().value().equals("owned-call")));}
                if(committed&&held.compareAndSet(false,true))gated.complete(task);else delegate.execute(task);
            });
            boolean released=false;
            try {
                var turn=f.submit(SubmitRequest.text("use").withMemory(new MemoryUse(f.scope,List.of(f.claim.version()))),"use");
                Runnable pending=gated.get(5,TimeUnit.SECONDS);
                synchronized(session.lock){assertThat(session.committed).filteredOn(e->!e.message().toolCalls().isEmpty()).hasSize(1);}
                assertThat(f.toolEntries.get()).isZero();
                accepted(get(f.sourceSession.revokeMemorySource(new MemoryRevokeRequest(f.scope,f.source,1),CommandKey.of("revoke"))));
                delegate.execute(pending);released=true;
                var done=f.done(turn);
                assertThat(done.progress().termination().orElseThrow().code()).contains("memory.source-invalidated");
                assertThat(f.providerEntries.get()).isEqualTo(2);assertThat(f.toolEntries.get()).isZero();
                synchronized(session.lock){
                    assertThat(session.committed).filteredOn(e->e.message().role()==MessageRole.TOOL).hasSize(1)
                        .allSatisfy(e->assertThat(e.message().toolResult().orElseThrow().outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE));
                    assertThat(session.committed).noneMatch(e->"final".equals(e.metadata().get("causalBoundary")));
                }
            } finally {
                executorField.set(invoker,delegate);
                if(!released&&gated.isDone())delegate.execute(gated.getNow(null));
            }
        }
    }
    @Test void deniedMemoryUseProjectsDerivedHistoryAndAllowsIndependentNoneTurn() throws Exception {
        try(Fixture f=new Fixture(false)) {
            f.use();f.memoryAllowed.set(false);
            var result=f.done(f.submit(SubmitRequest.text("new independent question"),"independent"));
            assertThat(result.progress().termination().orElseThrow().reason()).isEqualTo(TurnView.Termination.Reason.COMPLETED);
            assertThat(f.providerEntries.get()).isEqualTo(3);
            var actual=f.requests.get(2).messages();
            assertThat(actual).noneMatch(m->m.id().value().equals("answer2")||m.role()==MessageRole.CONTEXT);
            assertThat(actual).anyMatch(m->m.role()==MessageRole.USER&&m.requireTextOnly().equals("new independent question"));
            assertThat(actual).anyMatch(m->m.role()==MessageRole.USER&&m.requireTextOnly().equals("use"));
            synchronized(f.original().lock){assertThat(f.original().committed).anyMatch(e->e.message().id().value().equals("answer2"));}
            // Explicit required use cannot borrow the projection's permission omission.
            assertThat(get(f.target.submit(SubmitRequest.text("required").withMemory(new MemoryUse(f.scope,List.of(f.claim.version()))),CommandKey.of("required"))))
                .isNotInstanceOf(CommandReply.Accepted.class);
            assertThat(f.providerEntries.get()).isEqualTo(3);
        }
    }
    @Test void alreadyAdmittedToolResultUsesReservedLineageAtFullEvidenceBudget() throws Exception {
        try(Fixture f=new Fixture(true,true)) {
            var turn=f.submit(SubmitRequest.text("use").withMemory(new MemoryUse(f.scope,List.of(f.claim.version()))),"use");
            f.toolEntered.get(5,TimeUnit.SECONDS);
            var session=f.original();
            synchronized(session.lock){synchronized(session.memory.lock){session.reserveMemoryEvidence(16_777_216L-session.memoryEvidenceAllocated);assertThat(session.memoryEvidenceAllocated).isEqualTo(16_777_216L);}}
            f.toolReply.complete(ToolResult.success("read"));
            var result=f.done(turn);
            assertThat(result.progress().termination().orElseThrow().reason()).isEqualTo(TurnView.Termination.Reason.COMPLETED);
            assertThat(f.providerEntries.get()).isEqualTo(2);assertThat(f.toolEntries.get()).isOne();
            synchronized(session.lock){assertThat(session.committed).filteredOn(e->e.message().role()==MessageRole.TOOL).hasSize(1)
                .allSatisfy(e->assertThat(e.message().toolResult().orElseThrow().outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED));}
        }
    }
    @Test void missingOriginalLineageMaterialFailsClosed() throws Exception { damaged(false); }
    @Test void tamperedOriginalSourceEvidenceFailsClosed() throws Exception { damaged(true); }
    private void damaged(boolean tamperSource) throws Exception {
        try(Fixture f=new Fixture(false)) {
            f.use();var session=f.original();
            synchronized(session.lock){
                var index=session.memoryLineage.get(MessageId.of("answer2"));assertThat(index).isNotNull();
                String ref=tamperSource?index.sourceEvidenceRef():index.value().materialRef();
                assertThat(session.privateEvidence).containsKey(ref);
                if(tamperSource)session.privateEvidence.put(ref,"{}".getBytes(StandardCharsets.UTF_8));
                else session.privateEvidence.remove(ref);
            }
            var result=f.done(f.submit(SubmitRequest.text("new question"),"damaged"));
            assertThat(result.progress().termination().orElseThrow().code()).contains("memory.provenance-unavailable");
            assertThat(f.providerEntries.get()).isEqualTo(2);assertThat(f.toolEntries.get()).isZero();
        }
    }
    static <T>T get(CompletionStage<T> stage)throws Exception{return stage.toCompletableFuture().get(10,TimeUnit.SECONDS);}
    static CommandReceipt accepted(CommandReply<?> reply){assertThat(reply).isInstanceOf(CommandReply.Accepted.class);return ((CommandReply.Accepted<?>)reply).receipt();}
    static SessionHandle create(LocalSessionAccess access,String key)throws Exception{var receipt=accepted(get(access.createSession(ParentScopeRef.of(get(access.creationScope()).scope()),CreateSessionRequest.defaults(),CommandKey.of(key))));return access.session(((CommandReceipt.SessionCreated)receipt.result()).sessionRef());}
    static Object field(Object object,String name)throws Exception{Field f=object.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(object);}
    static final class Fixture implements AutoCloseable {
        final AtomicInteger providerEntries=new AtomicInteger(),toolEntries=new AtomicInteger();
        final AtomicBoolean memoryAllowed=new AtomicBoolean(true);
        final CompletableFuture<Void> toolEntered=new CompletableFuture<>();
        final CompletableFuture<ToolResult> toolReply=new CompletableFuture<>();
        final List<ModelRequest> requests=new CopyOnWriteArrayList<>();
        final HarnessAgent owner;final LocalSessionAccess access;final SessionHandle sourceSession,target;final MemoryScopeRef scope;final MemorySourceRef source;final MemoryClaim claim;
        Fixture(boolean tool)throws Exception{this(tool,false);}
        Fixture(boolean tool,boolean holdTool)throws Exception{
            if(!holdTool)toolReply.complete(ToolResult.success("read"));
            var builder=Tool.builder("read").description("known READ").effect(EffectKind.READ_ONLY).handler((i,c)->{toolEntries.incrementAndGet();toolEntered.complete(null);return toolReply;});
            if(holdTool)builder.completesRun();
            Tool read=builder.build();
            AgentModel model=new AgentModel(){public String id(){return "memory-owner-fence";}public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingModel();}public CompletionStage<ModelResponse> generate(ModelRequest request,ModelCallContext context,Consumer<ModelStreamEvent> sink){
                requests.add(request);int n=providerEntries.incrementAndGet();var calls=tool&&n==2?List.of(new ToolCall(ToolCallId.of("owned-call"),"read","{}")):List.<ToolCall>of();
                return CompletableFuture.completedFuture(new ModelResponse(AgentMessage.assistant(MessageId.of("answer"+n),calls.isEmpty()?"answer":"",calls),Optional.empty(),ModelResponseStatus.COMPLETE,calls.isEmpty()?"stop":"tool_calls",ModelUsage.tokens(7,2),Map.of()));
            }};
            owner=HarnessAgent.builder(Agent.builder().id("memory-owner-fence-agent").instructions("answer").model(model).tool(read).build(), AgentHarness.builder().build())
                .memory(MemoryOptions.enabled())
                .build();
            access=owner.sessionAccess(new CommandIntentInput.IntentActor("host","review",CommandIntentInput.ActorKind.HUMAN),"review-owner",p->p!=LocalSessionAccess.Permission.USE_MEMORY||memoryAllowed.get());
            sourceSession=create(access,"source");target=create(access,"target");scope=get(sourceSession.memory()).scope();
            var receipt=accepted(get(sourceSession.submit(SubmitRequest.text("original source"),CommandKey.of("source-input"))));
            settle(sourceSession,((CommandReceipt.TurnAccepted)receipt.result()).turnRef());
            source=new MemorySourceRef.SubmissionSource(sourceSession.ref(),receipt.commandRef());
            var write=new MemoryWriteRequest(scope,Optional.empty(),MemoryWriteRequest.Kind.PREFERENCE,"preference",Optional.empty(),Optional.empty(),List.of(source));
            claim=((CommandReceipt.MemoryClaimCommitted)accepted(get(sourceSession.contributeMemory(write,CommandKey.of("memory")))).result()).claim();
        }
        TurnRef submit(SubmitRequest request,String key)throws Exception{return ((CommandReceipt.TurnAccepted)accepted(get(target.submit(request,CommandKey.of(key)))).result()).turnRef();}
        TurnView done(TurnRef turn)throws Exception{return settle(target,turn);}
        void use()throws Exception{assertThat(done(submit(SubmitRequest.text("use").withMemory(new MemoryUse(scope,List.of(claim.version()))),"use")).progress().termination().orElseThrow().reason()).isEqualTo(TurnView.Termination.Reason.COMPLETED);}
        AgentSession original()throws Exception{var method=LocalSessionAccess.class.getDeclaredMethod("resolve",SessionRef.class,LocalSessionAccess.Permission.class);method.setAccessible(true);return (AgentSession)method.invoke(access,target.ref(),LocalSessionAccess.Permission.READ);}
        public void close(){toolReply.complete(ToolResult.success("read"));owner.close();}
        static TurnView settle(SessionHandle session,TurnRef turn)throws Exception{
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
            while(System.nanoTime()<end){var value=get(session.turn(turn)).turn();if(value.progress().state()==TurnView.Progress.State.TERMINAL)return value;Thread.sleep(5);}
            throw new AssertionError("Original Turn did not settle");
        }
    }
}
