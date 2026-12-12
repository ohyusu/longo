package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.*;
import io.github.ohyusu.longo.api.message.*;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.ControlResult;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class LocalTurnPauseTest {
    private static final AtomicInteger IDS = new AtomicInteger();
    private static final PauseTurnRequest PAUSE = new PauseTurnRequest("retain exact cause");

    @Test
    void sealingCannotStrandPausedQueueOrConsumeTheRejectedKey() throws Exception {
        var entered = new CountDownLatch(1);
        var active = new CompletableFuture<ModelResponse>();
        var providers = new AtomicInteger();
        try (AgentSession s = session(model((r, c) -> {
            if (providers.incrementAndGet() == 1) {
                entered.countDown();
                return active;
            }
            return CompletableFuture.completedFuture(answer());
        }), null, 3)) {
            var first = s.submit("first", "first");
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var queued = s.submit("paused", "queued");
            var later = s.submit("later", "later");
            var turn = turn(s, queued);
            var pause = s.pauseTurn(turn, PAUSE, "pause", s.actor, () -> {});
            s.boundary(false, "close", () -> {});
            assertThatThrownBy(() -> s.boundary(true, "seal", () -> {}))
                    .isInstanceOfSatisfying(SessionCommandRejectedException.class,
                            e -> assertThat(e.code()).isEqualTo("PRECONDITION_FAILED"));
            s.resumeTurn(turn, new ResumeTurnRequest(cause(pause)), "resume", s.actor, () -> {});
            s.boundary(true, "seal", () -> {});
            active.complete(answer());
            for (var receipt : List.of(first, queued, later)) {
                assertThat(await(s.completion(receipt.targetTurn().orElseThrow().turnId())).status())
                        .isEqualTo(TurnStatus.SUCCEEDED);
            }
            assertThat(providers).hasValue(3);
        } finally {
            active.complete(answer());
        }
    }

    @Test
    void originalDeadlineIncludesTheBorrowedExecutorQueue() throws Exception {
        for (int delay : List.of(0, 30, 31)) {
            var now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
            Clock clock = new Clock() {
                public Instant instant() { return now.get(); }
                public ZoneId getZone() { return ZoneOffset.UTC; }
                public Clock withZone(ZoneId zone) { return this; }
            };
            var tasks = new ArrayBlockingQueue<Runnable>(1);
            var providers = new AtomicInteger();
            var agent = Agent.builder().id("deadline").instructions("reply").model(model((r, c) -> {
                providers.incrementAndGet();
                return CompletableFuture.completedFuture(answer());
            })).build();
            var options = AgentRunnerOptions.builder().clock(clock).executor(tasks::add).build();
            try (var session = new AgentSession(agent, AgentHarness.builder().clock(clock).build(), options, 3)) {
                var input = SubmitRequest.of(List.of(MessageContent.text("ask")), Optional.empty(), Optional.empty(),
                        OptionalLong.empty(), Optional.of(clock.instant().plusSeconds(30)));
                var receipt = session.submit(input, "work", session.actor, () -> {});
                var task = tasks.poll(5, TimeUnit.SECONDS);
                assertThat(task).isNotNull();
                now.updateAndGet(t -> t.plusSeconds(delay));
                task.run();
                var outcome = await(session.completion(receipt.targetTurn().orElseThrow().turnId()));
                assertThat(providers).hasValue(delay == 0 ? 1 : 0);
                assertThat(outcome.status()).isEqualTo(delay == 0 ? TurnStatus.SUCCEEDED : TurnStatus.FAILED);
            }
        }
    }

    @Test
    void unrepresentableRequestMetadataDoesNotConsumeInputOrReceipt() throws Exception {
        var large = new HashMap<String, String>();
        for (int n = 0; n < 16; n++) large.put("key" + n, "x".repeat(4096));
        try (var s = session(model((r, c) -> CompletableFuture.completedFuture(answer())), null, 2)) {
            for (var metadata : List.of(Map.of(" ", "value"), Map.of("x", "1", " x", "2"), large)) {
                var request = SubmitRequest.of(List.of(MessageContent.text("ask")), Optional.of(metadata),
                        Optional.empty(), OptionalLong.empty(), Optional.empty());
                assertThatThrownBy(() -> s.submit(request, "same", s.actor, () -> {}))
                        .isInstanceOfSatisfying(SessionCommandRejectedException.class,
                                e -> assertThat(e.code()).isEqualTo("PRECONDITION_FAILED"));
            }
            assertThat(s.snapshot().turns()).isEmpty();
            var accepted = s.submit("ok", "same");
            assertThat(await(s.completion(accepted.targetTurn().orElseThrow().turnId())).status())
                    .isEqualTo(TurnStatus.SUCCEEDED);
        }
    }

    @Test
    void activeProviderSettlesThenTwoCausesBlockTheActualToolAndEachOriginalReceiptRemainsStable() throws Exception {
        AtomicInteger providers = new AtomicInteger(), tools = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CompletableFuture<ModelResponse> first = new CompletableFuture<>();
        AgentModel model = model((request, context) -> {
            int n = providers.incrementAndGet(); if (n == 1) { entered.countDown(); return first; }
            return CompletableFuture.completedFuture(answer());
        });
        try (AgentSession s = session(model, tool((invocation, context) -> {
                tools.incrementAndGet(); return CompletableFuture.completedFuture(ToolResult.success("original result"));
            }), 2)) {
            var work = s.submit("work", "work"); TurnRef turn = turn(s, work);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var one = s.pauseTurn(turn, PAUSE, "pause-1", s.actor, () -> {});
            var two = s.pauseTurn(turn, PAUSE, "pause-2", s.actor, () -> {});
            assertThat(state(s, turn).gate()).isEqualTo(TurnPauseResponse.Gate.PAUSE_REQUESTED);
            byte[] original = CommandReceiptCodec.encode(one).bytes();
            first.complete(proposal("one"));
            var paused = until(s, turn, value -> value.gate() == TurnPauseResponse.Gate.PAUSED);
            assertThat(paused.activeCauses()).hasSize(2);
            assertThat(tools).hasValue(0);
            assertThat(s.pauseTurn(turn, PAUSE, "pause-1", s.actor, () -> {})).isSameAs(one);
            assertThatThrownBy(() -> s.pauseTurn(turn, PAUSE, "pause-full", s.actor, () -> {}))
                .isInstanceOfSatisfying(SessionCommandRejectedException.class, e -> assertThat(e.code()).isEqualTo("COMMAND_CAPACITY"));
            var released = s.resumeTurn(turn, new ResumeTurnRequest(cause(one)), "resume-1", s.actor, () -> {});
            assertThat(state(s, turn).gate()).isEqualTo(TurnPauseResponse.Gate.PAUSED);
            assertThat(tools).hasValue(0);
            assertThatThrownBy(() -> s.resumeTurn(turn, new ResumeTurnRequest(cause(one)), "resume-again", s.actor, () -> {}))
                .isInstanceOfSatisfying(SessionCommandRejectedException.class, e -> assertThat(e.code()).isEqualTo("ALREADY_RELEASED"));
            assertThat(s.resumeTurn(turn, new ResumeTurnRequest(cause(one)), "resume-1", s.actor, () -> {})).isSameAs(released);
            s.resumeTurn(turn, new ResumeTurnRequest(cause(two)), "resume-2", s.actor, () -> {});
            assertThat(await(s.completion(work.targetTurn().orElseThrow().turnId())).status()).isEqualTo(TurnStatus.SUCCEEDED);
            assertThat(tools).hasValue(1); assertThat(providers).hasValue(2);
            assertThat(CommandReceiptCodec.encode(s.pauseTurn(turn, PAUSE, "pause-1", s.actor, () -> {})).bytes()).isEqualTo(original);
            assertThat(state(s, turn).gate()).isEqualTo(TurnPauseResponse.Gate.TERMINAL);
            assertThatThrownBy(() -> s.resumeTurn(turn, new ResumeTurnRequest(cause(two)), "late-new", s.actor, () -> {}))
                .isInstanceOfSatisfying(SessionCommandRejectedException.class, e -> assertThat(e.code()).isEqualTo("TARGET_TERMINAL"));
            synchronized (s.lock) {
                var view = s.views.command("pause-1").commandView().orElseThrow();
                assertThat(view.control().orElseThrow().application().state()).isEqualTo(ControlObservation.Application.State.APPLIED);
                assertThat(view.control().orElseThrow().application().basis()).contains(ControlObservation.Application.Basis.SESSION_ATOMIC);
            }
        } finally { first.complete(answer()); }
    }

    @Test
    void queuedPauseKeepsOriginalFifoAndCancellationConsumesNoRunOrProvider() throws Exception {
        CountDownLatch entered = new CountDownLatch(1); CompletableFuture<ModelResponse> active = new CompletableFuture<>();
        AtomicInteger providers = new AtomicInteger();
        try (AgentSession s = session(model((r,c) -> { int n = providers.incrementAndGet();
                if (n == 1) { entered.countDown(); return active; } return CompletableFuture.completedFuture(answer()); }), null, 2)) {
            var first = s.submit("first", "first"); assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var queued = s.submit("paused", "queued"); var later = s.submit("later", "later");
            var turn = turn(s, queued); s.pauseTurn(turn, PAUSE, "pause", s.actor, () -> {});
            active.complete(answer()); assertThat(await(s.completion(first.targetTurn().orElseThrow().turnId())).status()).isEqualTo(TurnStatus.SUCCEEDED);
            assertThat(state(s, turn).source().kind()).isEqualTo(TurnPauseResponse.Source.Kind.SESSION_AUTHORITY);
            assertThat(state(s, turn).gate()).isEqualTo(TurnPauseResponse.Gate.PAUSED);
            synchronized (s.lock) { assertThat(s.turns.get(queued.targetTurn().orElseThrow().turnId()).executionId).isNull(); assertThat(s.turns.get(later.targetTurn().orElseThrow().turnId()).status).isEqualTo(TurnStatus.QUEUED); }
            assertThat(providers).hasValue(1);
            s.cancel(queued.targetTurn().orElseThrow().turnId(), "cancel");
            assertThat(await(s.completion(queued.targetTurn().orElseThrow().turnId())).status()).isEqualTo(TurnStatus.CANCELLED);
            assertThat(await(s.completion(later.targetTurn().orElseThrow().turnId())).status()).isEqualTo(TurnStatus.SUCCEEDED);
            assertThat(providers).hasValue(2);
            synchronized (s.lock) { assertThat(s.turns.get(queued.targetTurn().orElseThrow().turnId()).executionId).isNull(); }
        } finally { active.complete(answer()); }
    }

    @Test
    void actualSequentialToolGroupsAreGatedAfterTheOriginalFirstResultSettles() throws Exception {
        CountDownLatch entered = new CountDownLatch(1); CompletableFuture<ToolResult> first = new CompletableFuture<>();
        AtomicInteger tools = new AtomicInteger(), providers = new AtomicInteger();
        AgentModel model = model((r,c) -> CompletableFuture.completedFuture(providers.incrementAndGet() == 1
            ? ModelResponse.completed(AgentMessage.assistant(id(), "", List.of(call("first"), call("second")))) : answer()));
        // WRITE semantics make two dispatch groups. The handler is an in-memory counter, not a target-write qualification.
        Tool write = new Tool(ToolSpec.builder("lookup").description("Sequential controlled operation").inputSchema("{\"type\":\"object\"}").build(),
            EffectKind.WRITE, Duration.ofSeconds(10), (i,c) -> { if (tools.incrementAndGet() == 1) { entered.countDown(); return first; }
                return CompletableFuture.completedFuture(ToolResult.success("second")); });
        try (AgentSession s = session(model, write, 1)) {
            var work = s.submit("two groups", "work"); var turn = turn(s,work); assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            var pause = s.pauseTurn(turn, PAUSE, "pause", s.actor, () -> {});
            assertThat(state(s,turn).gate()).isEqualTo(TurnPauseResponse.Gate.PAUSE_REQUESTED);
            first.complete(ToolResult.success("first"));
            until(s,turn,v -> v.gate()==TurnPauseResponse.Gate.PAUSED);
            assertThat(tools).hasValue(1);
            s.resumeTurn(turn,new ResumeTurnRequest(cause(pause)),"resume",s.actor,()->{});
            assertThat(await(s.completion(work.targetTurn().orElseThrow().turnId())).status()).isEqualTo(TurnStatus.SUCCEEDED);
            assertThat(tools).hasValue(2); assertThat(providers).hasValue(2);
        } finally { first.complete(ToolResult.success("cleanup")); }
    }

    @Test
    void stoppingCannotBeClearedByResumeAndInFlightSourceHasItsOwnStateIdentity() throws Exception {
        CompletableFuture<Void> releaseCancellation = new CompletableFuture<>();
        CountDownLatch entered = new CountDownLatch(1);
        CompletableFuture<ModelResponse> held = new CompletableFuture<>();
        AgentModel model = model((request, context) -> {
            var occurrence = context.occurrence();
            var attempt = occurrence.beginAttempt();
            entered.countDown();
            return held.thenApply(response -> {
                occurrence.settleKnown(attempt, false);
                return response;
            });
        });
        var definition = agent(model, null);
        try (AgentSession s = new AgentSession(definition, AgentHarness.builder().build(),
                AgentRunnerOptions.defaults(), 8, new AgentSession.ControlHooks() {
                    @Override
                    public CompletionStage<ControlResult> apply(AgentRunHandle handle, String reason) {
                        return releaseCancellation.thenCompose(ignored -> handle.cancel(reason));
                    }
                })) {
            bind(s, 1);
            var work = s.submit("held", "work");
            var turn = turn(s, work);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var pause = s.pauseTurn(turn, PAUSE, "pause", s.actor, () -> {});
            var before = state(s, turn);
            assertThat(before.gate()).isEqualTo(TurnPauseResponse.Gate.PAUSE_REQUESTED);
            assertThat(held.complete(answer())).isTrue();
            var settled = until(s, turn, value -> value.gate() == TurnPauseResponse.Gate.PAUSED);
            assertThat(settled.readCut().samePrefix(before.readCut())).isTrue();
            assertThat(settled.source().causeRevision()).isEqualTo(before.source().causeRevision());
            assertThat(settled.source().stateRef()).isNotEqualTo(before.source().stateRef());

            s.cancel(turn.turnId(), "cancel");
            assertThat(state(s, turn).gate()).isEqualTo(TurnPauseResponse.Gate.STOPPING);
            s.resumeTurn(turn, new ResumeTurnRequest(cause(pause)), "resume", s.actor, () -> {});
            assertThat(state(s, turn).gate()).isEqualTo(TurnPauseResponse.Gate.STOPPING);
            releaseCancellation.complete(null);
            assertThat(await(s.completion(turn.turnId())).status()).isEqualTo(TurnStatus.CANCELLED);
        } finally {
            held.complete(answer());
            releaseCancellation.complete(null);
        }
    }

    @Test
    void currentActorPermissionAndOriginalKeyPrecedeNewQuotaAndSealChecks() throws Exception {
        CountDownLatch entered=new CountDownLatch(1);CompletableFuture<ModelResponse> held=new CompletableFuture<>();
        try(AgentSession s=session(model((r,c)->{entered.countDown();return held;}),null,1)) {
            var work=s.submit("held","work");var turn=turn(s,work);assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            var pause=s.pauseTurn(turn,PAUSE,"pause",s.actor,()->{});
            var other=new CommandIntentInput.IntentActor(s.actor.issuerId(),"different",s.actor.kind());
            assertThatThrownBy(()->s.resumeTurn(turn,new ResumeTurnRequest(cause(pause)),"other",other,()->{}))
                .isInstanceOf(ReadFailure.class);
            assertThatThrownBy(()->s.pauseTurn(turn,PAUSE,"pause",s.actor,()->{throw new SecurityException("revoked");}))
                .isInstanceOf(SecurityException.class);
            assertThatThrownBy(()->s.submit("wrong-kind","pause")).isInstanceOf(SessionCommandConflictException.class);
            s.boundary(false,"close",()->{});
            var resume=s.resumeTurn(turn,new ResumeTurnRequest(cause(pause)),"resume",s.actor,()->{});
            s.boundary(true,"seal",()->{});
            assertThat(s.pauseTurn(turn,PAUSE,"pause",s.actor,()->{})).isSameAs(pause);
            assertThat(s.resumeTurn(turn,new ResumeTurnRequest(cause(pause)),"resume",s.actor,()->{})).isSameAs(resume);
            assertThatThrownBy(()->s.pauseTurn(turn,PAUSE,"new",s.actor,()->{}))
                .isInstanceOfSatisfying(SessionCommandRejectedException.class,e->assertThat(e.code()).isEqualTo("SESSION_SEALED"));
            held.complete(answer());await(s.completion(work.targetTurn().orElseThrow().turnId()));
        } finally {held.complete(answer());}
    }

    @Test
    void queuedExplicitDeadlineExpiresWhilePausedAndOldProfilesDoNotGainControls() throws Exception {
        CountDownLatch entered=new CountDownLatch(1);CompletableFuture<ModelResponse> held=new CompletableFuture<>();AtomicInteger providers=new AtomicInteger();
        AgentModel model=model((r,c)->{if(providers.incrementAndGet()==1){entered.countDown();return held;}return CompletableFuture.completedFuture(answer());});
        try(AgentSession s=session(model,null,1)) {
            var first=s.submit("held","first");assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            var request=SubmitRequest.of(List.of(MessageContent.text("expire")),Optional.empty(),Optional.empty(),OptionalLong.empty(),Optional.of(Instant.now().plusMillis(150).truncatedTo(ChronoUnit.MICROS)));
            var original=s.submit(request,"queued",s.actor,()->{});var turn=((CommandReceipt.TurnAccepted)original.result()).turnRef();
            s.pauseTurn(turn,PAUSE,"pause",s.actor,()->{});held.complete(answer());await(s.completion(first.targetTurn().orElseThrow().turnId()));
            assertThat(await(s.completion(turn.turnId())).failureCode()).contains("session.deadline-before-start");
            assertThat(providers).hasValue(1); synchronized(s.lock){assertThat(s.turns.get(turn.turnId()).executionId).isNull();}
        } finally {held.complete(answer());}
        try(AgentSession v1=new AgentSession(agent(model,null),AgentHarness.builder().build(),AgentRunnerOptions.defaults(),2)) {
            assertThatThrownBy(()->v1.pauseTurn(TurnRef.of(v1.publicRef,"never"),PAUSE,"key",v1.actor,()->{}))
                .isInstanceOfSatisfying(SessionCommandRejectedException.class,e->assertThat(e.code()).isEqualTo("REQUIRED_GUARANTEE_UNSUPPORTED"));
            assertThat(v1.commands).isEmpty();
        }
    }

    @Test
    void startupPermitWinningBeforeBoundIsRequestedUntilTheOriginalRunReachesItsGate() throws Exception {
        AtomicReference<Runnable> worker = new AtomicReference<>(); CountDownLatch claimed = new CountDownLatch(1);
        AtomicInteger providers = new AtomicInteger();
        var options = AgentRunnerOptions.builder().executor(task -> { if (!worker.compareAndSet(null,task)) throw new AssertionError("Unexpected second run"); claimed.countDown(); }).build();
        Thread actual = null;
        try (AgentSession s = new AgentSession(agent(model((r,c) -> { providers.incrementAndGet(); return CompletableFuture.completedFuture(answer()); }), null),
                AgentHarness.builder().build(),options,8)) {
            bind(s,1);var work=s.submit("startup","work");var turn=turn(s,work);assertThat(claimed.await(5,TimeUnit.SECONDS)).isTrue();
            var pause=s.pauseTurn(turn,PAUSE,"pause",s.actor,()->{});
            var waiting=state(s,turn);assertThat(waiting.gate()).isEqualTo(TurnPauseResponse.Gate.PAUSE_REQUESTED);
            assertThat(waiting.source().executionRef()).isEmpty();assertThat(providers).hasValue(0);
            actual=new Thread(worker.get(),"actual-original-run");actual.start();
            var paused=until(s,turn,v->v.gate()==TurnPauseResponse.Gate.PAUSED&&v.source().kind()==TurnPauseResponse.Source.Kind.LOCAL_RUN);
            assertThat(paused.source().executionRef()).isPresent();assertThat(providers).hasValue(0);
            s.resumeTurn(turn,new ResumeTurnRequest(cause(pause)),"resume",s.actor,()->{});
            assertThat(await(s.completion(work.targetTurn().orElseThrow().turnId())).status()).isEqualTo(TurnStatus.SUCCEEDED);assertThat(providers).hasValue(1);
        } finally { if(actual!=null){actual.join(5000);assertThat(actual.isAlive()).isFalse();} }
    }

    @Test
    void actualUnknownToolResultCommitsAndTerminatesWithoutWaitingForResume() throws Exception {
        CountDownLatch entered=new CountDownLatch(1);CompletableFuture<ToolResult> held=new CompletableFuture<>();AtomicInteger providers=new AtomicInteger(),tools=new AtomicInteger();
        try(AgentSession s=session(model((r,c)->{providers.incrementAndGet();return CompletableFuture.completedFuture(proposal("unknown"));}),
            tool((i,c)->{tools.incrementAndGet();entered.countDown();return held;}),1)) {
            var work=s.submit("uncertain","work");var turn=turn(s,work);assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
            s.pauseTurn(turn,PAUSE,"pause",s.actor,()->{});held.complete(ToolResult.unknown("target.ack-lost","Unknown original result"));
            assertThat(await(s.completion(work.targetTurn().orElseThrow().turnId())).status()).isEqualTo(TurnStatus.UNKNOWN);
            synchronized(s.lock){
                assertThat(s.committed.stream().map(SessionEntry::message).filter(m->m.role()==MessageRole.TOOL).toList())
                    .anySatisfy(message->assertThat(message.toolResult().orElseThrow().outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN));
            }
            assertThat(state(s,turn).gate()).isEqualTo(TurnPauseResponse.Gate.TERMINAL);
            assertThat(tools).hasValue(1);assertThat(providers).hasValue(1);
        } finally {held.complete(ToolResult.unknown("cleanup","Original unresolved result"));}
    }

    private static TurnRef turn(AgentSession s,CommandReceipt receipt){return TurnRef.of(s.publicRef,receipt.targetTurn().orElseThrow().turnId());}
    private static PauseCauseRef cause(CommandReceipt receipt){return ((CommandReceipt.PauseCauseTargeted)receipt.result()).causeRef();}
    private static TurnPauseResponse state(AgentSession s,TurnRef t){synchronized(s.lock){return s.pauseState(t,s.views.readCut());}}
    private static TurnPauseResponse until(AgentSession s,TurnRef t,Predicate<TurnPauseResponse> accepted)throws Exception{
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);do{var v=state(s,t);if(accepted.test(v))return v;Thread.sleep(2);}while(System.nanoTime()<end);throw new AssertionError("Original Local boundary did not settle");}
    private static AgentSession session(AgentModel model,Tool tool,int causes){var s=new AgentSession(agent(model,tool),AgentHarness.builder().build(),AgentRunnerOptions.defaults(),8);bind(s,causes);return s;}
    private static void bind(AgentSession s,int causes){s.bindPublic("pause-incarnation","pause-assembly",s.actor,LocalProfiles.create("pause-incarnation",8,8,262144,2,causes));}
    private static Agent agent(AgentModel model,Tool tool){var b=Agent.builder().id("pause").instructions("Use the declared tool").model(model);if(tool!=null)b.tool(tool);return b.build();}
    private static Tool tool(ToolHandler handler){return new Tool(ToolSpec.builder("lookup").description("Actual read").inputSchema("{\"type\":\"object\"}").build(),EffectKind.READ_ONLY,Duration.ofSeconds(10),handler);}
    private static AgentModel model(BiFunction<ModelRequest,ModelCallContext,CompletionStage<ModelResponse>> behavior){return new AgentModel(){public String id(){return "pause-model";}public ModelCapabilities capabilities(){return ModelCapabilities.toolCallingModel();}public CompletionStage<ModelResponse> generate(ModelRequest r,ModelCallContext c,Consumer<ModelStreamEvent> e){return behavior.apply(r,c);}};}
    private static MessageId id(){return MessageId.of("message-"+IDS.incrementAndGet());}
    private static ToolCall call(String label){return new ToolCall(ToolCallId.of(label+"-"+IDS.incrementAndGet()),"lookup","{}");}
    private static ModelResponse proposal(String label){return ModelResponse.completed(AgentMessage.assistant(id(),"",List.of(call(label))));}
    private static ModelResponse answer(){return ModelResponse.completed(AgentMessage.assistant(id(),"done",List.of()));}
    private static <T>T await(CompletionStage<T> stage)throws Exception{return stage.toCompletableFuture().get(10,TimeUnit.SECONDS);}
}
