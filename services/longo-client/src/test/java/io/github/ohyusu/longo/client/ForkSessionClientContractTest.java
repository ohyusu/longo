package io.github.ohyusu.longo.client;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.profile.GuaranteeRef;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import static org.junit.jupiter.api.Assertions.*;

class ForkSessionClientContractTest {
    private static final SessionRef SOURCE=SessionRef.of("source-scope","source");
    private static final ParentScopeRef PARENT=ParentScopeRef.of("creation-scope");
    private static final CommandIntentInput.IntentActor ACTOR=new CommandIntentInput.IntentActor("issuer","owner",CommandIntentInput.ActorKind.HUMAN);
    private static final Instant NOW=Instant.parse("2026-10-29T00:00:00Z");
    @Test void bothClientsUseOnlyOriginalParentKeyAndExactForkRouteBody()throws Exception {
        var request=new ForkSessionRequest(SOURCE,new ForkSessionRequest.ReplaceTurn(TurnRef.of(SOURCE,"last-turn"),9,4),CreateSessionRequest.defaults());
        var input=input(request);var receipt=receipt(input,ForkSource.of(SOURCE,request.selection(),9,4,0));
        var reply=new AtomicReference<>(new Reply(202,CommandReceiptCodec.encodeAccepted(receipt).bytes()));var captured=new CopyOnWriteArrayList<Request>();var server=server(reply,captured);
        try(var client=client(server)) {
            var result=await(client.forkSession(PARENT,request,CommandKey.of("original-key")));
            assertEquals(receipt,((CommandReply.Accepted<?>)result).receipt());assertEquals(CommandLookupRef.of(PARENT.value(),CommandKey.of("original-key")),result.lookupRef());
            var synchronous=new SessionClient(uri(server),()->"credential",ACTOR,Duration.ofSeconds(5));assertEquals(receipt,synchronous.command("original-key",input));
            for(var actual:captured){assertEquals("POST",actual.method());assertEquals("/v1/session-forks",actual.path());assertEquals(PARENT.value(),actual.scope());assertEquals("original-key",actual.key());assertArrayEquals(CommandIntentCodec.encodeRequest(input).bytes(),actual.body());}
            var cut=ReadCut.of(PARENT.value(),1,"read",NOW);var lookup=CommandLookup.found(PARENT.value(),cut,ReceiptCoverage.of(1),CommandView.of(receipt,Optional.empty()));
            reply.set(new Reply(200,SessionObservationCodec.encode(lookup).bytes()));assertEquals(lookup,await(client.creationCommand(result.lookupRef())));
            assertEquals("GET",captured.get(2).method());assertEquals("/v1/session-creations/commands",captured.get(2).path());assertEquals("original-key",captured.get(2).key());
            assertEquals(3,captured.size(),"No derived CREATE, SUBMIT, allocation or automatic retry");
        }finally{server.stop(0);}
    }
    @Test void matchingFingerprintCannotSubstituteAnotherSourceOrSelection()throws Exception {
        var request=new ForkSessionRequest(SOURCE,new ForkSessionRequest.Prefix(7),CreateSessionRequest.defaults());var input=input(request);
        var reply=new AtomicReference<>(new Reply(202,new byte[0]));var captured=new CopyOnWriteArrayList<Request>();var server=server(reply,captured);
        try(var client=client(server)) {
            for(var wrong:List.of(ForkSource.of(SessionRef.of("other","other"),request.selection(),7,1,7),ForkSource.of(SOURCE,new ForkSessionRequest.Prefix(8),8,1,8))) {
                reply.set(new Reply(202,CommandReceiptCodec.encodeAccepted(receipt(input,wrong)).bytes()));
                var actual=await(client.forkSession(PARENT,request,CommandKey.of("same-key")));
                assertEquals(CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY,((CommandReply.AcceptanceUnconfirmed<?>)actual).reason());
                var sync=new SessionClient(uri(server),()->"credential",ACTOR,Duration.ofSeconds(5));
                assertEquals(SessionClientException.Reason.INVALID_REPLY,assertThrows(SessionClientException.class,()->sync.command("same-key",input)).reason());
            }
            assertEquals(4,captured.size());
        }finally{server.stop(0);}
    }
    @ParameterizedTest
    @CsvSource({
            "1, 128, 32, 262144, true",
            "1, 129, 33, 262145, true",
            "2, 128, 32, 262144, false",
            "1, 127, 32, 262144, false",
            "1, 128, 31, 262144, false",
            "1, 128, 32, 262143, false",
    })
    void creationAndForkCheckTheTargetProfileAgainstTheRequest(
            int guaranteeVersion, int turns, int queued, int bytes, boolean matches) throws Exception {
        var target = CreateSessionRequest.of(Optional.empty(),
                Optional.of(List.of(GuaranteeRef.of("cfa.cancel.before-start-zero-dispatch", guaranteeVersion))),
                Optional.of(CreateSessionRequest.Limits.of(OptionalLong.of(turns), OptionalLong.of(queued),
                        OptionalLong.of(bytes))));
        var fork = new ForkSessionRequest(SOURCE, new ForkSessionRequest.Prefix(7), target);
        var creation = new CommandIntentInput.CreateSession(PARENT.value(), ACTOR, ForkCodec.creation(target), Optional.empty());
        var createKey = CommandKey.of("create-profile");
        var forkKey = CommandKey.of("fork-profile");
        var forkReceipt = receipt(input(fork), ForkSource.of(SOURCE, fork.selection(), 9, 4, 7));
        var createReceipt = CommandReceipt.of(CommandRef.of(PARENT.value(), "create-command"), CommandReceipt.Kind.CREATE_SESSION,
                IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, CommandIntentCodec.encode(creation).digest()),
                1, NOW, forkReceipt.effectiveProfile(), CommandReceipt.SessionCreated.of(SessionRef.of("target-scope", "target")));
        var reply = new AtomicReference<>(new Reply(202, CommandReceiptCodec.encodeAccepted(createReceipt).bytes()));
        var captured = new CopyOnWriteArrayList<Request>();
        var server = server(reply, captured);
        try (var client = client(server)) {
            var sync = new SessionClient(uri(server), () -> "credential", ACTOR, Duration.ofSeconds(5));
            var created = await(client.createSession(PARENT, target, createKey));
            assertProfileClassification(created, sync, creation, createKey, createReceipt, matches);
            reply.set(new Reply(202, CommandReceiptCodec.encodeAccepted(forkReceipt).bytes()));
            var forked = await(client.forkSession(PARENT, fork, forkKey));
            assertProfileClassification(forked, sync, input(fork), forkKey, forkReceipt, matches);
            assertEquals(4, captured.size());
        } finally {
            server.stop(0);
        }
    }

    private static void assertProfileClassification(CommandReply<?> result, SessionClient sync,
            CommandIntentInput input, CommandKey key, CommandReceipt expected, boolean matches) throws Exception {
        assertEquals(CommandLookupRef.of(PARENT.value(), key), result.lookupRef());
        if (matches) {
            assertEquals(expected, assertInstanceOf(CommandReply.Accepted.class, result).receipt());
            assertEquals(expected, sync.command(key.value(), input));
        } else {
            var uncertain = assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class, result);
            assertEquals(CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY, uncertain.reason());
            assertEquals(SessionClientException.Reason.INVALID_REPLY,
                    assertThrows(SessionClientException.class, () -> sync.command(key.value(), input)).reason());
        }
    }

    @Test void lostResponseKeepsOriginalLookupAndDoesNotAutomaticallyReplayFork()throws Exception {
        var request=new ForkSessionRequest(SOURCE,new ForkSessionRequest.Prefix(7),CreateSessionRequest.defaults());
        var reply=new AtomicReference<>(new Reply(202,"{".getBytes(StandardCharsets.UTF_8)));var captured=new CopyOnWriteArrayList<Request>();var server=server(reply,captured);
        try(var client=client(server)) {
            var result=await(client.forkSession(PARENT,request,CommandKey.of("retained-key")));
            assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class,result);assertEquals(CommandLookupRef.of(PARENT.value(),CommandKey.of("retained-key")),result.lookupRef());
            assertEquals(1,captured.size());
        }finally{server.stop(0);}
    }
    private static CommandIntentInput.ForkSession input(ForkSessionRequest r){return new CommandIntentInput.ForkSession(PARENT.value(),ACTOR,r,Optional.empty());}
    private static CommandReceipt receipt(CommandIntentInput input,ForkSource source)throws Exception {
        EffectiveProfile base;try(var stream=ForkSessionClientContractTest.class.getResourceAsStream("/submit-accepted.json")){assertNotNull(stream);base=CommandReceiptReader.readAccepted(stream.readAllBytes()).effectiveProfile();}
        var profile=EffectiveProfile.withSessionForks(base,EffectiveProfile.ForkLimits.standard());
        return CommandReceipt.of(CommandRef.of(PARENT.value(),"one-fork-command"),CommandReceipt.Kind.FORK_SESSION,IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION,CommandIntentCodec.encode(input).digest()),1,NOW,profile,new CommandReceipt.SessionForked(SessionRef.of("target-scope","target"),source,0));
    }
    private static HttpServer server(AtomicReference<Reply> reply,List<Request> captured)throws Exception {
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext("/",exchange->{try(exchange){captured.add(new Request(exchange.getRequestMethod(),exchange.getRequestURI().getRawPath(),exchange.getRequestHeaders().getFirst("CFA-Command-Scope"),exchange.getRequestHeaders().getFirst("Idempotency-Key"),exchange.getRequestBody().readAllBytes()));var r=reply.get();exchange.getResponseHeaders().set("Content-Type","application/json");exchange.sendResponseHeaders(r.status(),r.bytes().length);exchange.getResponseBody().write(r.bytes());}});server.start();return server;
    }
    private static AgentClient client(HttpServer server){return AgentClient.open(ClientOptions.of(uri(server),()->"credential",ACTOR.issuerId(),ACTOR.subjectId(),ClientOptions.ActorKind.HUMAN,Duration.ofSeconds(5),4194304,1048576));}
    private static URI uri(HttpServer s){return URI.create("http://127.0.0.1:"+s.getAddress().getPort());}
    private static <T>T await(CompletionStage<T> stage)throws Exception{return stage.toCompletableFuture().get(5,TimeUnit.SECONDS);}
    private record Request(String method,String path,String scope,String key,byte[] body){}
    private record Reply(int status,byte[] bytes){}
}
