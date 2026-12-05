package io.github.ohyusu.longo.http;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.protocol.decode.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ContextHttpRouteTest {
    static final SessionRef SESSION=SessionRef.of("scope","session");
    static final CommandIntentInput.IntentActor ACTOR=new CommandIntentInput.IntentActor("issuer","owner",CommandIntentInput.ActorKind.HUMAN);
    static final Set<SessionPrincipal.Permission> ALL=Set.copyOf(EnumSet.allOf(SessionPrincipal.Permission.class));
    static final byte[] OK="{\"apiVersion\":\"1\"}".getBytes(StandardCharsets.UTF_8);
    @Test void contextRoutesPreserveIndependentCommandIdentityKeyAndOriginalBody()throws Exception {
        var captured=new CopyOnWriteArrayList<SessionEndpoint.Request>();var permissions=new AtomicReference<>(ALL);
        SessionEndpoint endpoint=(principal,request,current)->{captured.add(request);return new SessionEndpoint.Response(200,OK);};
        try(var server=server(endpoint,permissions)) {
            var request=new ContextPreparationRequest.Retrieval(TurnRef.of(SESSION,"origin"),0,7,"host-documents",Optional.empty(),"original query",4);
            var prepare=new CommandIntentInput.PrepareContext(SESSION,ACTOR,request,Optional.empty());var cancel=new CommandIntentInput.CancelContextWork(SESSION,ACTOR,CommandRef.of("scope","prepare-command"),Optional.empty());
            assertEquals(200,send(server,"POST","/context/preparations","prepare-key",CommandIntentCodec.encodeRequest(prepare).bytes()).statusCode());
            assertEquals(200,send(server,"POST","/context/cancellations","cancel-key",CommandIntentCodec.encodeRequest(cancel).bytes()).statusCode());
            assertEquals(200,send(server,"GET","/context/work/prepare-command",null,null).statusCode());assertEquals(200,send(server,"GET","/context",null,null).statusCode());
            assertEquals(List.of(SessionEndpoint.Operation.PREPARE_CONTEXT,SessionEndpoint.Operation.CANCEL_CONTEXT_WORK,SessionEndpoint.Operation.CONTEXT_WORK,SessionEndpoint.Operation.CONTEXT_STATE),captured.stream().map(SessionEndpoint.Request::operation).toList());
            for(var got:captured){assertEquals(Optional.of("scope"),got.scope());assertEquals(Optional.of("session"),got.sessionId());assertTrue(got.childCommandId().isEmpty());assertTrue(got.turnId().isEmpty());}
            assertEquals(Optional.of("prepare-command"),captured.get(2).contextCommandId());assertEquals(Optional.of("prepare-key"),captured.get(0).key());assertEquals(Optional.of("cancel-key"),captured.get(1).key());assertTrue(captured.get(2).key().isEmpty());assertTrue(captured.get(3).body().isEmpty());
            var reader=SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION);
            assertArrayEquals(CommandIntentCodec.encode(prepare).bytes(),reader.read(captured.get(0).body().orElseThrow(),new CommandReadContext.PrepareContext(SESSION,ACTOR,Optional.empty())).canonicalIntent().bytes());
            assertArrayEquals(CommandIntentCodec.encode(cancel).bytes(),reader.read(captured.get(1).body().orElseThrow(),new CommandReadContext.CancelContextWork(SESSION,ACTOR,Optional.empty())).canonicalIntent().bytes());
        }
    }
    @Test void readPreparationAndCancelHaveSeparatePermissionsAndMalformedRoutesNeverReachAuthority()throws Exception {
        var permissions=new AtomicReference<Set<SessionPrincipal.Permission>>(Set.of(SessionPrincipal.Permission.PREPARE_CONTEXT));var calls=new AtomicInteger();
        SessionEndpoint endpoint=(principal,request,current)->{calls.incrementAndGet();return new SessionEndpoint.Response(200,OK);};
        try(var server=server(endpoint,permissions)) {
            assertEquals(403,send(server,"GET","/context",null,null).statusCode());assertEquals(403,send(server,"GET","/context/work/original",null,null).statusCode());assertEquals(403,send(server,"POST","/context/cancellations","key",OK).statusCode());
            permissions.set(Set.of(SessionPrincipal.Permission.READ));assertEquals(403,send(server,"POST","/context/preparations","key",OK).statusCode());assertEquals(400,send(server,"GET","/context?query=secret",null,null).statusCode());assertEquals(404,send(server,"GET","/context/work/original/extra",null,null).statusCode());
            permissions.set(ALL);assertEquals(400,send(server,"POST","/context/preparations",null,OK).statusCode());assertEquals(0,calls.get());
            permissions.set(Set.of(SessionPrincipal.Permission.READ));assertEquals(200,send(server,"GET","/context/work/original",null,null).statusCode());assertEquals(1,calls.get());
        }
    }
    @Test void currentAuthorityPredicateRechecksPermissionAfterFraming()throws Exception {
        var permissions=new AtomicReference<>(ALL);var checked=new AtomicBoolean();
        SessionEndpoint endpoint=(principal,request,current)->{permissions.set(Set.of());checked.set(!current.test(SessionPrincipal.Permission.PREPARE_CONTEXT));return new SessionEndpoint.Response(403,OK);};
        try(var server=server(endpoint,permissions)){assertEquals(403,send(server,"POST","/context/preparations","key",OK).statusCode());assertTrue(checked.get());}
    }
    static SessionHttpServer server(SessionEndpoint endpoint,AtomicReference<Set<SessionPrincipal.Permission>> permissions)throws Exception{return new SessionHttpServer(endpoint,token->Optional.of(new SessionPrincipal("tenant","app",ACTOR,"sha256:"+"a".repeat(64),permissions.get())),new InetSocketAddress("127.0.0.1",0),2,8);}
    static HttpResponse<byte[]> send(SessionHttpServer server,String method,String suffix,String key,byte[] body)throws Exception {var request=HttpRequest.newBuilder(server.uri().resolve("/v1/sessions/session"+suffix)).timeout(Duration.ofSeconds(5)).header("Authorization","Bearer credential").header("CFA-Command-Scope","scope");if(key!=null)request.header("Idempotency-Key",key);if(body!=null)request.header("Content-Type","application/json");return HttpClient.newHttpClient().send(request.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofByteArray(body)).build(),HttpResponse.BodyHandlers.ofByteArray());}
}
