package example.local;

import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.http.SessionPrincipal;
import io.github.ohyusu.longo.http.SessionHttpServer;
import java.util.concurrent.atomic.AtomicReference;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** The same public SessionHandle pause trace over Direct and actual loopback HTTP. */
public final class PauseMain {
    private PauseMain() {}

    public static void main(String[] args) throws Exception {
        require(args.length == 1 && Set.of("direct", "http").contains(args[0]), "Expected direct or http");
        if (args[0].equals("direct")) {
            for (String forbidden : List.of("io.github.ohyusu.longo.http.SessionHttpServer",
                    "io.github.ohyusu.longo.client.AgentClient", "org.postgresql.Driver")) {
                try {
                    Class.forName(forbidden, false, PauseMain.class.getClassLoader());
                    throw new IllegalStateException("Forbidden direct runtime dependency");
                } catch (ClassNotFoundException expected) { /* Exact direct runtime excludes these modules. */ }
            }
        }
        try (Host host = new Host()) {
            Map<String,Object> result = args[0].equals("direct")
                    ? run(host.owner.sessionAccess(), host, (h, t, c) -> {}) : HttpDriver.run(host);
            result = new TreeMap<>(result);
            result.put("driver", args[0].toUpperCase(Locale.ROOT));
            System.out.println(new String(InternalMaterialCodec.encode(result, 262144).bytes(), StandardCharsets.UTF_8));
        }
    }

    private static Map<String,Object> run(SessionAccess access, Host host, AuthorityProbe probe) throws Exception {
        var parent = await(access.creationScope());
        require(parent.supportedProfiles().stream().anyMatch(p -> p.capabilities().contains(EffectiveProfile.Capability.TURN_PAUSE)), "Turn pause was not offered");
        var creation = accepted(await(access.createSession(ParentScopeRef.of(parent.scope()),
                CreateSessionRequest.defaults(), CommandKey.of("pause-create"))));
        require(creation.receipt().effectiveProfile().value().supports(EffectiveProfile.Capability.TURN_PAUSE),
                "Created Session did not retain its Turn pause declaration");
        ExecutorService callers = Executors.newFixedThreadPool(8);
        try (SessionHandle session = access.session(creation.result().sessionRef())) {
            var submitted = accepted(await(session.submit(SubmitRequest.text("Use the held read"), CommandKey.of("work"))));
            TurnRef turn = submitted.result().turnRef();
            require(host.entered.await(10, TimeUnit.SECONDS), "Real Tool was not entered");
            var request = new PauseTurnRequest("consumer-owned exact cause");
            List<CompletableFuture<CommandReply<CommandReceipt.PauseCauseTargeted>>> concurrent = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                concurrent.add(CompletableFuture.supplyAsync(() -> session.pauseTurn(turn, request,
                        CommandKey.of("pause-one")).toCompletableFuture().join(), callers));
            }
            var original = accepted(concurrent.get(0).get(15, TimeUnit.SECONDS));
            byte[] originalBytes = CommandReceiptCodec.encode(original.receipt()).bytes();
            for (var response : concurrent) same(originalBytes, accepted(response.get(15, TimeUnit.SECONDS)).receipt());
            var first = original.result().causeRef();
            var second = accepted(await(session.pauseTurn(turn, request, CommandKey.of("pause-two")))).result().causeRef();
            TurnPauseResponse requested = await(session.pauseState(turn));
            require(requested.gate() == TurnPauseResponse.Gate.PAUSE_REQUESTED && requested.activeCauses().size() == 2,
                    "Two original causes did not gate admitted Tool work");
            var released = accepted(await(session.resumeTurn(turn, new ResumeTurnRequest(first), CommandKey.of("release-one"))));
            probe.verify(session, turn, first);
            rejected(await(session.resumeTurn(turn, new ResumeTurnRequest(first), CommandKey.of("another-release"))), "ALREADY_RELEASED");
            same(CommandReceiptCodec.encode(released.receipt()).bytes(), accepted(await(session.resumeTurn(turn,
                    new ResumeTurnRequest(first), CommandKey.of("release-one")))).receipt());
            host.held.complete(ToolResult.success("original held read"));
            TurnPauseResponse paused = until(session, turn, value -> value.gate() == TurnPauseResponse.Gate.PAUSED);
            require(paused.activeCauses().equals(List.of(second)), "Release removed another cause");
            require(host.models.get() == 1 && host.tools.get() == 1, "Pause permitted a new provider invocation");
            try (SessionHandle observer = access.session(session.ref())) {
                require(await(observer.pauseState(turn)).activeCauses().equals(List.of(second)), "Observer saw different original causes");
            }
            require(await(session.pauseState(turn)).activeCauses().equals(List.of(second)), "Detach released a cause");
            accepted(await(session.closeNewWork(CommandKey.of("close"))));
            accepted(await(session.resumeTurn(turn, new ResumeTurnRequest(second), CommandKey.of("release-two"))));
            until(session, turn, value -> value.gate() == TurnPauseResponse.Gate.TERMINAL);
            require(host.models.get() == 2 && host.tools.get() == 1, "Release repeated or omitted original work");
            var view = await(session.command(CommandKey.of("pause-one"))).commandView().orElseThrow();
            same(originalBytes, view.receipt());
            require(view.control().orElseThrow().application().state() == ControlObservation.Application.State.APPLIED,
                    "Current terminal state replaced the original application fact");
            require(await(session.pauseTurn(turn, request, CommandKey.of("late-pause"))) instanceof CommandReply.Rejected<?>,
                    "New pause revived a terminal Turn");
            return Map.of("passed", true, "capabilities", creation.receipt().effectiveProfile().value().capabilities().stream().map(Enum::name).toList(), "sameKeyRequests", "8", "causes", "2",
                    "providerCalls", "2", "toolCalls", "1", "originalReceiptsPreserved", true,
                    "settlementWhilePaused", true, "detachPreservesCause", true, "closeAllowsOriginalRelease", true);
        } finally {
            host.held.complete(ToolResult.success("cleanup"));
            callers.shutdownNow();
            require(callers.awaitTermination(5, TimeUnit.SECONDS), "Consumer callers did not exit");
        }
    }

    private static final class Host implements AutoCloseable {
        final AtomicInteger models = new AtomicInteger(), tools = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1);
        final CompletableFuture<ToolResult> held = new CompletableFuture<>();
        final HarnessAgent owner;
        Host() {
            AgentModel model = new AgentModel() {
                @Override public String id() { return "public-pause-provider"; }
                @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
                @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                        Consumer<ModelStreamEvent> sink) {
                    int count = models.incrementAndGet();
                    require(count <= 2, "Unexpected additional provider invocation");
                    return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(
                            MessageId.of("pause-answer-" + count), count == 1 ? "" : "done", count == 1
                                    ? List.of(new ToolCall(ToolCallId.of("original-call"), "lookup", "{}")) : List.of())));
                }
            };
            Tool tool = new Tool(ToolSpec.builder("lookup").description("Consumer-owned held read")
                    .inputSchema("{\"type\":\"object\",\"additionalProperties\":false}").build(),
                    EffectKind.READ_ONLY, Duration.ofSeconds(30), (invocation, context) -> {
                        require(tools.incrementAndGet() == 1, "Original Tool repeated");
                        entered.countDown();return held;
                    });
            owner = HarnessAgent.builder(Agent.builder().id("public-pause").instructions("Use lookup before answering")
                    .model(model).tool(tool).build(), AgentHarness.builder().build())
                .maxSessionUpdates(2)
                .maxSessionPauseCauses(2)
                .build();
        }
        @Override public void close() { held.complete(ToolResult.success("cleanup"));owner.close(); }
    }

    @FunctionalInterface private interface AuthorityProbe {
        void verify(SessionHandle handle, TurnRef turn, PauseCauseRef cause) throws Exception;
    }

    // This class is loaded only by HTTP mode; Direct uses no transport JARs.
    private static final class HttpDriver {
        static Map<String,Object> run(Host host) throws Exception {
            String token = UUID.randomUUID().toString();
            var actor = new CommandIntentInput.IntentActor("pause-consumer", "owner",
                    CommandIntentInput.ActorKind.SERVICE);
            var all = Set.copyOf(EnumSet.allOf(SessionPrincipal.Permission.class));
            var permissions = new AtomicReference<>(all);
            try (var server = SessionHttpServer.localV1(host.owner,
                    supplied -> supplied.equals(token) ? Optional.of(new SessionPrincipal(
                            "pause-tenant", "pause-app", actor, "sha256:" + "a".repeat(64), permissions.get())) : Optional.empty(),
                    "pause-tenant", "pause-app", 0, 4, 32);
                    var client = AgentClient.open(
                            ClientOptions.of(server.uri(), () -> token, actor.issuerId(), actor.subjectId(),
                                    ClientOptions.ActorKind.SERVICE, Duration.ofSeconds(15), 4194304, 1048576))) {
                var result = new TreeMap<String,Object>(PauseMain.run(client, host, (h, t, c) -> {
                    permissions.set(Set.of(SessionPrincipal.Permission.READ));
                    try {
                        var denied = await(h.resumeTurn(t, new ResumeTurnRequest(c), CommandKey.of("release-one")));
                        require(denied instanceof CommandReply.AcceptanceUnconfirmed<?> declaration
                                && declaration.errorDeclaration().orElseThrow().code().equals("FORBIDDEN"),
                                "Current authorization did not guard old-key disclosure");
                    } finally { permissions.set(all); }
                }));
                result.put("httpCurrentAuthorityChecked", true);return result;
            }
        }
    }

    private static void same(byte[] bytes, CommandReceipt receipt) {
        require(Arrays.equals(bytes, CommandReceiptCodec.encode(receipt).bytes()), "Original receipt bytes changed");
    }
    private static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(CommandReply<R> reply) {
        require(reply instanceof CommandReply.Accepted<?>, "Expected original accepted receipt");
        return (CommandReply.Accepted<R>) reply;
    }
    private static void rejected(CommandReply<?> reply, String code) {
        require(reply instanceof CommandReply.Rejected<?> value && value.error().code().equals(code), "Wrong definite rejection");
    }
    private static <T> T await(CompletionStage<T> stage) throws Exception { return stage.toCompletableFuture().get(15, TimeUnit.SECONDS); }
    private static TurnPauseResponse until(SessionHandle h, TurnRef t, Predicate<TurnPauseResponse> predicate) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        do { var value = await(h.pauseState(t));if (predicate.test(value)) return value;Thread.sleep(5); }
        while (System.nanoTime() < deadline);
        throw new IllegalStateException("Original pause source did not settle");
    }
    private static void require(boolean value, String message) { if (!value) throw new IllegalStateException(message); }
}
