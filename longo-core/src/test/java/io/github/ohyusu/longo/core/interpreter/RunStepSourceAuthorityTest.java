package io.github.ohyusu.longo.core.interpreter;
import io.github.ohyusu.longo.api.*;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class RunStepSourceAuthorityTest {
    @Test void revokeDuringAsyncMaterializationRejectsBeforeModelEntry() throws Exception {
        try(Fixture f=new Fixture()) {
            CompletableFuture<RunStepBinding> admission=new CompletableFuture<>();
            CompletableFuture<RunStepBinding> prepared=new CompletableFuture<>();
            var handle=f.start((a,q,r,t,n,c,u,d,x)-> {
                prepared.complete(binding(a,c,f.authority));return admission;
            });
            var binding=prepared.get(5,TimeUnit.SECONDS);
            assertThat(f.modelEntries.get()).isZero();
            f.live.set(false);admission.complete(binding);
            var result=handle.result().toCompletableFuture().get(5,TimeUnit.SECONDS);
            assertRefused(result);assertThat(result.usage()).isEqualTo(ModelUsage.zero());assertThat(f.modelEntries.get()).isZero();
            assertThat(f.observations.get()).isZero();assertThat(f.finalCommits.get()).isZero();
        }
    }
    @Test void revokedLateFinalRetainsUsageWithoutAdoptingMessageOrFinal() throws Exception {late(false);}
    @Test void revokedLateToolResponseDoesNotCommitIntentOrEnterHandler() throws Exception {late(true);}
    private void late(boolean tool) throws Exception {
        try(Fixture f=new Fixture()) {
            var h=f.start(f.materializer(f.authority));
            f.entered.get(5,TimeUnit.SECONDS); f.live.set(false);f.response.complete(response(tool));
            var r=h.result().toCompletableFuture().get(5,TimeUnit.SECONDS);
            assertRefused(r);assertThat(r.usage().inputTokens()).isEqualTo(17);assertThat(r.usage().outputTokens()).isEqualTo(3);
            assertThat(r.messages()).noneMatch(m->m.id().value().equals("source-response"));
            assertThat(f.modelEntries.get()).isOne();assertThat(f.observations.get()).isOne();
            assertThat(f.intentCommits.get()).isZero();assertThat(f.toolEntries.get()).isZero();assertThat(f.finalCommits.get()).isZero();
        }
    }
    @Test void currentSourceAdoptsOneResponseAndFinal() throws Exception {
        try(Fixture f=new Fixture()) {
            var h=f.start(f.materializer(f.authority));f.entered.get(5,TimeUnit.SECONDS);f.response.complete(response(false));
            var r=h.result().toCompletableFuture().get(5,TimeUnit.SECONDS);
            assertThat(r.termination()).isEqualTo(RunTermination.COMPLETED);assertThat(r.text()).isEqualTo("answer");
            assertThat(f.finalCommits.get()).isOne();assertThat(f.observations.get()).isOne();
        }
    }
    @Test void guardFailureBeforeDelegateIsHostFailureNotUnknownProvider() throws Exception {
        try(Fixture f=new Fixture()) {
            RunStepAuthority broken=new RunStepAuthority(){
                public AdmissionDecision admitProvider(ModelRequest q,ModelCallContext c){throw new IllegalStateException("private");}
                public AdmissionDecision observeProvider(ModelResponse r){throw new AssertionError();}
            };
            var r=f.start(f.materializer(broken)).result().toCompletableFuture().get(5,TimeUnit.SECONDS);
            assertThat(r.termination()).isEqualTo(RunTermination.HOST_FAILURE);
            assertThat(r.terminalFailure().orElseThrow().reasonCode()).isEqualTo("harness.source-authority-failed");
            assertThat(f.modelEntries.get()).isZero();
        }
    }
    @Test void preDispatchRejectionPreservesPriorKnownUsage() throws Exception {
        try(Fixture f=new Fixture()) {
            f.revokeInTool.set(true);
            var h=f.start(f.materializer(f.authority));f.entered.get(5,TimeUnit.SECONDS);f.response.complete(response(true));
            var r=h.result().toCompletableFuture().get(5,TimeUnit.SECONDS);
            assertRefused(r);assertThat(r.usage()).isEqualTo(ModelUsage.tokens(17,3));
            assertThat(f.modelEntries.get()).isOne();assertThat(f.toolEntries.get()).isOne();
        }
    }
    @Test void existingConstructorsRemainUnrestricted() {
        try(Fixture f=new Fixture()) {
            var c=List.of(AgentMessage.user(MessageId.of("user"),"input"));
            var request=new ModelRequest(c,List.of(ModelTool.from(f.tool.spec())),Map.of(),Optional.empty());
            assertThat(new RunStepBinding(f.agent,c,request,"old-four").authority()).isSameAs(RunStepAuthority.UNRESTRICTED);
            assertThat(new RunStepBinding(f.agent,c,request,"old-five",Optional.of("session")).authority()).isSameAs(RunStepAuthority.UNRESTRICTED);
        }
    }
    static void assertRefused(AgentResult r){assertThat(r.termination()).isEqualTo(RunTermination.HOST_FAILURE);assertThat(r.terminalFailure().orElseThrow().reasonCode()).isEqualTo("memory.source-invalidated");assertThat(r.text()).isEmpty();}
    static RunStepBinding binding(Agent a,List<AgentMessage> c,RunStepAuthority authority){return new RunStepBinding(a,c,new ModelRequest(c,a.tools().stream().map(t->ModelTool.from(t.spec())).toList(),a.modelOptions(),a.outputSchema()),"source-step",Optional.empty(),authority);}
    static ModelResponse response(boolean tool){return new ModelResponse(AgentMessage.assistant(MessageId.of("source-response"),tool?"":"answer",tool?List.of(new ToolCall(ToolCallId.of("call"),"read","{}")):List.of()),Optional.of("actual-response"),ModelResponseStatus.COMPLETE,tool?"tool_calls":"stop",ModelUsage.tokens(17,3),Map.of());}
    static final class Fixture implements AutoCloseable {
        final AtomicBoolean live=new AtomicBoolean(true),revokeInTool=new AtomicBoolean();
        final AtomicInteger modelEntries=new AtomicInteger(),observations=new AtomicInteger(),toolEntries=new AtomicInteger(),intentCommits=new AtomicInteger(),finalCommits=new AtomicInteger();
        final CompletableFuture<ModelResponse> response=new CompletableFuture<>();final CompletableFuture<Void> entered=new CompletableFuture<>();
        final RunStepAuthority authority=new RunStepAuthority(){
            public AdmissionDecision admitProvider(ModelRequest q,ModelCallContext c){return decision();}
            public AdmissionDecision observeProvider(ModelResponse r){observations.incrementAndGet();return decision();}
            AdmissionDecision decision(){return live.get()?AdmissionDecision.accept():AdmissionDecision.reject("memory.source-invalidated","Required source is no longer current");}
        };
        final Tool tool=Tool.builder("read").description("read").effect(EffectKind.READ_ONLY).handler((i,c)->{toolEntries.incrementAndGet();if(revokeInTool.get())live.set(false);return CompletableFuture.completedFuture(ToolResult.success("read"));}).build();
        final Agent agent=Agent.builder().id("source-test").instructions("test").tool(tool).model(new AgentModel(){
            public String id(){return "controlled";}public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingModel();}
            public CompletionStage<ModelResponse> generate(ModelRequest q,ModelCallContext c,Consumer<ModelStreamEvent> s){modelEntries.incrementAndGet();entered.complete(null);return response;}
        }).build();
        final AgentLoopRunner runner=new AgentLoopRunner(AgentRunnerOptions.defaults());
        RunStepMaterializer materializer(RunStepAuthority authority){return(a,q,r,t,n,c,u,d,x)->CompletableFuture.completedFuture(binding(a,c,authority));}
        AgentRunHandle start(RunStepMaterializer m){return runner.start(agent,AgentRequest.text("input"),(r,d,c)->new CausalCommitter(){public void commitFinal(AgentMessage m){finalCommits.incrementAndGet();} public void commitToolIntent(AgentMessage m,ToolDispatchPlan p){intentCommits.incrementAndGet();}},m);}
        public void close(){response.complete(response(false));runner.close();}
    }
}
