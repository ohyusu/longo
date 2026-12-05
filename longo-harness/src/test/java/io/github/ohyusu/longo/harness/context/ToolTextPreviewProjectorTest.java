package io.github.ohyusu.longo.harness.context;

import io.github.ohyusu.longo.api.session.CommandKey;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandReply;
import io.github.ohyusu.longo.api.session.CreateSessionRequest;
import io.github.ohyusu.longo.api.session.ParentScopeRef;
import io.github.ohyusu.longo.api.session.SubmitRequest;
import io.github.ohyusu.longo.api.session.TurnView;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.OutputRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** Policy/encoding tests. Original READ provenance is separately tested through a real Local owner. */
class ToolTextPreviewProjectorTest {
    private static final Instant NOW=Instant.parse("2026-10-27T00:00:00Z");
    private static final String TEXT="头🙂é".repeat(800)+"MIDDLE-SECRET"+"尾🚀ø".repeat(800);

    @Test void utf8RangesAndTextDigestAreExactAndSeparateFromOriginalPublicPayload() throws Exception {
        var messages=group("utf",1);var proof=proof(messages);var original=messages.get(1);
        var result=project(1025,0,messages,List.of(proof)).get(1);
        String marker=result.toolResultPayload().orElseThrow().requireTextOnly();
        byte[] bytes=TEXT.getBytes(StandardCharsets.UTF_8);
        var ranges=Pattern.compile("headRange=\\[0,(\\d+)\\)\\ntailRange=\\[(\\d+),(\\d+)\\)").matcher(marker);
        assertThat(ranges.find()).isTrue();int h=Integer.parseInt(ranges.group(1)),t=Integer.parseInt(ranges.group(2));
        assertThat(Integer.parseInt(ranges.group(3))).isEqualTo(bytes.length);
        assertThat(h+bytes.length-t).isLessThanOrEqualTo(1025);
        String head=new String(bytes,0,h,StandardCharsets.UTF_8),tail=new String(bytes,t,bytes.length-t,StandardCharsets.UTF_8);
        assertThat(head+tail).doesNotContain("\ufffd");
        String digest="sha256:"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        assertThat(marker).contains("incomplete=true", "textSha256="+digest, "textUtf8Bytes="+bytes.length,
                "headPreview:\n"+head+"\ntailPreview:\n"+tail, proof.results().get(0).output().contentRef())
                .doesNotContain("MIDDLE-SECRET");
        assertThat(digest).isNotEqualTo(proof.results().get(0).output().contentRef());
        assertThat(result.id()).isEqualTo(original.id());assertThat(result.inResponseTo()).isEqualTo(original.inResponseTo());
        assertThat(result.toolResult()).isEqualTo(original.toolResult());assertThat(result.metadata()).isEqualTo(original.metadata());
        assertThat(count(new ModelRequest(List.of(result),List.of(),Map.of())))
                .isLessThan(count(new ModelRequest(List.of(original),List.of(),Map.of())));
        assertThat(original.toolResultPayload().orElseThrow().requireTextOnly()).isEqualTo(TEXT);
    }

    @Test void missingChangedIncompleteOrBadLaterSourceKeepsTheEntireGroup() {
        var messages=group("exact",2);var valid=proof(messages);var policy=ToolTextPreviewProjector.of(1024,0);
        assertThat(policy.project(messages,context(messages)).toCompletableFuture().join()).isEqualTo(messages);
        var altered=new ArrayList<>(messages);var last=messages.get(2);
        altered.set(2,AgentMessage.tool(last.id(),last.inResponseTo().orElseThrow(),TEXT+"changed",last.toolResult().orElseThrow(),last.metadata()));
        assertThat(project(1024,0,altered,List.of(valid))).isEqualTo(altered);
        assertThat(project(1024,0,messages.subList(0,2),List.of(valid))).isEqualTo(messages.subList(0,2));
        var refs=new ArrayList<>(valid.results());var ref=refs.get(1);var out=ref.output();
        refs.set(1,new ToolTextPreviewGroup.ResultSource(ref.messageId(),ref.messageDigest(),ref.callId(),
                OutputRef.of(out.outputId(),out.kind(),out.contentRef(),out.byteLength()+1,out.mediaType())));
        var bad=new ToolTextPreviewGroup(valid.turn(),valid.runId(),valid.proposalId(),valid.proposalDigest(),refs);
        assertThat(project(1024,0,messages,List.of(bad))).isEqualTo(messages);
    }

    @Test void recentMemberAndUnusableMemberPreserveCompleteGroups() {
        var old=group("old",1);var recent=group("recent",2);var all=new ArrayList<>(old);all.addAll(recent);
        var projected=project(1024,1,all,List.of(proof(old),proof(recent)));
        assertThat(projected.get(1)).isNotEqualTo(old.get(1));
        assertThat(projected.subList(2,5)).isEqualTo(recent);
        for(var replacement:List.of(
                ToolResultFact.from("lookup",ToolResult.unknown("uncertain","unknown")),
                new ToolResultFact("lookup",ToolResult.Outcome.SUCCEEDED,ToolResult.ResultAdmission.REJECTED,ToolResult.Disposition.STOP,"","denied"))) {
            var invalid=new ArrayList<>(recent);var last=recent.get(2);
            invalid.set(2,AgentMessage.tool(last.id(),last.inResponseTo().orElseThrow(),TEXT,replacement,Map.of()));
            assertThat(project(1024,0,invalid,List.of(proof(invalid)))).isEqualTo(invalid);
        }
        var structured=new ArrayList<>(recent);var last=recent.get(2);
        structured.set(2,AgentMessage.tool(last.id(),last.inResponseTo().orElseThrow(),ToolResultPayload.structured(TEXT,"{\"answer\":1}"),last.toolResult().orElseThrow(),Map.of()));
        assertThat(project(1024,0,structured,List.of(proof(structured)))).isEqualTo(structured);
    }

    @Test void frozenCompleteRequestBudgetIncludesOptionsAndToolsAfterPreview() {
        var group=group("budget",1);var messages=new ArrayList<AgentMessage>();
        messages.add(AgentMessage.system(MessageId.of("system"),"authority"));messages.add(AgentMessage.user(MessageId.of("user"),"read"));messages.addAll(group);
        var context=context(messages);var tool=Tool.builder("lookup").description("schema description "+"D".repeat(3000)).effect(EffectKind.READ_ONLY)
                .synchronous((i,c)->ToolResult.success("unused")).build();
        AgentModel model=new AgentModel(){public String id(){return "budget-model";}public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingModel();}
            public CompletionStage<ModelResponse> generate(ModelRequest r,ModelCallContext c,Consumer<ModelStreamEvent>s){throw new AssertionError("materialization does not dispatch");}};
        var agent=Agent.builder().id("preview-agent").instructions("authority").model(model).tools(List.of(tool)).modelOptions(Map.of("fixture","O".repeat(12000))).build();
        var harness=AgentHarness.builder().clock(Clock.fixed(NOW,ZoneOffset.UTC)).contextProjector(ToolTextPreviewProjector.of(1024,0)).maxRequestBytes(1000000).build();
        var snapshot=harness.materializeStep(agent,context,List.of(),StepSourceEvidence.NONE,List.of(proof(group))).toCompletableFuture().join();
        assertThat(snapshot.providerRequest().messages().stream().filter(m->m.role()==MessageRole.TOOL).findFirst().orElseThrow().toolResultPayload().orElseThrow().requireTextOnly()).contains("incomplete=true");
        long full=count(snapshot.providerRequest());
        assertThat(snapshot.manifest().requestEvidence().canonicalBytes()).isEqualTo(full);
        assertThat(full).isGreaterThan(count(new ModelRequest(snapshot.providerRequest().messages(),List.of(),Map.of()))+12000);
        var exact=AgentHarness.builder().clock(Clock.fixed(NOW,ZoneOffset.UTC)).contextProjector(ToolTextPreviewProjector.of(1024,0)).maxRequestBytes(full).build();
        assertThat(exact.materializeStep(agent,context,List.of(),StepSourceEvidence.NONE,List.of(proof(group))).toCompletableFuture().join().manifest().requestEvidence().canonicalBytes()).isEqualTo(full);
        var tight=AgentHarness.builder().clock(Clock.fixed(NOW,ZoneOffset.UTC)).contextProjector(ToolTextPreviewProjector.of(1024,0)).maxRequestBytes(full-1).build();
        var failure=catchThrowable(()->tight.materializeStep(agent,context,List.of(),StepSourceEvidence.NONE,List.of(proof(group))).toCompletableFuture().join());
        while(failure instanceof CompletionException)failure=failure.getCause();
        assertThat(failure).isInstanceOf(StepMaterializationException.class);
        assertThat(((StepMaterializationException)failure).code()).isEqualTo("harness.request-byte-limit");
    }

    @Test void actualMixedReadAndWriteGroupStaysWholeEvenWhenBothResultsSucceed() throws Exception {
        var requests=new CopyOnWriteArrayList<ModelRequest>();
        var entries=new AtomicInteger();
        AgentModel model=new AgentModel(){public String id(){return "mixed-model";}public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingModel();}
            public CompletionStage<ModelResponse> generate(ModelRequest r,ModelCallContext c,Consumer<ModelStreamEvent>s){
                requests.add(r);int n=requests.size();var calls=n==1?List.of(new ToolCall(ToolCallId.of("read_call"),"read","{}"),new ToolCall(ToolCallId.of("write_call"),"write","{}")):List.<ToolCall>of();
                return CompletableFuture.completedFuture(new ModelResponse(AgentMessage.assistant(MessageId.of("reply_"+n),calls.isEmpty()?"done":"",calls),Optional.empty(),ModelResponseStatus.COMPLETE,calls.isEmpty()?"stop":"tool_calls",ModelUsage.tokens(3,2),Map.of()));
            }};
        var read=Tool.builder("read").description("original read").effect(EffectKind.READ_ONLY).synchronous((i,c)->{entries.incrementAndGet();return ToolResult.success(TEXT);}).build();
        var write=Tool.builder("write").description("original write").effect(EffectKind.WRITE).synchronous((i,c)->{entries.incrementAndGet();return ToolResult.success(TEXT);}).build();
        var agent=Agent.builder().id("mixed-agent").instructions("Use both").model(model).tools(List.of(read,write)).build();
        try(var owner=HarnessAgent.of(agent,AgentHarness.builder().contextProjector(ToolTextPreviewProjector.of(1024,0)).build())) {
            var access=owner.sessionAccess(new CommandIntentInput.IntentActor("host","mixed",CommandIntentInput.ActorKind.HUMAN),"mixed",ignored->true);
            var created=accepted(access.createSession(ParentScopeRef.of(access.creationScope().toCompletableFuture().get(5,TimeUnit.SECONDS).scope()),CreateSessionRequest.defaults(),CommandKey.of("create")));
            var session=access.session(((CommandReceipt.SessionCreated)created.result()).sessionRef());
            var receipt=accepted(session.submit(SubmitRequest.text("both"),CommandKey.of("submit")));
            var turn=((CommandReceipt.TurnAccepted)receipt.result()).turnRef();
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);TurnView view;
            do {view=session.turn(turn).toCompletableFuture().get(5,TimeUnit.SECONDS).turn();if(view.progress().state()==TurnView.Progress.State.TERMINAL)break;Thread.sleep(2);}while(System.nanoTime()<end);
            assertThat(view.progress().termination().orElseThrow().reason()).isEqualTo(TurnView.Termination.Reason.COMPLETED);
            assertThat(entries).hasValue(2);assertThat(requests).hasSize(2);
            assertThat(requests.get(1).messages().stream().filter(m->m.role()==MessageRole.TOOL).map(m->m.toolResultPayload().orElseThrow().requireTextOnly())).containsExactly(TEXT,TEXT);
        }
    }
    private static CommandReceipt accepted(CompletionStage<? extends CommandReply<?>> stage) throws Exception {
        var reply=stage.toCompletableFuture().get(5,TimeUnit.SECONDS);assertThat(reply).isInstanceOf(CommandReply.Accepted.class);
        return ((CommandReply.Accepted<?>)reply).receipt();
    }

    private static List<AgentMessage> project(int bytes,int recent,List<AgentMessage> messages,List<ToolTextPreviewGroup> proofs){return ToolTextPreviewProjector.of(bytes,recent).projectOwned(messages,context(messages),proofs).toCompletableFuture().join();}
    private static HarnessStepContext context(List<AgentMessage> messages){return HarnessStepContext.builder(AgentId.of("preview-agent"),RunId.of("run"),TurnId.of("step"),NOW.plusSeconds(60)).conversation(messages).build();}
    private static List<AgentMessage> group(String id,int n){
        var calls=new ArrayList<ToolCall>();for(int i=0;i<n;i++)calls.add(new ToolCall(ToolCallId.of(id+"_call_"+i),"lookup","{}"));
        var list=new ArrayList<AgentMessage>();list.add(AgentMessage.assistant(MessageId.of(id+"_proposal"),"",calls));
        for(int i=0;i<n;i++)list.add(AgentMessage.tool(MessageId.of(id+"_result_"+i),calls.get(i).id(),TEXT,ToolResultFact.from("lookup",ToolResult.success(TEXT)),Map.of("opaque","unchanged")));
        return List.copyOf(list);
    }
    private static ToolTextPreviewGroup proof(List<AgentMessage> messages){
        var results=new ArrayList<ToolTextPreviewGroup.ResultSource>();
        for(int i=1;i<messages.size();i++){var m=messages.get(i);var material=PublicContentCodec.toolResultPayload(m.toolResultPayload().orElseThrow());
            results.add(new ToolTextPreviewGroup.ResultSource(m.id(),SourceMessageDigests.messageDigest(m),m.inResponseTo().orElseThrow(),OutputRef.of("output_"+i,OutputRef.Kind.TOOL_RESULT,material.digest(),material.byteLength(),"application/json")));}
        return new ToolTextPreviewGroup(TurnRef.of(SessionRef.of("scope","session"),"original-turn"),"original-run",messages.get(0).id(),SourceMessageDigests.messageDigest(messages.get(0)),results);
    }
    private static long count(ModelRequest request){var c=new Counter();ModelRequestProjection.update(c,request);return c.bytes;}
    private static final class Counter extends MessageDigest{long bytes;Counter(){super("exact-canonical-count");}protected void engineUpdate(byte b){bytes++;}protected void engineUpdate(byte[]b,int o,int n){bytes+=n;}protected byte[]engineDigest(){return new byte[0];}protected void engineReset(){bytes=0;}}
}
