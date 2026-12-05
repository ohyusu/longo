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
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ForkSessionHttpRouteTest {
    private static final CommandIntentInput.IntentActor ACTOR=new CommandIntentInput.IntentActor("issuer","owner",CommandIntentInput.ActorKind.HUMAN);
    private static final byte[] OK="{\"apiVersion\":\"1\"}".getBytes(StandardCharsets.UTF_8);
    @Test void forkHasIndependentPermissionAndUsesOriginalCreationScopeKeyAndExactBody()throws Exception {
        var captured=new CopyOnWriteArrayList<SessionEndpoint.Request>();var permissions=new AtomicReference<Set<SessionPrincipal.Permission>>(Set.of(SessionPrincipal.Permission.READ,SessionPrincipal.Permission.CREATE_SESSION));
        SessionEndpoint endpoint=(principal,request,current)->{captured.add(request);assertTrue(current.test(SessionPrincipal.Permission.FORK_SESSION));return new SessionEndpoint.Response(200,OK);};
        try(var server=new SessionHttpServer(endpoint,token->Optional.of(new SessionPrincipal("tenant","app",ACTOR,"sha256:"+"a".repeat(64),permissions.get())),new InetSocketAddress("127.0.0.1",0),2,8)){
            var request=new ForkSessionRequest(SessionRef.of("source","s"),new ForkSessionRequest.Prefix(5),CreateSessionRequest.defaults());
            var input=new CommandIntentInput.ForkSession("parent",ACTOR,request,Optional.empty());byte[] body=CommandIntentCodec.encodeRequest(input).bytes();
            assertEquals(403,request(server,"/v1/session-forks","original-key",body).statusCode());assertEquals(0,captured.size());
            permissions.set(Set.of(SessionPrincipal.Permission.FORK_SESSION));
            assertEquals(200,request(server,"/v1/session-forks","original-key",body).statusCode());
            var actual=captured.get(0);assertEquals(SessionEndpoint.Operation.FORK_SESSION,actual.operation());assertEquals(Optional.of("parent"),actual.scope());assertEquals(Optional.of("original-key"),actual.key());assertTrue(actual.sessionId().isEmpty());assertTrue(actual.turnId().isEmpty());
            var decoded=SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION).read(actual.body().orElseThrow(),new CommandReadContext.Fork("parent",ACTOR,Optional.empty()));assertArrayEquals(CommandIntentCodec.encode(input).bytes(),decoded.canonicalIntent().bytes());
            assertEquals(400,request(server,"/v1/session-forks",null,body).statusCode());
            assertEquals(404,request(server,"/v1/session-forks/unknown","original-key",body).statusCode());assertEquals(1,captured.size());
        }
        // This framing seam checks FORK_SESSION only; target CREATE and source READ remain authority gates.
    }
    private static HttpResponse<byte[]> request(SessionHttpServer s,String path,String key,byte[] body)throws Exception{
        var builder=HttpRequest.newBuilder(s.uri().resolve(path)).timeout(Duration.ofSeconds(5)).header("Authorization","Bearer credential").header("CFA-Command-Scope","parent").header("Content-Type","application/json");if(key!=null)builder.header("Idempotency-Key",key);
        return HttpClient.newHttpClient().send(builder.POST(HttpRequest.BodyPublishers.ofByteArray(body)).build(),HttpResponse.BodyHandlers.ofByteArray());
    }
}
