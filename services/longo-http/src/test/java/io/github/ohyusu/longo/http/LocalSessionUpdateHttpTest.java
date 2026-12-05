package io.github.ohyusu.longo.http;

import static io.github.ohyusu.longo.api.profile.EffectiveProfile.Capability.*;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class LocalSessionUpdateHttpTest {
    @Test
    void actualPatchClientReadsOriginalUpdateReceiptAndEnforcesDistinctCurrentAuthority() throws Exception {
        AtomicInteger providers = new AtomicInteger();
        AgentModel model = new AgentModel() {
            public String id() { return "update-http-model"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                int count = providers.incrementAndGet();
                return CompletableFuture.completedFuture(ModelResponse.completed(AgentMessage.assistant(MessageId.of("answer-" + count), "done", List.of())));
            }
        };
        var permissions = new AtomicReference<Set<SessionPrincipal.Permission>>(Set.copyOf(EnumSet.allOf(SessionPrincipal.Permission.class)));
        var actor = new CommandIntentInput.IntentActor("local-update", "owner", CommandIntentInput.ActorKind.SERVICE);
        try (HarnessAgent agent = HarnessAgent.builder(Agent.builder().id("update-http").instructions("Answer").model(model).build(), AgentHarness.builder().build())
                .maxSessionUpdates(3)
                .build();
                SessionHttpServer server = SessionHttpServer.localV1(agent, token -> token.equals("business-token")
                        ? Optional.of(new SessionPrincipal("tenant", "application", actor, "sha256:" + "a".repeat(64), permissions.get()))
                        : Optional.empty(), "tenant", "application", 0, 4, 32);
                AgentClient client = AgentClient.open(ClientOptions.of(server.uri(), () -> "business-token", actor.issuerId(), actor.subjectId(),
                        ClientOptions.ActorKind.SERVICE, Duration.ofSeconds(10), 4_194_304, 1_048_576))) {
            var scope = await(client.creationScope());
            assertThat(scope.supportedProfiles()).anySatisfy(offer -> assertThat(offer.capabilities()).containsExactly(SESSION_UPDATES));
            var creation = accepted(await(client.createSession(ParentScopeRef.of(scope.scope()), CreateSessionRequest.defaults(), CommandKey.of("create"))));
            try (SessionHandle handle = client.session(creation.result().sessionRef())) {
                SessionConfiguration initial = await(handle.configuration()).configuration();
                assertThat(initial.revision()).isZero();
                var request = new UpdateSessionRequest(0, OptionalLong.empty(), OptionalLong.empty(), OptionalLong.empty(), OptionalLong.of(1), Set.of());
                var original = accepted(await(handle.updateSession(request, CommandKey.of("update"))));
                byte[] receipt = CommandReceiptCodec.encode(original.receipt()).bytes();
                assertThat(original.result().configuration().previousRef()).contains(initial.digest());
                var work = accepted(await(handle.submit(SubmitRequest.text("system plus user"), CommandKey.of("submit"))));
                TurnResponse terminal = terminal(handle, work.result().turnRef());
                assertThat(terminal.turn().progress().termination().orElseThrow().reason()).isEqualTo(TurnView.Termination.Reason.FAILED);
                assertThat(providers).hasValue(0);
                assertThat(await(handle.configuration()).configuration()).isEqualTo(original.result().configuration());
                assertThat(await(handle.snapshot()).configRevision()).isEqualTo(1);
                assertThat(CommandReceiptCodec.encode(accepted(await(handle.updateSession(request, CommandKey.of("update")))).receipt()).bytes()).isEqualTo(receipt);
                assertThat(CommandReceiptCodec.encode(await(handle.command(CommandKey.of("update"))).commandView().orElseThrow().receipt()).bytes()).isEqualTo(receipt);
                assertThat(await(handle.submit(SubmitRequest.text("wrong kind"), CommandKey.of("update")))).isInstanceOf(CommandReply.Rejected.class);
                accepted(await(handle.closeNewWork(CommandKey.of("close"))));
                accepted(await(handle.updateSession(new UpdateSessionRequest(1, OptionalLong.empty(), OptionalLong.empty(), OptionalLong.empty(),
                        OptionalLong.empty(), Set.of(UpdateSessionRequest.Field.MAX_INPUT_MESSAGES)), CommandKey.of("reset-after-close"))));
                assertThat(providers).hasValue(0);
                permissions.set(Set.of(SessionPrincipal.Permission.READ, SessionPrincipal.Permission.SUBMIT));
                var deniedReplay = await(handle.updateSession(request, CommandKey.of("update")));
                assertThat(deniedReplay).isInstanceOf(CommandReply.AcceptanceUnconfirmed.class);
                assertThat(((CommandReply.AcceptanceUnconfirmed<?>) deniedReplay).errorDeclaration().orElseThrow().code()).isEqualTo("FORBIDDEN");
                assertThat(CommandReceiptCodec.encode(await(handle.command(CommandKey.of("update"))).commandView().orElseThrow().receipt()).bytes()).isEqualTo(receipt);
            }
        }
    }
    private static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(CommandReply<R> reply) {
        assertThat(reply).isInstanceOf(CommandReply.Accepted.class); return (CommandReply.Accepted<R>) reply;
    }
    private static <T> T await(CompletionStage<T> value) throws Exception { return value.toCompletableFuture().get(10, TimeUnit.SECONDS); }
    private static TurnResponse terminal(SessionHandle handle, TurnRef turn) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do { var value = await(handle.turn(turn)); if (value.turn().progress().state() == TurnView.Progress.State.TERMINAL) return value;
            Thread.sleep(10); } while (System.nanoTime() < deadline);
        throw new AssertionError("Actual Local Turn did not terminate");
    }
}
