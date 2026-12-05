package io.github.ohyusu.longo.client;

import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ContextClientContractTest {
    static final SessionRef SESSION=SessionRef.of("original-scope","original-session");
    static final TurnRef ORIGIN=TurnRef.of(SESSION,"origin-turn");
    static final CommandRef COMMAND=CommandRef.of(SESSION.scope(),"prepare-original");
    static final CommandIntentInput.IntentActor ACTOR=new CommandIntentInput.IntentActor("issuer","owner",CommandIntentInput.ActorKind.HUMAN);
    static final Instant NOW=Instant.parse("2026-10-27T01:00:00Z");
    static final String A="sha256:"+"a".repeat(64),B="sha256:"+"b".repeat(64);
    @Test void bothClientsSendExactPreparationCancelAndReadsWithoutHiddenRetries() throws Exception {
        var request=request();var input=new CommandIntentInput.PrepareContext(SESSION,ACTOR,request,Optional.empty());
        var receipt=receipt(input,COMMAND,accepted(ORIGIN,0,7));
        var response=new AtomicReference<>(new Reply(202,CommandReceiptCodec.encodeAccepted(receipt).bytes()));
        var captured=new CopyOnWriteArrayList<Request>();var server=server(response,captured);
        try(var client=client(server);var handle=client.session(SESSION)) {
            var sync=sync(server);var key=CommandKey.of("original-key");
            assertEquals(receipt,((CommandReply.Accepted<?>)await(handle.prepareContext(request,key))).receipt());assertEquals(receipt,sync.command(key.value(),input));
            for(var sent:captured){assertEquals("POST",sent.method());assertEquals("/v1/sessions/original-session/context/preparations",sent.path());assertEquals(key.value(),sent.key());assertEquals(SESSION.scope(),sent.scope());assertArrayEquals(CommandIntentCodec.encodeRequest(input).bytes(),sent.body());}
            var cancellation=new CommandIntentInput.CancelContextWork(SESSION,ACTOR,COMMAND,Optional.empty());
            var cancelled=receipt(cancellation,CommandRef.of(SESSION.scope(),"cancel-original"),new CommandReceipt.ContextWorkTargeted(SESSION,COMMAND));
            response.set(new Reply(202,CommandReceiptCodec.encodeAccepted(cancelled).bytes()));
            assertEquals(cancelled,((CommandReply.Accepted<?>)await(handle.cancelContextWork(COMMAND,CommandKey.of("cancel-key")))).receipt());assertEquals(cancelled,sync.command("cancel-key",cancellation));
            for(var sent:captured.subList(2,4)){assertEquals("/v1/sessions/original-session/context/cancellations",sent.path());assertArrayEquals(CommandIntentCodec.encodeRequest(cancellation).bytes(),sent.body());}
            var work=work(receipt);response.set(new Reply(200,ContextWorkCodec.encode(work).bytes()));
            assertEquals(work,await(handle.contextWork(COMMAND)));assertEquals(work,sync.contextWork(SESSION,COMMAND));
            var state=new ContextStateResponse(SESSION,cut(),1,8);response.set(new Reply(200,ContextWorkCodec.encode(state).bytes()));
            assertEquals(state,await(handle.contextState()));assertEquals(state,sync.contextState(SESSION));
            for(var sent:captured.subList(4,8)){assertEquals("GET",sent.method());assertNull(sent.key());assertEquals(0,sent.body().length);}
            assertEquals("/v1/sessions/original-session/context/work/prepare-original",captured.get(4).path());assertEquals("/v1/sessions/original-session/context",captured.get(6).path());assertEquals(8,captured.size());
        } finally {server.stop(0);}
    }
    @Test void matchingFingerprintDoesNotAcceptChangedOriginalTurnRevisionOrCancellationTarget() throws Exception {
        var request=request();var input=new CommandIntentInput.PrepareContext(SESSION,ACTOR,request,Optional.empty());
        var response=new AtomicReference<>(new Reply(500,new byte[]{'{' , '}'}));var captured=new CopyOnWriteArrayList<Request>();var server=server(response,captured);
        try(var client=client(server);var handle=client.session(SESSION)) {
            var sync=sync(server);
            for(var bad:List.of(accepted(TurnRef.of(SESSION,"other-turn"),0,7),accepted(TurnRef.of(SessionRef.of(SESSION.scope(),"other-session"),"origin-turn"),0,7),accepted(ORIGIN,1,7),accepted(ORIGIN,0,8),new CommandReceipt.ContextWorkAccepted(ContextPreparationRequest.Kind.RETRIEVAL,ORIGIN,RunId.of("origin-run"),Optional.empty(),0,7))) {
                response.set(new Reply(202,CommandReceiptCodec.encodeAccepted(receipt(input,COMMAND,bad)).bytes()));
                var uncertain=(CommandReply.AcceptanceUnconfirmed<?>)await(handle.prepareContext(request,CommandKey.of("original-key")));
                assertEquals(CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY,uncertain.reason());assertEquals(CommandLookupRef.of(SESSION.scope(),CommandKey.of("original-key")),uncertain.lookupRef());
                assertEquals(SessionClientException.Reason.INVALID_REPLY,assertThrows(SessionClientException.class,()->sync.command("original-key",input)).reason());
            }
            var cancel=new CommandIntentInput.CancelContextWork(SESSION,ACTOR,COMMAND,Optional.empty());
            response.set(new Reply(202,CommandReceiptCodec.encodeAccepted(receipt(cancel,CommandRef.of(SESSION.scope(),"cancel"),new CommandReceipt.ContextWorkTargeted(SESSION,CommandRef.of(SESSION.scope(),"unrelated")))).bytes()));
            assertEquals(CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY,((CommandReply.AcceptanceUnconfirmed<?>)await(handle.cancelContextWork(COMMAND,CommandKey.of("cancel-key")))).reason());
            assertEquals(SessionClientException.Reason.INVALID_REPLY,assertThrows(SessionClientException.class,()->sync.command("cancel-key",cancel)).reason());
            assertEquals(12,captured.size());
        } finally {server.stop(0);}
    }
    @Test void observationsJoinExactSessionAndPreparationAndDoNotAutomaticallyRetry() throws Exception {
        var input=new CommandIntentInput.PrepareContext(SESSION,ACTOR,request(),Optional.empty());
        var unrelated=receipt(input,CommandRef.of(SESSION.scope(),"other-command"),accepted(ORIGIN,0,7));
        var response=new AtomicReference<>(new Reply(200,ContextWorkCodec.encode(work(unrelated)).bytes()));var captured=new CopyOnWriteArrayList<Request>();var server=server(response,captured);
        try(var client=client(server);var handle=client.session(SESSION)) {
            assertEquals(ReadFailure.Reason.INVALID_REPLY,((ReadFailure)assertThrows(ExecutionException.class,()->await(handle.contextWork(COMMAND))).getCause()).reason());
            assertEquals(SessionClientException.Reason.INVALID_REPLY,assertThrows(SessionClientException.class,()->sync(server).contextWork(SESSION,COMMAND)).reason());
            response.set(new Reply(200,ContextWorkCodec.encode(new ContextStateResponse(SessionRef.of(SESSION.scope(),"other-session"),cut(),1,8)).bytes()));
            assertEquals(ReadFailure.Reason.INVALID_REPLY,((ReadFailure)assertThrows(ExecutionException.class,()->await(handle.contextState())).getCause()).reason());
            assertEquals(SessionClientException.Reason.INVALID_REPLY,assertThrows(SessionClientException.class,()->sync(server).contextState(SESSION)).reason());
            assertThrows(IllegalArgumentException.class,()->handle.contextWork(CommandRef.of("other-scope","command")));
            assertThrows(IllegalArgumentException.class,()->handle.cancelContextWork(CommandRef.of("other-scope","command"),CommandKey.of("key")));
            response.set(new Reply(500,new byte[]{'{','}'}));
            assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class,await(handle.prepareContext(request(),CommandKey.of("uncertain-key"))));
            assertEquals(5,captured.size());
        } finally {server.stop(0);}
    }
    @Test void submitKeepsContextAndMemoryInOneOriginalIntentAndDetachStopsNetwork() throws Exception {
        var memoryScope=new MemoryScopeRef("memory");var memory=new MemoryUse(memoryScope,List.of(new MemoryClaimVersion(new MemoryClaimRef(memoryScope,COMMAND),1,B)));
        var request=SubmitRequest.text("use candidate").withContext(new ContextUse(COMMAND,A,0)).withMemory(memory);
        var raw=new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(request.content(),request.metadata()),Optional.empty(),request.expectedConfigRevision(),request.deadline(),request.memory(),request.context());
        var input=new CommandIntentInput.Submit(SESSION,ACTOR,raw,Optional.empty());
        var receipt=receipt(input,CommandRef.of(SESSION.scope(),"submit-original"),CommandReceipt.TurnAccepted.of(TurnRef.of(SESSION,"next-turn")));
        var response=new AtomicReference<>(new Reply(202,CommandReceiptCodec.encodeAccepted(receipt).bytes()));var captured=new CopyOnWriteArrayList<Request>();var server=server(response,captured);
        try(var client=client(server);var handle=client.session(SESSION)) {
            assertInstanceOf(CommandReply.Accepted.class,await(handle.submit(request,CommandKey.of("submit-key"))));assertArrayEquals(CommandIntentCodec.encodeRequest(input).bytes(),captured.get(0).body());
            handle.close();assertThrows(ReadFailure.class,handle::contextState);assertThrows(ReadFailure.class,()->handle.contextWork(COMMAND));assertThrows(ReadFailure.class,()->handle.prepareContext(request(),CommandKey.of("key")));assertThrows(ReadFailure.class,()->handle.cancelContextWork(COMMAND,CommandKey.of("key")));assertEquals(1,captured.size());
        } finally {server.stop(0);}
    }
    static ContextPreparationRequest request(){return new ContextPreparationRequest.Summary(ORIGIN,0,7,"host-summary",Optional.of(NOW.plusSeconds(60)),1024);}
    static CommandReceipt.ContextWorkAccepted accepted(TurnRef origin,long revision,long head){return new CommandReceipt.ContextWorkAccepted(ContextPreparationRequest.Kind.SUMMARY,origin,RunId.of("origin-run"),Optional.of(TurnId.of("summary-call")),revision,head);}
    static CommandReceipt receipt(CommandIntentInput input,CommandRef command,CommandReceipt.Result result)throws Exception {
        EffectiveProfile base;try(var in=ContextClientContractTest.class.getResourceAsStream("/submit-accepted.json")){assertNotNull(in);base=CommandReceiptReader.readAccepted(in.readAllBytes()).effectiveProfile();}
        var kind=input instanceof CommandIntentInput.PrepareContext?CommandReceipt.Kind.PREPARE_CONTEXT:input instanceof CommandIntentInput.CancelContextWork?CommandReceipt.Kind.CANCEL_CONTEXT_WORK:CommandReceipt.Kind.SUBMIT;
        return CommandReceipt.of(command,kind,IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION,CommandIntentCodec.encode(input).digest()),2,NOW,EffectiveProfile.withContextOperations(EffectiveProfile.withMemory(base),EffectiveProfile.ContextLimits.standard()),result);
    }
    static ContextWorkResponse work(CommandReceipt receipt) {
        var attempts=List.of(new ContextWorkResponse.ModelAttempt("attempt",A,Optional.of(B),ModelUsage.unreported()));
        var observation=new ContextWorkResponse.AttemptObservation(ContextWorkCodec.attemptStateRef(
                (CommandReceipt.ContextWorkAccepted)receipt.result(),attempts),NOW.plusSeconds(30));
        return new ContextWorkResponse(cut(),receipt,request(),4,NOW.plusSeconds(60),ContextWorkResponse.Execution.SUCCEEDED,
                Optional.of(A),Optional.of(new ContextWorkResponse.Candidate(B,A,0,NOW.plusSeconds(120),ContextWorkResponse.CandidateState.AVAILABLE)),
                attempts,Optional.of(observation),List.of(),Optional.empty());
    }
    static ReadCut cut(){return ReadCut.of(SESSION.scope(),5,"view",NOW.plusSeconds(30));}
    static HttpServer server(AtomicReference<Reply> reply,List<Request> captured)throws Exception {var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext("/",exchange->{try(exchange){captured.add(new Request(exchange.getRequestMethod(),exchange.getRequestURI().getRawPath(),exchange.getRequestHeaders().getFirst("CFA-Command-Scope"),exchange.getRequestHeaders().getFirst("Idempotency-Key"),exchange.getRequestBody().readAllBytes()));var response=reply.get();exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(response.status(),response.body().length);exchange.getResponseBody().write(response.body());}});server.start();return server;}
    static URI uri(HttpServer server){return URI.create("http://127.0.0.1:"+server.getAddress().getPort());}
    static AgentClient client(HttpServer server){return AgentClient.open(ClientOptions.of(uri(server),()->"credential",ACTOR.issuerId(),ACTOR.subjectId(),ClientOptions.ActorKind.HUMAN,Duration.ofSeconds(5),4194304,1048576));}
    static SessionClient sync(HttpServer server){return new SessionClient(uri(server),()->"credential",ACTOR,Duration.ofSeconds(5));}
    static <T>T await(CompletionStage<T> stage)throws Exception{return stage.toCompletableFuture().get(5,TimeUnit.SECONDS);}
    record Reply(int status,byte[] body){} record Request(String method,String path,String scope,String key,byte[] body){}
}
