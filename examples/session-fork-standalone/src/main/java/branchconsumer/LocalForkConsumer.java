package branchconsumer;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.*;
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

/** Independent application: all commands and observations cross real loopback HTTP. */
public final class LocalForkConsumer {
    static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor(
            "fork-consumer", "owner", CommandIntentInput.ActorKind.HUMAN);
    static final String OWNER = "sha256:" + "7".repeat(64);
    static final Set<SessionPrincipal.Permission> ALL = Set.copyOf(EnumSet.allOf(SessionPrincipal.Permission.class));
    static Path output;

    public static void main(String[] args) throws Exception {
        output = Path.of(args[0]); Files.createDirectories(output);
        var requests = new CopyOnWriteArrayList<ModelRequest>();
        var calls = new AtomicInteger();
        AgentModel model = new AgentModel() {
            public String id() { return "public-fork-oracle"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                requests.add(request);
                int n = calls.incrementAndGet();
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(
                        MessageId.of("answer-" + n), "answer " + n, List.of())));
            }
        };
        var permissions = new AtomicReference<>(ALL);
        var revokeAtBoundary = new AtomicReference<SessionPrincipal.Permission>();
        var truncateAfterCommit = new AtomicBoolean();
        var forkCalls = new AtomicInteger();
        try (var owner = HarnessAgent.builder(Agent.builder().id("public-fork-agent").instructions("Answer").model(model).build(), AgentHarness.builder().build())
                .forks(new EffectiveProfile.ForkLimits(3, 4096, 4096, 4_194_304))
                .build()) {
            var endpoint = new LocalSessionEndpoint(owner, "tenant", "app");
            SessionEndpoint transportOracle = (principal, request, current) -> {
                boolean fork = request.operation() == SessionEndpoint.Operation.FORK_SESSION;
                if (fork) {
                    forkCalls.incrementAndGet();
                    var revoked = revokeAtBoundary.getAndSet(null);
                    if (revoked != null) {
                        var reduced = EnumSet.allOf(SessionPrincipal.Permission.class); reduced.remove(revoked);
                        permissions.set(Set.copyOf(reduced));
                    }
                }
                var reply = endpoint.handle(principal, request, current);
                if (fork) {
                    saveUnchecked(request.key().orElseThrow() + "-authority.json", reply.body());
                    if (truncateAfterCommit.compareAndSet(true, false)) {
                        require(reply.status() == 202, "Fault injection must follow real admission");
                        return new SessionEndpoint.Response(202, "{".getBytes(StandardCharsets.UTF_8));
                    }
                }
                return reply;
            };
            try (var server = new SessionHttpServer(transportOracle,
                    token -> token.equals("consumer-credential")
                            ? Optional.of(new SessionPrincipal("tenant", "app", ACTOR, OWNER, permissions.get()))
                            : Optional.empty(), new InetSocketAddress("127.0.0.1", 0), 8, 32);
                 var client = AgentClient.open(ClientOptions.of(server.uri(), () -> "consumer-credential",
                         ACTOR.issuerId(), ACTOR.subjectId(), ClientOptions.ActorKind.HUMAN,
                         Duration.ofSeconds(8), 4_194_304, 1_048_576))) {
                var parent = ParentScopeRef.of(await(client.creationScope()).scope());
                var sourceRef = accepted(await(client.createSession(parent, CreateSessionRequest.defaults(),
                        CommandKey.of("source")))).result().sessionRef();
                try (var source = client.session(sourceRef)) {
                    var firstTurn = finish(source, "A", "a");
                    long cut = await(source.snapshot()).historyHead();
                    finish(source, "B", "b");
                    var request = new ForkSessionRequest(sourceRef, new ForkSessionRequest.Prefix(cut), CreateSessionRequest.defaults());
                    long parentBefore = await(client.creationScope()).readCut().revision();
                    var pool = Executors.newFixedThreadPool(8);
                    CommandReply.Accepted<CommandReceipt.SessionForked> winner;
                    try {
                        var start = new CountDownLatch(1);
                        var futures = new ArrayList<Future<CommandReply<CommandReceipt.SessionForked>>>();
                        for (int i = 0; i < 8; i++) futures.add(pool.submit(() -> {
                            start.await(); return await(client.forkSession(parent, request, CommandKey.of("fork-eight")));
                        }));
                        start.countDown();
                        winner = accepted(futures.get(0).get(10, TimeUnit.SECONDS));
                        for (var future : futures) require(winner.receipt().equals(accepted(future.get(10, TimeUnit.SECONDS)).receipt()),
                                "Eight same-key callers must observe one receipt/target");
                    } finally { pool.shutdownNow(); }
                    require(await(client.creationScope()).readCut().revision() == parentBefore + 1,
                            "Exactly one parent command admitted for eight callers");
                    require(calls.get() == 2, "Fork may not execute copied history");
                    var result = winner.result();
                    require(result.targetInitialHistoryHead() == cut, "Local initial history coordinate must be actual cut");
                    require(result.source().viewRef().equals(ForkCodec.sourceView(result.source()).digest()), "Public source-view integrity");
                    save("fork-eight-receipt.json", CommandReceiptCodec.encodeAccepted(winner.receipt()).bytes());
                    finish(source, "C", "c");
                    require(winner.receipt().equals(accepted(await(client.forkSession(parent, request,
                            CommandKey.of("fork-eight")))).receipt()), "Replay after source append must return original winner");
                    require(winner.receipt().equals(await(client.creationCommand(winner.lookupRef())).commandView().orElseThrow().receipt()),
                            "Original parent key must locate FORK receipt");
                    var changed = new ForkSessionRequest(sourceRef, new ForkSessionRequest.Prefix(await(source.snapshot()).historyHead()),
                            CreateSessionRequest.defaults());
                    var conflict = await(client.forkSession(parent, changed, CommandKey.of("fork-eight")));
                    require(conflict instanceof CommandReply.Rejected<?> rejected
                            && rejected.error().admissionKnowledge() == io.github.ohyusu.longo.api.error.ErrorInfo.AdmissionKnowledge.KEY_OCCUPIED_BY_OTHER_INTENT,
                            "Same key with another selection must preserve original and report conflict");
                    try (var target = client.session(result.sessionRef())) {
                        require(await(target.snapshot()).historyHead() == cut, "Source append cannot change target prefix");
                        require(await(target.snapshot()).collections().turns().count() == 0, "Fork may not copy execution obligations");
                        finish(target, "target-next", "target-next");
                        var actual = userTexts(requests.get(3));
                        require(actual.contains("A") && actual.contains("target-next") && !actual.contains("B") && !actual.contains("C"),
                                "Next provider must see the selected old prefix only");
                        save("target-provider-users.json", InternalMaterialCodec.encode(Map.of("users", actual), 65536).bytes());
                    }
                    require(await(source.snapshot()).historyHead() == cut + 4, "Target execution must not alter source history");

                    for (var permission : List.of(SessionPrincipal.Permission.CREATE_SESSION, SessionPrincipal.Permission.READ)) {
                        String key = "denied-" + permission.name().toLowerCase(Locale.ROOT);
                        int entriesBefore = calls.get(); long before = await(client.creationScope()).readCut().revision();
                        revokeAtBoundary.set(permission);
                        var denied = await(client.forkSession(parent, request, CommandKey.of(key)));
                        permissions.set(ALL);
                        require(!(denied instanceof CommandReply.Accepted<?>), "Current secondary permission must block admission: " + permission);
                        require(Files.readString(output.resolve(key + "-authority.json")).contains("FORBIDDEN"), "Authority must report current permission denial");
                        require(await(client.creationCommand(CommandLookupRef.of(parent.value(), CommandKey.of(key)))).commandView().isEmpty(),
                                "Denied admission must leave original key absent");
                        require(await(client.creationScope()).readCut().revision() == before && calls.get() == entriesBefore,
                                "Denied admission cannot publish target/receipt or call provider");
                    }

                    long beforeLost = await(client.creationScope()).readCut().revision(); int sendsBefore = forkCalls.get();
                    truncateAfterCommit.set(true);
                    var lost = await(client.forkSession(parent, request, CommandKey.of("post-commit-truncated")));
                    require(lost instanceof CommandReply.AcceptanceUnconfirmed<?>, "Malformed post-commit response must retain uncertainty");
                    require(forkCalls.get() == sendsBefore + 1, "Client must not automatically resend an uncertain command");
                    var recovered = await(client.creationCommand(lost.lookupRef())).commandView().orElseThrow().receipt();
                    require(recovered.kind() == CommandReceipt.Kind.FORK_SESSION, "Original lookup must recover original FORK");
                    require(await(client.creationScope()).readCut().revision() == beforeLost + 1, "Recovery creates no second receipt");
                    save("post-commit-recovered.json", CommandReceiptCodec.encodeAccepted(recovered).bytes());
                    require(recovered.equals(accepted(await(client.forkSession(parent, request,
                            CommandKey.of("post-commit-truncated")))).receipt()), "Explicit same-key retry returns recovered identity");

                    var now = await(source.snapshot());
                    var nonTail = new ForkSessionRequest(sourceRef, new ForkSessionRequest.ReplaceTurn(firstTurn,
                            now.historyHead(), now.readCut().revision()), CreateSessionRequest.defaults());
                    var rejected = await(client.forkSession(parent, nonTail, CommandKey.of("non-tail")));
                    require(rejected instanceof CommandReply.Rejected<?> r && r.error().code().equals("PRECONDITION_FAILED"),
                            "Non-tail replacement must be explicitly rejected");
                    require(await(client.creationCommand(CommandLookupRef.of(parent.value(), CommandKey.of("non-tail")))).commandView().isEmpty(),
                            "Non-tail rejection leaves key absent");
                }
                save("result.json", InternalMaterialCodec.encode(Map.of(
                        "schema", "cfa.branch-local-http-consumer/1", "passed", true,
                        "sameKeyConcurrentCallers", "8", "providerEntries", Integer.toString(calls.get()), "forkHttpEntries", Integer.toString(forkCalls.get()),
                        "oracles", List.of("one-parent-receipt", "source-append-isolation", "no-copied-work", "next-provider-prefix",
                                "same-key-intent-conflict", "current-create-permission", "current-read-permission",
                                "post-commit-truncation-recovery", "no-automatic-retry", "non-tail-key-absent")), 65536).bytes());
                System.out.println("PASS: real AgentClient -> SessionHttpServer -> LocalSessionEndpoint; 10 oracles, 8 same-key callers");
            }
        }
    }
    static TurnRef finish(SessionHandle session, String text, String key) throws Exception {
        var turn = accepted(await(session.submit(SubmitRequest.text(text), CommandKey.of(key)))).result().turnRef();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        do {
            var view = await(session.turn(turn)).turn();
            if (view.progress().state() == TurnView.Progress.State.TERMINAL) {
                require(view.progress().termination().orElseThrow().reason() == TurnView.Termination.Reason.COMPLETED, "Turn must complete");
                return turn;
            }
            Thread.sleep(5);
        } while (System.nanoTime() < end);
        throw new AssertionError("Turn failed to settle");
    }
    static List<String> userTexts(ModelRequest request) { return request.messages().stream()
            .filter(m -> m.role() == MessageRole.USER).map(AgentMessage::requireTextOnly).toList(); }
    static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(CommandReply<R> reply) {
        if (reply instanceof CommandReply.Accepted<R> value) return value;
        throw new AssertionError("Expected verified acceptance, got " + reply.getClass().getName());
    }
    static <T> T await(CompletionStage<T> future) throws Exception { return future.toCompletableFuture().get(10, TimeUnit.SECONDS); }
    static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    static void save(String name, byte[] value) throws Exception { Files.write(output.resolve(name), value); }
    static void saveUnchecked(String name, byte[] value) { try { save(name, value); } catch (Exception e) { throw new IllegalStateException(e); } }
}
