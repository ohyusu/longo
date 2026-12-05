package io.github.ohyusu.longo.http;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.client.AgentClient;
import io.github.ohyusu.longo.client.ClientOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgent;
import io.github.ohyusu.longo.protocol.decode.ErrorEnvelopeReader;
import java.net.Socket;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SessionHttpServerTest {
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor(
            "http-test", "subject", CommandIntentInput.ActorKind.SERVICE);
    private static final String OWNER = "sha256:" + "a".repeat(64);
    private static final Set<SessionPrincipal.Permission> ALL = Set.of(SessionPrincipal.Permission.values());

    @Test
    void replacementObserverReadsWorkCompletedWhileDisconnectedFromItsSavedCursor() throws Exception {
        try (HeldModel model = new HeldModel(true); Fixture fixture = new Fixture(agent(model))) {
            SessionRef session = fixture.create("reconnect");
            String view;
            String token;
            long sequence;
            TurnRef turn;
            try (SessionHandle writer = fixture.client.session(session)) {
                try (AgentClient first = fixture.client("observer"); SessionHandle read = first.session(session)) {
                    EventCursor tail = EventCursor.after(await(read.snapshot()));
                    turn = accepted(await(writer.submit(SubmitRequest.text("order status"), CommandKey.of("order"))))
                            .result().turnRef();
                    assertThat(model.entered.await(5, TimeUnit.SECONDS)).isTrue();
                    EventCursor restoredTail = EventCursor.restore(session, tail.viewRef(), tail.token(), tail.throughSequence());
                    EventPage admitted = await(read.events(restoredTail, PageReadLimits.maximum()));
                    assertThat(admitted.events()).isNotEmpty();
                    EventCursor consumed = restoredTail.next(admitted);
                    view = consumed.viewRef();
                    token = consumed.token();
                    sequence = consumed.throughSequence().orElseThrow();
                }
                model.result.complete(answer("paid"));
                terminal(writer, turn);
            }

            try (AgentClient replacement = fixture.client("observer"); SessionHandle read = replacement.session(session)) {
                EventCursor resumed = EventCursor.restore(session, view, token, OptionalLong.of(sequence));
                EventPage missed = await(read.events(resumed, PageReadLimits.maximum()));
                assertThat(missed.events()).anyMatch(event -> event.subject().turnRef().equals(Optional.of(turn)));
                assertThat(missed.events()).allMatch(event -> event.sequence() > sequence);
                assertThat(await(read.events(resumed.next(missed), PageReadLimits.maximum())).events()).isEmpty();
                assertThat(model.calls.get()).isOne();
            }
        }
    }

    @Test
    void receiptLookupRecoversUnobservedAcceptanceWithoutStartingOrInterruptingWork() throws Exception {
        try (HeldModel model = new HeldModel(true); Fixture fixture = new Fixture(agent(model));
                AgentClient observer = fixture.client("observer")) {
            SessionRef ref = fixture.create("session");
            try (SessionHandle handle = fixture.client.session(ref); SessionHandle read = observer.session(ref)) {
                CommandKey key = CommandKey.of("lost");
                assertThat(await(read.command(key)).status()).isEqualTo(CommandLookup.Status.ABSENT_AT_READ);
                assertThat(model.calls.get()).isZero();
                try (Socket ignored = sendWithoutReading(fixture, sessionPath(ref) + "/turns", ref.scope(),
                        key.value(), submitBody(ref, "lost response"))) {
                    assertThat(model.entered.await(5, TimeUnit.SECONDS)).isTrue();
                }
                CommandView observed = awaitCommand(read, key);
                assertThat(observed.receipt().kind()).isEqualTo(CommandReceipt.Kind.SUBMIT);
                var before = await(handle.snapshot());
                assertThat(await(read.command(key)).commandView().orElseThrow().receipt()).isEqualTo(observed.receipt());
                assertThat(await(handle.snapshot())).isEqualTo(before);
                assertThat(error(await(read.submit(SubmitRequest.text("lost response"), key))).code()).isEqualTo("FORBIDDEN");
                assertError(request(fixture, "GET", sessionPath(ref) + "/commands", "stranger", ref.scope(), key.value(), null), 404, "NOT_FOUND");
                assertError(request(fixture, "GET", sessionPath(ref) + "/commands", "observer", ref.scope(), null, null), 400, "INVALID_REQUEST");
                var recovered = accepted(await(handle.submit(SubmitRequest.text("lost response"), key)));
                assertThat(recovered.receipt()).isEqualTo(observed.receipt());
                assertThat(model.calls.get()).isEqualTo(1);
                model.result.complete(answer("finished"));
                assertThat(terminal(handle, recovered.result().turnRef()).turn().progress().termination().orElseThrow().reason())
                        .isEqualTo(TurnView.Termination.Reason.COMPLETED);
                assertThat(await(read.command(key)).commandView().orElseThrow().receipt()).isEqualTo(observed.receipt());
            }
        }
    }

    @Test
    void cancellingQueuedTurnKeepsReceiptAndDoesNotStartItOrCancelItsSuccessor() throws Exception {
        try (HeldModel model = new HeldModel(true); Fixture fixture = new Fixture(agent(model))) {
            SessionRef ref = fixture.create("session");
            try (SessionHandle handle = fixture.client.session(ref)) {
                var first = accepted(await(handle.submit(SubmitRequest.text("first"), CommandKey.of("first"))));
                assertThat(model.entered.await(5, TimeUnit.SECONDS)).isTrue();
                var queued = accepted(await(handle.submit(SubmitRequest.text("cancel me"), CommandKey.of("queued"))));
                TurnRef target = queued.result().turnRef();
                byte[] body = cancelBody(target);
                assertError(request(fixture, "POST", turnPath(target) + "/cancel", "owner", ref.scope(), null, body), 400, "INVALID_REQUEST");
                ErrorInfo conflict = error(await(handle.cancelTurn(target, CommandKey.of("queued"))));
                assertThat(conflict.code()).isEqualTo("COMMAND_CONFLICT");
                assertThat(conflict.admissionKnowledge()).isEqualTo(ErrorInfo.AdmissionKnowledge.KEY_OCCUPIED_BY_OTHER_INTENT);
                assertError(request(fixture, "POST", sessionPath(ref) + "/interrupt", "owner", ref.scope(), "old-route", body), 404, "NOT_FOUND");
                CommandKey key = CommandKey.of("cancel-queued");
                var cancelled = accepted(await(handle.cancelTurn(target, key)));
                assertThat(cancelled.receipt().kind()).isEqualTo(CommandReceipt.Kind.CANCEL_TURN);
                assertThat(cancelled.result().turnRef()).isEqualTo(target);
                assertThat(accepted(await(handle.cancelTurn(target, key))).receipt()).isEqualTo(cancelled.receipt());
                assertThat(awaitApplied(handle, key).receipt()).isEqualTo(cancelled.receipt());
                assertThat(accepted(await(handle.submit(SubmitRequest.text("cancel me"), CommandKey.of("queued")))).receipt()).isEqualTo(queued.receipt());
                var outcome = terminal(handle, target).turn();
                assertThat(outcome.progress().termination().orElseThrow().reason()).isEqualTo(TurnView.Termination.Reason.CANCELLED);
                assertThat(outcome.binding().kind()).isEqualTo(TurnView.Binding.Kind.UNBOUND);
                assertThat(model.calls.get()).isEqualTo(1);
                var next = accepted(await(handle.submit(SubmitRequest.text("next"), CommandKey.of("next"))));
                model.result.complete(answer("first turn"));
                terminal(handle, first.result().turnRef());
                assertThat(terminal(handle, next.result().turnRef()).turn().progress().termination().orElseThrow().reason()).isEqualTo(TurnView.Termination.Reason.COMPLETED);
                assertThat(model.calls.get()).isEqualTo(2);
                assertThat(error(await(handle.cancelTurn(TurnRef.of(ref, "missing"), CommandKey.of("missing")))).code()).isEqualTo("NOT_FOUND");
                ErrorInfo ended = error(await(handle.cancelTurn(target, CommandKey.of("terminal"))));
                assertThat(ended.code()).isEqualTo("TARGET_TERMINAL");
                assertThat(ended.admissionKnowledge()).isEqualTo(ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT);
                for (String rejected : List.of("missing", "terminal"))
                    assertThat(await(handle.command(CommandKey.of(rejected))).status()).isEqualTo(CommandLookup.Status.ABSENT_AT_READ);
            }
        }
    }

    @Test
    void lostControlResponseRetainsOriginalReceiptAfterUnknownOutcomeAndDoesNotCancelSuccessor() throws Exception {
        try (HeldModel model = new HeldModel(true); Fixture fixture = new Fixture(agent(model));
                AgentClient observer = fixture.client("observer")) {
            SessionRef ref = fixture.create("session");
            try (SessionHandle handle = fixture.client.session(ref); SessionHandle read = observer.session(ref)) {
                var submit = accepted(await(handle.submit(SubmitRequest.text("start"), CommandKey.of("work"))));
                assertThat(model.entered.await(5, TimeUnit.SECONDS)).isTrue();
                TurnRef target = submit.result().turnRef();
                CommandKey key = CommandKey.of("cancel-active");
                CommandReceipt receipt;
                try (Socket ignored = sendWithoutReading(fixture, turnPath(target) + "/cancel", ref.scope(), key.value(), cancelBody(target))) {
                    receipt = awaitCommand(read, key).receipt();
                }
                assertThat(receipt.kind()).isEqualTo(CommandReceipt.Kind.CANCEL_TURN);
                assertThat(receipt.commandRef()).isNotEqualTo(submit.receipt().commandRef());
                var ended = terminal(handle, target).turn().progress().termination().orElseThrow();
                assertThat(ended.reason()).isEqualTo(TurnView.Termination.Reason.FAILED);
                assertThat(ended.code()).contains("model.cancelled-outcome-unknown");
                assertThat(awaitApplied(read, key).receipt()).isEqualTo(receipt);
                var next = accepted(await(handle.submit(SubmitRequest.text("next"), CommandKey.of("next"))));
                assertThat(accepted(await(handle.cancelTurn(target, key))).receipt()).isEqualTo(receipt);
                assertThat(error(await(read.cancelTurn(target, key))).code()).isEqualTo("FORBIDDEN");
                assertThat(await(read.command(key)).commandView().orElseThrow().receipt()).isEqualTo(receipt);
                assertThat(terminal(handle, next.result().turnRef()).turn().progress().termination().orElseThrow().reason()).isEqualTo(TurnView.Termination.Reason.COMPLETED);
                assertThat(model.calls.get()).isEqualTo(2);
            }
        }
    }

    @Test
    void sameHarnessExecutesTwoToolTurnsWithReceiptsAndReconnect() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (Fixture fixture = new Fixture(harness(calls)); AgentClient rotated = fixture.client("rotated")) {
            fixture.credentials.put("rotated", owner());
            var created = accepted(await(fixture.client.createSession(fixture.scope, CreateSessionRequest.defaults(), CommandKey.of("session"))));
            assertThat(accepted(await(rotated.createSession(fixture.scope, CreateSessionRequest.defaults(), CommandKey.of("session")))).receipt()).isEqualTo(created.receipt());
            SessionRef ref = created.result().sessionRef();
            try (SessionHandle handle = fixture.client.session(ref); SessionHandle retry = rotated.session(ref)) {
                var first = accepted(await(handle.submit(SubmitRequest.text("order A-1"), CommandKey.of("one"))));
                assertThat(accepted(await(retry.submit(SubmitRequest.text("order A-1"), CommandKey.of("one")))).receipt()).isEqualTo(first.receipt());
                assertThat(error(await(handle.submit(SubmitRequest.text("different"), CommandKey.of("one")))).code()).isEqualTo("COMMAND_CONFLICT");
                var outcome = terminal(handle, first.result().turnRef());
                assertThat(outcome.turn().verification().state()).isEqualTo(TurnView.Verification.State.NOT_REQUESTED);
                var output = await(handle.outputs(OutputCursor.first(outcome), PageReadLimits.maximum()));
                var finalOutput = output.items().stream().filter(item -> item.kind() == OutputRef.Kind.MESSAGE).reduce((earlier, later) -> later).orElseThrow();
                var content = await(handle.content(PublicMaterialRef.from(finalOutput), ContentReadOptions.of(65_536)));
                assertThat(((PublicContent.Message) content).content()).containsExactly(MessageContent.text("Order A-1 is PAID"));
                var snapshot = await(handle.snapshot());
                var page = SnapshotPageRef.first(snapshot, SnapshotPageRef.Collection.COMMANDS);
                var originalPage = await(handle.snapshotPage(page));
                var next = accepted(await(handle.submit(SubmitRequest.text("check again"), CommandKey.of("two"))));
                terminal(handle, next.result().turnRef());
                var tail = await(retry.events(EventCursor.after(snapshot), PageReadLimits.maximum()));
                assertThat(tail.events()).hasSizeGreaterThanOrEqualTo(2);
                assertThat(tail.sessionRef()).isEqualTo(ref);
                assertThat(await(retry.snapshotPage(page))).isEqualTo(originalPage);
                assertThat(await(retry.outputs(OutputCursor.first(outcome), PageReadLimits.maximum()))).isEqualTo(output);
                assertThat(calls.get()).isEqualTo(2);
                SessionRef other = fixture.create("other");
                assertError(request(fixture, "GET", sessionPath(other) + "/events?cursor=" + snapshot.tailCursor(), "owner", other.scope(), null, null), 400, "INVALID_CURSOR");
                String altered = snapshot.tailCursor().substring(0, 10) + "!" + snapshot.tailCursor().substring(11);
                assertError(request(fixture, "GET", sessionPath(ref) + "/events?cursor=" + altered, "owner", ref.scope(), null, null), 400, "INVALID_CURSOR");
            }
        }
    }

    @Test
    void permissionsAreLiveAndTenantScopeSurvivesCredentialRotation() throws Exception {
        try (HeldModel model = new HeldModel(false); Fixture fixture = new Fixture(agent(model));
                AgentClient rotated = fixture.client("rotated")) {
            assertError(request(fixture, "GET", "/v1/session-scope", "invalid", null, null, null), 401, "UNAUTHENTICATED");
            SessionRef ref = fixture.create("session");
            assertError(request(fixture, "GET", sessionPath(ref), "stranger", ref.scope(), null, null), 404, "NOT_FOUND");
            fixture.credentials.put("rotated", owner());
            fixture.credentials.remove("owner");
            assertError(request(fixture, "GET", sessionPath(ref), "owner", ref.scope(), null, null), 401, "UNAUTHENTICATED");
            assertThat(request(fixture, "GET", sessionPath(ref), "rotated", ref.scope(), null, null).statusCode()).isEqualTo(200);
            fixture.credentials.put("rotated", principal("tenant", Set.of(SessionPrincipal.Permission.READ)));
            try (SessionHandle handle = rotated.session(ref)) {
                assertThat(error(await(handle.submit(SubmitRequest.text("no"), CommandKey.of("denied")))).code()).isEqualTo("FORBIDDEN");
                assertThat(error(await(handle.cancelTurn(TurnRef.of(ref, "missing"), CommandKey.of("cancel-denied")))).code()).isEqualTo("FORBIDDEN");
            }
            fixture.credentials.put("rotated", owner());
            for (int index = 1; index < 64; index++)
                accepted(await(rotated.createSession(fixture.scope, CreateSessionRequest.defaults(), CommandKey.of("session-" + index))));
            try (SessionHttpServer second = SessionHttpServer.localV1(fixture.agent, fixture::authenticate, "tenant", "app", 0, 2, 8);
                    AgentClient another = client(second, "rotated")) {
                assertThat(await(another.creationScope()).scope()).isEqualTo(fixture.scope.value());
                var full = error(await(another.createSession(fixture.scope, CreateSessionRequest.defaults(), CommandKey.of("full"))));
                assertThat(full.code()).isEqualTo("COMMAND_CAPACITY");
                assertThat(full.admissionKnowledge()).isEqualTo(ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT);
                assertThat(accepted(await(another.createSession(fixture.scope, CreateSessionRequest.defaults(), CommandKey.of("session")))).result().sessionRef()).isEqualTo(ref);
            }
            assertThat(model.calls.get()).isZero();
        }
    }

    @Test
    void malformedRequestsDoNotStartWorkAndServerBorrowsAgent() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        try (Fixture fixture = new Fixture(harness(calls))) {
            assertError(request(fixture, "POST", "/v1/sessions", "owner", fixture.scope.value(), null, createBody(fixture.scope)), 400, "INVALID_REQUEST");
            assertError(request(fixture, "POST", "/v1/sessions", "owner", fixture.scope.value(), "invalid", bytes("{\"unexpected\":1}")), 400, "INVALID_REQUEST");
            SessionRef ref = fixture.create("session");
            byte[] valid = submitBody(ref, "input");
            assertError(request(fixture, "POST", sessionPath(ref) + "/turns", "owner", ref.scope(), "duplicate", bytes("{\"apiVersion\":\"1\",\"apiVersion\":\"1\"}")), 400, "INVALID_JSON");
            assertError(request(fixture, "POST", sessionPath(ref) + "/turns", "owner", ref.scope(), "trailing", bytes(new String(valid, StandardCharsets.UTF_8) + " {}")), 400, "INVALID_JSON");
            try (SessionHandle handle = fixture.client.session(ref)) {
                assertThat(await(handle.snapshot()).collections().turns().count()).isZero();
                for (String key : List.of("duplicate", "trailing"))
                    assertThat(await(handle.command(CommandKey.of(key))).status()).isEqualTo(CommandLookup.Status.ABSENT_AT_READ);
            }
            assertThat(calls.get()).isZero();
            fixture.http.close();
            var direct = fixture.agent.sessionAccess(ACTOR, OWNER, ignored -> true);
            try (SessionHandle same = direct.session(ref)) {
                var receipt = accepted(await(same.submit(SubmitRequest.text("order"), CommandKey.of("local"))));
                assertThat(terminal(same, receipt.result().turnRef()).turn().progress().termination().orElseThrow().reason()).isEqualTo(TurnView.Termination.Reason.COMPLETED);
                assertThat(calls.get()).isEqualTo(1);
            }
        }
    }

    @Test
    void internalStateFailuresAreNotReportedAsCommandConflictsOrNegativeAdmission() throws Exception {
        try (HeldModel model = new HeldModel(false); Fixture fixture = new Fixture(agent(model))) {
            var failed = request(fixture, "GET", "/v1/session-scope", "broken-auth", null, null, null);
            assertError(failed, 500, "INTERNAL_ERROR");
            assertThat(readError(failed).admissionKnowledge()).isEqualTo(ErrorInfo.AdmissionKnowledge.UNDETERMINED);
            fixture.agent.close();
            var closed = request(fixture, "POST", "/v1/sessions", "owner", fixture.scope.value(), "closed", createBody(fixture.scope));
            assertError(closed, 410, "SCOPE_UNAVAILABLE");
            assertThat(readError(closed).admissionKnowledge()).isEqualTo(ErrorInfo.AdmissionKnowledge.COVERAGE_UNAVAILABLE);
            assertThat(model.calls.get()).isZero();
        }
    }

    @Test
    void transportExposesOnlyBorrowedAuthorityEntryPoints() {
        assertThat(SessionHttpServer.class.getConstructors()).allSatisfy(constructor ->
                assertThat(constructor.getParameterTypes()[0]).isEqualTo(SessionEndpoint.class));
        for (String removed : List.of("RequestAuthenticator", "ServicePrincipal"))
            assertThatThrownBy(() -> Class.forName("io.github.ohyusu.longo.http." + removed))
                    .isInstanceOf(ClassNotFoundException.class);
    }

    private static CommandView awaitCommand(SessionHandle handle, CommandKey key) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            var observed = await(handle.command(key));
            if (observed.status() == CommandLookup.Status.FOUND) return observed.commandView().orElseThrow();
            assertThat(observed.status()).isEqualTo(CommandLookup.Status.ABSENT_AT_READ);
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Original command was not admitted");
    }

    private static CommandView awaitApplied(SessionHandle handle, CommandKey key) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            var observed = awaitCommand(handle, key);
            var state = observed.control().orElseThrow().application().state();
            if (state == ControlObservation.Application.State.APPLIED) return observed;
            assertThat(state).isIn(ControlObservation.Application.State.PENDING, ControlObservation.Application.State.UNKNOWN);
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Control application was not acknowledged");
    }

    private static TurnResponse terminal(SessionHandle handle, TurnRef ref) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            var value = await(handle.turn(ref));
            if (value.turn().progress().state() == TurnView.Progress.State.TERMINAL) return value;
            Thread.sleep(10);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("Turn did not settle");
    }

    private static Socket sendWithoutReading(Fixture fixture, String path, String scope, String key, byte[] body) throws Exception {
        Socket socket = new Socket("127.0.0.1", fixture.http.uri().getPort());
        socket.setSoLinger(true, 0);
        String headers = "POST " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: Bearer owner\r\n"
                + "CFA-Command-Scope: " + scope + "\r\nIdempotency-Key: " + key
                + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
        socket.getOutputStream().write(headers.getBytes(StandardCharsets.UTF_8));
        socket.getOutputStream().write(body);
        socket.getOutputStream().flush();
        return socket;
    }

    private static HttpResponse<byte[]> request(Fixture fixture, String method, String path, String token, String scope, String key, byte[] body) throws Exception {
        var builder = HttpRequest.newBuilder(fixture.http.uri().resolve(path)).timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + token);
        if (scope != null) builder.header("CFA-Command-Scope", scope);
        if (key != null) builder.header("Idempotency-Key", key);
        if (body != null) builder.header("Content-Type", "application/json");
        return HTTP.send(builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body)).build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static byte[] submitBody(SessionRef ref, String input) {
        return CommandIntentCodec.encodeRequest(new CommandIntentInput.Submit(ref, ACTOR,
                new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(List.of(MessageContent.text(input)), Optional.empty()),
                        Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty())).bytes();
    }

    private static byte[] cancelBody(TurnRef target) {
        return CommandIntentCodec.encodeRequest(new CommandIntentInput.CancelTurn(target, ACTOR, Optional.empty())).bytes();
    }

    private static byte[] createBody(ParentScopeRef scope) {
        return CommandIntentCodec.encodeRequest(new CommandIntentInput.CreateSession(scope.value(), ACTOR,
                new CommandIntentInput.CreateRequest(Optional.empty(), Optional.empty(), Optional.empty()), Optional.empty())).bytes();
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }
    private static String sessionPath(SessionRef ref) { return "/v1/sessions/" + ref.sessionId(); }
    private static String turnPath(TurnRef ref) { return sessionPath(ref.sessionRef()) + "/turns/" + ref.turnId(); }
    private static <T> T await(CompletionStage<T> value) throws Exception { return value.toCompletableFuture().get(10, TimeUnit.SECONDS); }

    private static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(CommandReply<R> reply) {
        assertThat(reply).isInstanceOf(CommandReply.Accepted.class);
        return (CommandReply.Accepted<R>) reply;
    }

    private static ErrorInfo error(CommandReply<?> reply) {
        assertThat(reply).isNotInstanceOf(CommandReply.Accepted.class);
        return reply instanceof CommandReply.Rejected<?> rejected ? rejected.error()
                : ((CommandReply.AcceptanceUnconfirmed<?>) reply).errorDeclaration().orElseThrow();
    }

    private static ErrorInfo readError(HttpResponse<byte[]> response) { return ErrorEnvelopeReader.read(response.body(), 65_536).error(); }
    private static void assertError(HttpResponse<byte[]> response, int status, String code) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(readError(response).code()).isEqualTo(code);
    }

    private static SessionPrincipal principal(String tenant, Set<SessionPrincipal.Permission> permissions) {
        return new SessionPrincipal(tenant, "app", ACTOR, OWNER, permissions);
    }
    private static SessionPrincipal owner() { return principal("tenant", ALL); }
    private static AgentClient client(SessionHttpServer http, String token) {
        return AgentClient.open(ClientOptions.of(http.uri(), () -> token, ACTOR.issuerId(), ACTOR.subjectId(), ClientOptions.ActorKind.SERVICE,
                Duration.ofSeconds(10), 4_194_304, 1_048_576));
    }

    private static HarnessAgent agent(AgentModel model) {
        return HarnessAgent.of(Agent.builder().id("http-test").instructions("Answer").model(model).build(), AgentHarness.builder().build());
    }

    private static final class Fixture implements AutoCloseable {
        private final HarnessAgent agent;
        private final ConcurrentHashMap<String, SessionPrincipal> credentials = new ConcurrentHashMap<>();
        private final SessionHttpServer http;
        private final AgentClient client;
        private final ParentScopeRef scope;

        private Fixture(HarnessAgent agent) throws Exception {
            this.agent = agent;
            credentials.put("owner", owner());
            credentials.put("observer", principal("tenant", Set.of(SessionPrincipal.Permission.READ)));
            credentials.put("stranger", principal("other", Set.of(SessionPrincipal.Permission.READ)));
            http = SessionHttpServer.localV1(agent, this::authenticate, "tenant", "app", 0, 4, 64);
            client = client("owner");
            scope = ParentScopeRef.of(await(client.creationScope()).scope());
        }
        private Optional<SessionPrincipal> authenticate(String token) {
            if (token.equals("broken-auth")) throw new IllegalStateException("Authentication backend unavailable");
            return Optional.ofNullable(credentials.get(token));
        }
        private AgentClient client(String token) { return SessionHttpServerTest.client(http, token); }
        private SessionRef create(String key) throws Exception {
            return accepted(await(client.createSession(scope, CreateSessionRequest.defaults(), CommandKey.of(key)))).result().sessionRef();
        }
        @Override public void close() { client.close(); try { http.close(); } finally { agent.close(); } }
    }

    private static final class HeldModel implements AgentModel, AutoCloseable {
        private final boolean hold;
        private final AtomicInteger calls = new AtomicInteger();
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CompletableFuture<ModelResponse> result = new CompletableFuture<>();
        private HeldModel(boolean hold) { this.hold = hold; }
        @Override public String id() { return "held-http-model"; }
        @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
        @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> events) {
            int call = calls.incrementAndGet(); entered.countDown();
            return hold && call == 1 ? result : CompletableFuture.completedFuture(answer("next turn"));
        }
        @Override public void close() { result.complete(answer("release fixture")); }
    }

    private static ModelResponse answer(String text) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(UUID.randomUUID().toString()), text, List.of()));
    }

    private static HarnessAgent harness(AtomicInteger calls) {
        AgentModel model = new AgentModel() {
            @Override public String id() { return "recorded-order-model"; }
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            @Override public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> events) {
                var last = request.messages().get(request.messages().size() - 1);
                return CompletableFuture.completedFuture(last.role() == MessageRole.TOOL ? answer("Order A-1 is PAID")
                        : ModelResponse.completed(AgentMessage.assistant(MessageId.of(UUID.randomUUID().toString()), "",
                                List.of(new ToolCall(ToolCallId.of(UUID.randomUUID().toString()), "lookupOrder", "{}")))));
            }
        };
        return HarnessAgent.of(Agent.builder().id("order-agent").version("1").instructions("Read order facts").model(model)
                .tool(Tool.builder("lookupOrder").description("Read order").inputSchema("{\"type\":\"object\",\"additionalProperties\":false}")
                        .effect(EffectKind.READ_ONLY).synchronous((invocation, context) -> {
                            calls.incrementAndGet(); return ToolResult.success("PAID");
                        }).build()).build(), AgentHarness.builder().build());
    }
}
