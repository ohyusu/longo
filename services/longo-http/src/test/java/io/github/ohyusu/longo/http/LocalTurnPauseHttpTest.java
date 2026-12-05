package io.github.ohyusu.longo.http;

import static io.github.ohyusu.longo.api.profile.EffectiveProfile.Capability.*;
import io.github.ohyusu.longo.api.*;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.client.*;
import io.github.ohyusu.longo.harness.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class LocalTurnPauseHttpTest {
    @Test void actualHttpSameKeyEightWayCausesCurrentAuthorityAndOriginalReleaseReceiptsUseOneLocalAuthority()throws Exception{
        AtomicInteger providers=new AtomicInteger(),tools=new AtomicInteger();CountDownLatch entered=new CountDownLatch(1);CompletableFuture<ToolResult> held=new CompletableFuture<>();
        AgentModel model=new AgentModel(){public String id(){return "pause-http";}public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingModel();}
            public CompletionStage<ModelResponse> generate(ModelRequest r,ModelCallContext c,Consumer<ModelStreamEvent> sink){int n=providers.incrementAndGet();return CompletableFuture.completedFuture(ModelResponse.completed(
                AgentMessage.assistant(MessageId.of("answer-"+n),n==1?"":"done",n==1?List.of(new ToolCall(ToolCallId.of("call"),"lookup","{}")):List.of())));}};
        var tool=new Tool(ToolSpec.builder("lookup").description("Actual held read").inputSchema("{\"type\":\"object\"}").build(),EffectKind.READ_ONLY,Duration.ofSeconds(10),(i,c)->{tools.incrementAndGet();entered.countDown();return held;});
        var permissions=new AtomicReference<Set<SessionPrincipal.Permission>>(Set.copyOf(EnumSet.allOf(SessionPrincipal.Permission.class)));
        var actor=new CommandIntentInput.IntentActor("pause-http","owner",CommandIntentInput.ActorKind.SERVICE);
        ExecutorService callers=Executors.newFixedThreadPool(8);
        try(HarnessAgent owner=HarnessAgent.builder(Agent.builder().id("pause-http").instructions("Call lookup").model(model).tool(tool).build(), AgentHarness.builder().build())
                .maxSessionUpdates(2)
                .maxSessionPauseCauses(2)
                .build();
            SessionHttpServer server=SessionHttpServer.localV1(owner,token->token.equals("business-token")?Optional.of(new SessionPrincipal("tenant","app",actor,"sha256:"+"a".repeat(64),permissions.get())):Optional.empty(),"tenant","app",0,4,32);
            AgentClient client=AgentClient.open(ClientOptions.of(server.uri(),()->"business-token",actor.issuerId(),actor.subjectId(),ClientOptions.ActorKind.SERVICE,Duration.ofSeconds(10),4194304,1048576))){
            var parent=await(client.creationScope());assertThat(parent.supportedProfiles()).anySatisfy(p->assertThat(p.capabilities()).containsExactly(SESSION_UPDATES, TURN_PAUSE));
            var creation=accepted(await(client.createSession(ParentScopeRef.of(parent.scope()),CreateSessionRequest.defaults(),CommandKey.of("create"))));
            try(SessionHandle h=client.session(creation.result().sessionRef())){
                var work=accepted(await(h.submit(SubmitRequest.text("work"),CommandKey.of("work"))));var turn=work.result().turnRef();assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
                var pause=new PauseTurnRequest("exact HTTP cause");List<CompletableFuture<CommandReceipt>> requests=new ArrayList<>();
                for(int i=0;i<8;i++)requests.add(CompletableFuture.supplyAsync(()->accepted(h.pauseTurn(turn,pause,CommandKey.of("pause-1")).toCompletableFuture().join()).receipt(),callers));
                var original=requests.get(0).get(10,TimeUnit.SECONDS);byte[] bytes=CommandReceiptCodec.encode(original).bytes();
                for(var pending:requests)assertThat(CommandReceiptCodec.encode(pending.get(10,TimeUnit.SECONDS)).bytes()).isEqualTo(bytes);
                var first=((CommandReceipt.PauseCauseTargeted)original.result()).causeRef();
                var second=accepted(await(h.pauseTurn(turn,pause,CommandKey.of("pause-2")))).result().causeRef();
                assertThat(await(h.pauseState(turn)).activeCauses()).hasSize(2);
                assertThat(await(h.pauseState(turn)).gate()).isEqualTo(TurnPauseResponse.Gate.PAUSE_REQUESTED);
                var release=accepted(await(h.resumeTurn(turn,new ResumeTurnRequest(first),CommandKey.of("release-1"))));
                permissions.set(Set.of(SessionPrincipal.Permission.READ,SessionPrincipal.Permission.PAUSE_TURN));
                var denied=await(h.resumeTurn(turn,new ResumeTurnRequest(first),CommandKey.of("release-1")));
                assertThat(denied).isInstanceOf(CommandReply.AcceptanceUnconfirmed.class);
                assertThat(((CommandReply.AcceptanceUnconfirmed<?>)denied).errorDeclaration().orElseThrow().code()).isEqualTo("FORBIDDEN");
                permissions.set(Set.copyOf(EnumSet.allOf(SessionPrincipal.Permission.class)));
                var again=await(h.resumeTurn(turn,new ResumeTurnRequest(first),CommandKey.of("release-again")));
                assertThat(again).isInstanceOf(CommandReply.Rejected.class);assertThat(((CommandReply.Rejected<?>)again).error().code()).isEqualTo("ALREADY_RELEASED");
                assertThat(CommandReceiptCodec.encode(accepted(await(h.resumeTurn(turn,new ResumeTurnRequest(first),CommandKey.of("release-1")))).receipt()).bytes()).isEqualTo(CommandReceiptCodec.encode(release.receipt()).bytes());
                held.complete(ToolResult.success("original read"));until(h,turn,p->p.gate()==TurnPauseResponse.Gate.PAUSED);
                assertThat(providers).hasValue(1);assertThat(tools).hasValue(1);
                try(SessionHandle observer=client.session(h.ref())){assertThat(await(observer.pauseState(turn)).activeCauses()).containsExactly(second);}
                assertThat(await(h.pauseState(turn)).activeCauses()).containsExactly(second);
                accepted(await(h.closeNewWork(CommandKey.of("close"))));accepted(await(h.resumeTurn(turn,new ResumeTurnRequest(second),CommandKey.of("release-2"))));
                until(h,turn,p->p.gate()==TurnPauseResponse.Gate.TERMINAL);
                assertThat(providers).hasValue(2);assertThat(tools).hasValue(1);
                var originalView=await(h.command(CommandKey.of("pause-1"))).commandView().orElseThrow();
                assertThat(CommandReceiptCodec.encode(originalView.receipt()).bytes()).isEqualTo(bytes);
                assertThat(originalView.control().orElseThrow().application().state()).isEqualTo(ControlObservation.Application.State.APPLIED);
                assertThat(await(h.pauseTurn(turn,pause,CommandKey.of("new-terminal")))).isInstanceOf(CommandReply.Rejected.class);
            }
        }finally{held.complete(ToolResult.success("cleanup"));callers.shutdownNow();assertThat(callers.awaitTermination(5,TimeUnit.SECONDS)).isTrue();}
    }
    private static <R extends CommandReceipt.Result>CommandReply.Accepted<R> accepted(CommandReply<R> value){assertThat(value).isInstanceOf(CommandReply.Accepted.class);return (CommandReply.Accepted<R>)value;}
    private static <T>T await(CompletionStage<T> value)throws Exception{return value.toCompletableFuture().get(10,TimeUnit.SECONDS);}
    private static TurnPauseResponse until(SessionHandle h,TurnRef t,Predicate<TurnPauseResponse> predicate)throws Exception{long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);do{var v=await(h.pauseState(t));if(predicate.test(v))return v;Thread.sleep(5);}while(System.nanoTime()<end);throw new AssertionError("Original pause source did not settle");}
}
