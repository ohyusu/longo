package branchconsumer;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.client.*;
import io.github.ohyusu.longo.harness.*;
import io.github.ohyusu.longo.http.*;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import static branchconsumer.LocalForkConsumer.*;

/** New narrow oracle only: an existing FORK key cannot bypass current source READ permission. */
public final class LocalForkReplayConsumer {
    public static void main(String[] args) throws Exception {
        output = Path.of(args[0]); Files.createDirectories(output);
        var permissions = new AtomicReference<>(ALL);
        var revokeAtBoundary = new AtomicBoolean();
        var revokedStatus = new AtomicInteger(-1);
        var calls = new AtomicInteger();
        AgentModel model = new AgentModel() {
            public String id() { return "fork-replay-oracle"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("answer-" + calls.incrementAndGet()), "answer", List.of())));
            }
        };
        try (var owner = HarnessAgent.builder(Agent.builder().id("fork-replay-agent").instructions("Answer").model(model).build(), AgentHarness.builder().build())
                .forks(new EffectiveProfile.ForkLimits(3, 4096, 4096, 4_194_304))
                .build()) {
            var endpoint = new LocalSessionEndpoint(owner, "tenant", "app");
            SessionEndpoint gate = (principal, request, current) -> {
                boolean revoke = request.operation() == SessionEndpoint.Operation.FORK_SESSION
                        && revokeAtBoundary.compareAndSet(true, false);
                if (revoke) {
                    var reduced = EnumSet.allOf(SessionPrincipal.Permission.class); reduced.remove(SessionPrincipal.Permission.READ);
                    permissions.set(Set.copyOf(reduced));
                }
                var response = endpoint.handle(principal, request, current);
                if (revoke) {
                    saveUnchecked("revoked-replay-authority.json", response.body());
                    revokedStatus.set(response.status());
                }
                return response;
            };
            try (var server = new SessionHttpServer(gate, token -> Optional.of(new SessionPrincipal("tenant", "app", ACTOR,
                    OWNER, permissions.get())), new InetSocketAddress("127.0.0.1", 0), 2, 8);
                 var client = AgentClient.open(ClientOptions.of(server.uri(), () -> "consumer-credential", ACTOR.issuerId(),
                         ACTOR.subjectId(), ClientOptions.ActorKind.HUMAN, Duration.ofSeconds(8), 4_194_304, 1_048_576))) {
                var parent = ParentScopeRef.of(await(client.creationScope()).scope());
                var sourceRef = accepted(await(client.createSession(parent, CreateSessionRequest.defaults(), CommandKey.of("source")))).result().sessionRef();
                try (var source = client.session(sourceRef)) {
                    finish(source, "source", "input");
                    var request = new ForkSessionRequest(sourceRef, new ForkSessionRequest.Prefix(await(source.snapshot()).historyHead()),
                            CreateSessionRequest.defaults());
                    var winner = accepted(await(client.forkSession(parent, request, CommandKey.of("original-key"))));
                    long before = await(client.creationScope()).readCut().revision();
                    revokeAtBoundary.set(true);
                    var denied = await(client.forkSession(parent, request, CommandKey.of("original-key")));
                    require(revokedStatus.get() == 403 && Files.readString(output.resolve("revoked-replay-authority.json"),
                            StandardCharsets.UTF_8).contains("FORBIDDEN"),
                            "Existing FORK key must not disclose retained receipt after READ revocation");
                    require(!(denied instanceof CommandReply.Accepted<?>), "Client may not return an accepted receipt after READ revocation");
                    require(denied.lookupRef().equals(winner.lookupRef()), "Denied exchange retains original identity");
                    permissions.set(ALL);
                    require(await(client.creationScope()).readCut().revision() == before, "Denied replay must not mutate parent authority");
                    require(winner.receipt().equals(await(client.creationCommand(winner.lookupRef())).commandView().orElseThrow().receipt()),
                            "Restored authorization recovers the original receipt");
                    require(winner.receipt().equals(accepted(await(client.forkSession(parent, request, CommandKey.of("original-key")))).receipt()),
                            "Authorized replay preserves original target and receipt");
                    require(calls.get() == 1, "No replay executes inherited history");
                    save("original-receipt.json", CommandReceiptCodec.encodeAccepted(winner.receipt()).bytes());
                    save("result.json", InternalMaterialCodec.encode(Map.of("schema", "cfa.branch-local-fork-replay-consumer/1",
                            "passed", true, "oracle", "current-read-rechecked-before-existing-key-disclosure",
                            "providerEntries", "1", "originalReceiptPreserved", true), 65536).bytes());
                    System.out.println("PASS: current READ revocation blocks existing-key FORK receipt disclosure; original identity retained");
                }
            }
        }
    }
}
