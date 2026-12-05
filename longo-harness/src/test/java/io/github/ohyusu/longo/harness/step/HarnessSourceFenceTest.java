package io.github.ohyusu.longo.harness.step;
import io.github.ohyusu.longo.api.*;
import io.github.ohyusu.longo.api.admission.*;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.interpreter.*;
import io.github.ohyusu.longo.harness.*;
import io.github.ohyusu.longo.harness.context.*;
import io.github.ohyusu.longo.harness.session.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class HarnessSourceFenceTest {
    @Test
    void sourceCopiesMustPreserveTheExactHistoryBoundary() {
        var previous = AgentMessage.user(MessageId.of("prior"), "Prior run");
        var current = AgentMessage.user(MessageId.of("current"), "Current request");
        var builder = HarnessStepContext.builder(AgentId.of("code"), RunId.of("run"), TurnId.of("step"),
                Instant.now().plusSeconds(30)).conversation(List.of(previous, current));
        var missingHistory = builder.build();
        var original = builder.priorUserMessageIds(Set.of(previous.id())).build();
        var projected = HarnessSourceProjection.project(original, new PreparedSourceContext(original, List.of(),
                StepSourceEvidence.NONE));
        assertThat(projected.priorUserMessageIds()).containsExactly(previous.id());
        assertThatThrownBy(() -> HarnessSourceProjection.project(original,
                new PreparedSourceContext(missingHistory, List.of(), StepSourceEvidence.NONE)))
            .hasMessageContaining("must preserve original invocation authority");
        var altered = builder.priorUserMessageIds(Set.of(previous.id(), current.id())).build();
        assertThatThrownBy(() -> HarnessSourceProjection.project(original,
                new PreparedSourceContext(altered, List.of(), StepSourceEvidence.NONE)))
            .hasMessageContaining("must preserve original invocation authority");
    }

    @Test
    void materializedHistoryExcludesEveryCurrentRequestAndSteeringInput() {
        var previous = AgentMessage.user(MessageId.of("old"), "Earlier request");
        var first = AgentMessage.user(MessageId.of("first"), "First current input");
        var second = AgentMessage.user(MessageId.of("second"), "Second current input");
        var steering = AgentMessage.user(MessageId.of("steering"), "Queued during this run");
        var seen = new AtomicReference<Set<MessageId>>();
        var harness = AgentHarness.builder().contextContributor(new ContextContributor() {
            public ContributionIdentity identity() { return ContributionIdentity.of("observed-history", "1"); }
            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext context) {
                seen.set(context.priorUserMessageIds());
                return CompletableFuture.completedFuture(List.of());
            }
        }).build();
        var materializer = new HarnessStepMaterializer(harness, Optional.empty());
        var request = new AgentRequest(List.of(first, second), Map.of());
        var conversation = List.of(AgentMessage.system(MessageId.of("system"), "follow context"),
                previous, AgentMessage.assistant(MessageId.of("reply"), "Earlier answer", List.of()),
                first, second, steering);
        materializer.materialize(agent(new AtomicInteger()), request, RunId.of("current"), TurnId.of("step"), 1,
                conversation, ModelUsage.zero(), Instant.now().plusSeconds(20), () -> false).toCompletableFuture().join();
        assertThat(seen.get()).containsExactly(previous.id());
    }

    @Test void actualHarnessGateCounterexampleNowHasZeroProviderEntry() throws Exception {
        AtomicBoolean live=new AtomicBoolean(true);AtomicInteger entries=new AtomicInteger();
        CompletableFuture<HarnessStepSnapshot> prepared=new CompletableFuture<>();CompletableFuture<AdmissionDecision> gate=new CompletableFuture<>();
        var harness=AgentHarness.builder().stepAdmissionGate(new HarnessStepAdmissionGate(){public ContributionIdentity identity(){return ContributionIdentity.of("gate","1");}public CompletionStage<AdmissionDecision> admit(Agent a,HarnessStepSnapshot s,HarnessStepContext c){prepared.complete(s);return gate;}}).build();
        var agent=agent(entries);
        var source=resolver(live);
        try(var runner=new AgentLoopRunner(AgentRunnerOptions.defaults())) {
            var handle=runner.start(agent,AgentRequest.text("question"),CausalCommitterFactory.none(),new HarnessStepMaterializer(harness,Optional.empty(),Optional.of(source)));
            var snapshot=prepared.get(5,TimeUnit.SECONDS);assertThat(snapshot.sourceEvidence().claims()).containsExactly(SourceHistoryProjectionTest.CLAIM);
            assertThat(snapshot.contextItems()).hasSize(1);assertThat(entries.get()).isZero();live.set(false);gate.complete(AdmissionDecision.accept());
            var result=handle.result().toCompletableFuture().get(5,TimeUnit.SECONDS);
            assertThat(result.termination()).isEqualTo(RunTermination.HOST_FAILURE);assertThat(result.terminalFailure().orElseThrow().reasonCode()).isEqualTo("memory.source-invalidated");assertThat(entries.get()).isZero();assertThat(result.usage()).isEqualTo(ModelUsage.zero());
        }finally{gate.complete(AdmissionDecision.reject("test.cleanup","cleanup"));}
    }
    @Test void arbitraryRewriterKeepsAllConsumedSourceDependenciesAndNewSnapshotIdentity() throws Exception {
        var projector=new ContextProjector(){public ContributionIdentity identity(){return ContributionIdentity.of("summary","1");}public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages,HarnessStepContext c){var out=new ArrayList<AgentMessage>();messages.stream().filter(m->m.role()==MessageRole.SYSTEM).forEach(out::add);out.add(AgentMessage.user(MessageId.of("rewritten"),"summary of source"));return CompletableFuture.completedFuture(out);}};
        var harness=AgentHarness.builder().contextProjector(projector).build();var a=agent(new AtomicInteger());var c=context(a);var prepared=resolver(new AtomicBoolean(true)).prepare(c);
        var with=harness.materializeStep(a,c,prepared.contextItems(),prepared.evidence()).toCompletableFuture().get(5,TimeUnit.SECONDS);
        var without=harness.materializeStep(a,c,prepared.contextItems(),StepSourceEvidence.NONE).toCompletableFuture().get(5,TimeUnit.SECONDS);
        assertThat(with.sourceEvidence().claims()).containsExactly(SourceHistoryProjectionTest.CLAIM);assertThat(with.providerRequest()).isEqualTo(without.providerRequest());assertThat(with.digest()).isNotEqualTo(without.digest());
    }
    @Test void oldHarnessEntryAndExplicitNonePreserveOriginalDigest() throws Exception {
        var h=AgentHarness.builder().build();var a=agent(new AtomicInteger());var c=context(a);
        var old=h.materializeStep(a,c).toCompletableFuture().get();var none=h.materializeStep(a,c,List.of(),StepSourceEvidence.NONE).toCompletableFuture().get();
        assertThat(old.digest()).isEqualTo(none.digest());assertThat(old.sourceEvidence()).isSameAs(StepSourceEvidence.NONE);
    }
    @Test void handlerFenceRejectsAfterBindingAndPreservesEntireToolContract() throws Exception {
        AtomicBoolean live=new AtomicBoolean(true);AtomicInteger entered=new AtomicInteger();
        var original=Tool.builder("complete").description("desc").effect(EffectKind.READ_ONLY).timeout(Duration.ofSeconds(7)).inputSchema("{\"type\":\"object\"}").outputSchema("{\"type\":\"string\"}").completesRun().handler((i,c)->{entered.incrementAndGet();return CompletableFuture.completedFuture(ToolResult.success("ok"));}).build();
        var wrapped=SourceGuardedTools.bind(original,permit(live,evidence()));
        assertThat(wrapped.spec()).isEqualTo(original.spec());assertThat(wrapped.completesRun()).isTrue();assertThat(wrapped.timeout()).isEqualTo(original.timeout());assertThat(wrapped.effectKind()).isEqualTo(original.effectKind());
        live.set(false);var outcome=wrapped.handler().execute(new ToolInvocation(RunId.of("run"),TurnId.of("step"),ToolCallId.of("call"),"complete",ToolInput.json("{}"),Map.of()),new ToolExecutionContext(Instant.now().plusSeconds(5),()->false)).toCompletableFuture().get();
        assertThat(outcome.disposition()).isEqualTo(ToolResult.Disposition.STOP);assertThat(outcome.errorCode()).isEqualTo("memory.source-invalidated");assertThat(entered.get()).isZero();
    }
    @Test void sourcePreparationCannotRewriteOrDropOriginalUser() throws Exception {
        var a=agent(new AtomicInteger());var h=AgentHarness.builder().build();var bad=new StepSourceResolver(){public PreparedSourceContext prepare(HarnessStepContext c){var changed=HarnessStepContext.builder(c.agentId(),c.runId(),c.turnId(),c.deadline()).providerTurnNumber(c.providerTurnNumber()).conversation(List.of()).cumulativeUsage(c.cumulativeUsage()).runLimits(c.runLimits()).requestMetadata(c.requestMetadata()).cancellationToken(c.cancellationToken()).build();return new PreparedSourceContext(changed,List.of(),StepSourceEvidence.NONE);}public LocalSourcePermit bind(PreparedSourceContext p,HarnessStepSnapshot s){throw new AssertionError();}};
        try(var runner=new AgentLoopRunner(AgentRunnerOptions.defaults())){var r=runner.start(a,AgentRequest.text("must preserve"),CausalCommitterFactory.none(),new HarnessStepMaterializer(h,Optional.empty(),Optional.of(bad))).result().toCompletableFuture().get(5,TimeUnit.SECONDS);assertThat(r.termination()).isEqualTo(RunTermination.HOST_FAILURE);}
    }
    static HarnessStepContext context(Agent a){return HarnessStepContext.builder(a.id(),RunId.of("run"),TurnId.of("step"),Instant.now().plusSeconds(30)).conversation(List.of(AgentMessage.system(MessageId.of("system"),"runtime"),AgentMessage.user(MessageId.of("input"),"question"))).build();}
    static StepSourceEvidence evidence(){return new StepSourceEvidence(List.of(SourceHistoryProjectionTest.CLAIM),List.of(new MemorySourceBinding(new MemorySourceRef.SubmissionSource(SessionRef.of("scope","source-session"),CommandRef.of("scope","source-input")),SourceHistoryProjectionTest.DIGEST,1,MemorySourceBinding.Origin.USER_INPUT,List.of())),List.of(),List.of());}
    static StepSourceResolver resolver(AtomicBoolean live){return new StepSourceResolver(){public PreparedSourceContext prepare(HarnessStepContext c){return new PreparedSourceContext(c,List.of(new ResolvedContextItem(ContributionIdentity.of("memory","1"),ContextItem.builder("original-source","retained exact memory",Instant.now()).build())),evidence());}public LocalSourcePermit bind(PreparedSourceContext p,HarnessStepSnapshot s){return permit(live,s.sourceEvidence());}};}
    static LocalSourcePermit permit(AtomicBoolean live,StepSourceEvidence evidence){return new LocalSourcePermit(){public StepSourceEvidence sourceEvidence(){return evidence;}AdmissionDecision check(){return live.get()?AdmissionDecision.accept():AdmissionDecision.reject("memory.source-invalidated","Original source revoked");}public AdmissionDecision admitProvider(ModelRequest r,ModelCallContext c){return check();}public AdmissionDecision observeProvider(ModelResponse r){return check();}public AdmissionDecision admitTool(ToolInvocation i,ToolExecutionContext c){return check();}public AdmissionDecision beforeCausalAppend(CausalBoundary b,List<SessionEntry> e){return check();}};}
    static Agent agent(AtomicInteger entries){return Agent.builder().id("source-bridge").instructions("follow context").model(new AgentModel(){public String id(){return "controlled";}public ModelCapabilities capabilities(){return ModelCapabilities.minimal();}public CompletionStage<ModelResponse> generate(ModelRequest r,ModelCallContext c,Consumer<ModelStreamEvent> s){entries.incrementAndGet();return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer"),"answer",List.of())));}}).build();}
}
