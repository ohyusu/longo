package io.github.ohyusu.longo.http;

import java.util.OptionalLong;
import java.util.concurrent.ExecutionException;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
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
import java.util.EnumSet;
import java.util.List;
import java.util.ArrayList;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalSessionHttpV1Test {
    @Test
    void unresolvedChildBarrierIsAnExplicitHttpPreconditionFailure() {
        var error = io.github.ohyusu.longo.api.error.ErrorInfo.of("TURN_BARRIER_PENDING",
                io.github.ohyusu.longo.api.error.ErrorInfo.Phase.ADMIT,
                io.github.ohyusu.longo.api.error.ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT,
                java.util.List.of(), java.util.Optional.empty(), java.util.Optional.empty(), java.util.Optional.empty());
        var response = LocalSessionEndpoint.declared(error);
        assertThat(response.status()).isEqualTo(409);
        var wire = io.github.ohyusu.longo.protocol.decode.ErrorEnvelopeReader.read(response.body(), 16_384);
        assertThat(wire.error().code()).isEqualTo("PRECONDITION_FAILED");
        assertThat(wire.error().admissionKnowledge()).isEqualTo(error.admissionKnowledge());
    }

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private static final CommandIntentInput.IntentActor ALICE = actor("alice");
    private static final String OWNER = "sha256:" + "a".repeat(64);
    private static final Set<SessionPrincipal.Permission> ALL = Set.copyOf(EnumSet.allOf(SessionPrincipal.Permission.class));

    @Test
    void thePublicClientConsumesOriginalReceiptsFixedPagesAndSessionOwnedMaterials() throws Exception {
        HeldModel model = new HeldModel(false);
        var permissions = new AtomicReference<>(ALL);
        try (HarnessAgent agent = agent(model);
                SessionHttpServer http = server(agent, permissions);
                AgentClient client = client(http, "alice");
                model) {
            var parent = await(client.creationScope());
            ParentScopeRef scope = ParentScopeRef.of(parent.scope());
            CommandKey createKey = CommandKey.of("create-original");
            var created = accepted(await(client.createSession(scope, CreateSessionRequest.defaults(), createKey)));
            var replay = accepted(await(client.createSession(scope, CreateSessionRequest.defaults(), createKey)));
            assertThat(CommandReceiptCodec.encode(replay.receipt()).bytes())
                    .isEqualTo(CommandReceiptCodec.encode(created.receipt()).bytes());
            assertThat(await(client.creationCommand(CommandLookupRef.of(parent.scope(), createKey))).commandView()
                    .orElseThrow().receipt()).isEqualTo(created.receipt());
            SessionRef ref = created.result().sessionRef();
            try (SessionHandle handle = client.session(ref)) {
                var first = accepted(await(handle.submit(SubmitRequest.text("first"), CommandKey.of("submit-original"))));
                TurnResponse terminal = terminal(handle, first.result().turnRef());
                assertThat(terminal.turn().progress().termination().orElseThrow().reason()).isEqualTo(TurnView.Termination.Reason.COMPLETED);
                assertThat(model.calls.get()).isEqualTo(1);
                var retry = accepted(await(handle.submit(SubmitRequest.text("first"), CommandKey.of("submit-original"))));
                assertThat(retry.receipt()).isEqualTo(first.receipt());
                var conflict = await(handle.submit(SubmitRequest.text("changed"), CommandKey.of("submit-original")));
                assertThat(conflict).isInstanceOf(CommandReply.Rejected.class);
                assertThat(((CommandReply.Rejected<?>) conflict).error().code()).isEqualTo("COMMAND_CONFLICT");
                assertThat(model.calls.get()).isEqualTo(1);

                OutputCursor cursor = OutputCursor.first(terminal);
                OutputPage output = await(handle.outputs(cursor, PageReadLimits.maximum()));
                assertThat(output.items()).hasSize(1);
                PublicMaterialRef material = PublicMaterialRef.from(output.items().get(0));
                var content = await(handle.content(material, ContentReadOptions.of(65_536)));
                assertThat(content).isInstanceOf(PublicContent.Message.class);
                assertThat(((PublicContent.Message) content).content()).containsExactly(MessageContent.text("local-1"));
                assertThat(terminal.turn().effects().coverage()).isEqualTo(TurnView.EffectCollection.Coverage.COMPLETE);
                assertThat(await(handle.effects(EffectCursor.first(terminal), PageReadLimits.maximum())).items()).isEmpty();

                SessionSnapshot snapshot = await(handle.snapshot());
                SnapshotPageRef oldPage = SnapshotPageRef.first(snapshot, SnapshotPageRef.Collection.COMMANDS);
                String oldPagePath = "/v1/sessions/" + ref.sessionId() + "/snapshots/" + oldPage.snapshotRef() + "/pages/" + oldPage.token();
                HttpResponse<byte[]> originalPage = get(http, "alice", ref.scope(), oldPagePath);
                assertThat(originalPage.statusCode()).isEqualTo(200);
                byte[] pageBefore = originalPage.body();
                assertThat(SessionObservationCodec.encode(await(handle.snapshotPage(oldPage))).bytes()).isEqualTo(pageBefore);
                var second = accepted(await(handle.submit(SubmitRequest.text("second"), CommandKey.of("submit-next"))));
                terminal(handle, second.result().turnRef());
                assertThat(get(http, "alice", ref.scope(), oldPagePath).body()).isEqualTo(pageBefore);
                assertThat(SessionObservationCodec.encode(await(handle.snapshotPage(oldPage))).bytes()).isEqualTo(pageBefore);
                assertThat(await(handle.outputs(cursor, PageReadLimits.maximum()))).isEqualTo(output);
                var events = await(handle.events(EventCursor.after(snapshot), PageReadLimits.maximum()));
                assertThat(events.events()).isNotEmpty();
                assertThat(events.sessionRef()).isEqualTo(ref);

                // A digest from another Session is not authorized merely because the same actor owns both Sessions.
                var other = accepted(await(client.createSession(scope, CreateSessionRequest.defaults(), CommandKey.of("create-other"))));
                HttpResponse<byte[]> crossSession = material(http, "alice", other.result().sessionRef().scope(), material.digest());
                assertThat(crossSession.statusCode()).isEqualTo(404);
                assertThat(ErrorEnvelopeReader.read(crossSession.body(), 65_536).error().code()).isEqualTo("NOT_FOUND");
                HttpResponse<byte[]> crossActor = material(http, "bob", ref.scope(), material.digest());
                assertThat(crossActor.statusCode()).isEqualTo(404);

                permissions.set(Set.of(SessionPrincipal.Permission.SUBMIT));
                HttpResponse<byte[]> revoked = material(http, "alice", ref.scope(), material.digest());
                assertThat(revoked.statusCode()).isEqualTo(403);
                assertThat(ErrorEnvelopeReader.read(revoked.body(), 65_536).error().code()).isEqualTo("FORBIDDEN");
                permissions.set(ALL);
                assertThat(material(http, "alice", ref.scope(), material.digest()).statusCode()).isEqualTo(200);
                assertThat(model.calls.get()).isEqualTo(2);
            }
        }
    }

    @Test
    void fixedPageItemLimitIsLocalAndTheSameCursorRemainsUsable() throws Exception {
        try (HeldModel model = new HeldModel(false);
                HarnessAgent agent = agent(model);
                SessionHttpServer http = server(agent, new AtomicReference<>(ALL));
                AgentClient client = client(http, "alice")) {
            var scope = ParentScopeRef.of(await(client.creationScope()).scope());
            var created = accepted(await(client.createSession(scope, CreateSessionRequest.defaults(), CommandKey.of("create"))));
            SessionRef ref = created.result().sessionRef();
            try (SessionHandle remote = client.session(ref);
                    SessionHandle local = agent.sessionAccess(ALICE, OWNER, permission -> true).session(ref)) {
                EventCursor cursor = EventCursor.after(await(remote.snapshot()));
                var submitted = accepted(await(remote.submit(SubmitRequest.text("hello"), CommandKey.of("submit"))));
                terminal(remote, submitted.result().turnRef());

                var received = new ArrayList<List<SessionEvent>>();
                for (SessionHandle handle : List.of(remote, local)) {
                    var bounded = PageReadLimits.of(1, PageReadLimits.maximum().maxBytes());
                    var failed = assertThrows(ExecutionException.class, () -> await(handle.events(cursor, bounded)));
                    var read = assertInstanceOf(ReadFailure.class, failed.getCause());
                    assertThat(read.reason()).isEqualTo(ReadFailure.Reason.ITEM_LIMIT);
                    assertThat(read.errorDeclaration()).isEmpty();
                    var bothExceeded = assertThrows(ExecutionException.class,
                            () -> await(handle.events(cursor, PageReadLimits.of(1, 1))));
                    assertThat(assertInstanceOf(ReadFailure.class, bothExceeded.getCause()).reason())
                            .isEqualTo(ReadFailure.Reason.BYTE_LIMIT);
                    var page = await(handle.events(cursor, PageReadLimits.maximum()));
                    assertThat(page.events().size()).isGreaterThan(1);
                    assertThat(page.sessionRef()).isEqualTo(ref);
                    received.add(page.events());
                }
                assertThat(received.get(0)).isEqualTo(received.get(1));
                assertThat(model.calls.get()).isOne();
            }
        }
    }

    @Test
    void lostSubmitAckRecoversTheOriginalReceiptWithoutRedispatch() throws Exception {
        HeldModel model = new HeldModel(true);
        try (HarnessAgent agent = agent(model);
                SessionHttpServer http = server(agent, new AtomicReference<>(ALL));
                AgentClient client = client(http, "alice");
                model) {
            var parent = await(client.creationScope());
            var created = accepted(await(client.createSession(ParentScopeRef.of(parent.scope()), CreateSessionRequest.defaults(), CommandKey.of("create"))));
            SessionRef ref = created.result().sessionRef();
            String key = "lost-submit";
            byte[] body = CommandIntentCodec.encodeRequest(new CommandIntentInput.Submit(ref, ALICE,
                    new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(List.of(MessageContent.text("original")), Optional.empty()),
                            Optional.empty(), OptionalLong.empty(), Optional.empty()), Optional.empty())).bytes();
            try (Socket socket = new Socket("127.0.0.1", http.uri().getPort())) {
                socket.setSoLinger(true, 0);
                String headers = "POST /v1/sessions/" + ref.sessionId() + "/turns HTTP/1.1\r\nHost: 127.0.0.1\r\n"
                        + "Authorization: Bearer alice\r\nCFA-Command-Scope: " + ref.scope() + "\r\nIdempotency-Key: " + key
                        + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
                socket.getOutputStream().write(headers.getBytes(StandardCharsets.UTF_8));
                socket.getOutputStream().write(body);
                socket.getOutputStream().flush();
                assertThat(model.entered.await(10, TimeUnit.SECONDS)).isTrue();
                // Deliberately close without reading any response bytes after real model entry.
            }
            try (SessionHandle handle = client.session(ref)) {
                CommandLookup original = await(handle.command(CommandKey.of(key)));
                assertThat(original.status()).isEqualTo(CommandLookup.Status.FOUND);
                var recovered = accepted(await(handle.submit(SubmitRequest.text("original"), CommandKey.of(key))));
                assertThat(recovered.receipt()).isEqualTo(original.commandView().orElseThrow().receipt());
                assertThat(model.calls.get()).isEqualTo(1);
                model.result.complete(answer("recovered"));
                terminal(handle, recovered.result().turnRef());
                assertThat(await(handle.command(CommandKey.of(key))).commandView().orElseThrow().receipt()).isEqualTo(recovered.receipt());
                assertThat(model.calls.get()).isEqualTo(1);
            }
        }
    }

    @Test
    void closingHttpDetachesTransportAndTheOriginalLocalAuthorityContinues() throws Exception {
        HeldModel model = new HeldModel(true);
        try (HarnessAgent agent = agent(model);
                SessionHttpServer http = server(agent, new AtomicReference<>(ALL));
                AgentClient client = client(http, "alice");
                model) {
            var parent = await(client.creationScope());
            var created = accepted(await(client.createSession(ParentScopeRef.of(parent.scope()), CreateSessionRequest.defaults(), CommandKey.of("create"))));
            try (SessionHandle handle = client.session(created.result().sessionRef())) {
                var accepted = accepted(await(handle.submit(SubmitRequest.text("continue"), CommandKey.of("work"))));
                assertThat(model.entered.await(10, TimeUnit.SECONDS)).isTrue();
                http.close();
                var direct = agent.sessionAccess(ALICE, OWNER, ignored -> true);
                try (SessionHandle original = direct.session(created.result().sessionRef())) {
                    assertThat(await(original.command(CommandKey.of("work"))).commandView().orElseThrow().receipt()).isEqualTo(accepted.receipt());
                    model.result.complete(answer("after-http-close"));
                    assertThat(terminal(original, accepted.result().turnRef()).turn().progress().termination().orElseThrow().reason())
                            .isEqualTo(TurnView.Termination.Reason.COMPLETED);
                    var next = accepted(await(original.submit(SubmitRequest.text("still-open"), CommandKey.of("next"))));
                    terminal(original, next.result().turnRef());
                    assertThat(model.calls.get()).isEqualTo(2);
                }
            }
        }
    }

    @Test
    void rawCursorsCannotBeReboundToAnotherTurnSessionOrQueryFamily() throws Exception {
        HeldModel model = new HeldModel(false);
        var permissions = new AtomicReference<>(ALL);
        try (HarnessAgent agent = agent(model);
                SessionHttpServer http = server(agent, permissions);
                AgentClient client = client(http, "alice");
                model) {
            ParentScopeRef parent = ParentScopeRef.of(await(client.creationScope()).scope());
            SessionRef ref = accepted(await(client.createSession(parent, CreateSessionRequest.defaults(),
                    CommandKey.of("cursor-owner")))).result().sessionRef();
            SessionRef other = accepted(await(client.createSession(parent, CreateSessionRequest.defaults(),
                    CommandKey.of("cursor-other")))).result().sessionRef();
            try (SessionHandle handle = client.session(ref)) {
                TurnRef first = accepted(await(handle.submit(SubmitRequest.text("first"), CommandKey.of("first")))).result().turnRef();
                TurnResponse firstTerminal = terminal(handle, first);
                String token = OutputCursor.first(firstTerminal).token();
                String firstPath = "/v1/sessions/" + ref.sessionId() + "/turns/" + first.turnId();
                byte[] original = get(http, "alice", ref.scope(), firstPath + "/outputs?cursor=" + token).body();
                TurnRef second = accepted(await(handle.submit(SubmitRequest.text("second"), CommandKey.of("second")))).result().turnRef();
                terminal(handle, second);
                String secondPath = "/v1/sessions/" + ref.sessionId() + "/turns/" + second.turnId();
                String otherPath = "/v1/sessions/" + other.sessionId() + "/turns/" + first.turnId();
                assertError(get(http, "alice", ref.scope(), secondPath + "/outputs?cursor=" + token), 400, "INVALID_CURSOR");
                assertError(get(http, "alice", other.scope(), otherPath + "/outputs?cursor=" + token), 400, "INVALID_CURSOR");
                assertError(get(http, "alice", ref.scope(), firstPath + "/effects?cursor=" + token), 400, "INVALID_CURSOR");
                assertError(get(http, "alice", ref.scope(), "/v1/sessions/" + ref.sessionId() + "/events?cursor=" + token), 400, "INVALID_CURSOR");
                String altered = token.substring(0, 10) + (token.charAt(10) == 'A' ? 'B' : 'A') + token.substring(11);
                assertError(get(http, "alice", ref.scope(), firstPath + "/outputs?cursor=" + altered), 400, "INVALID_CURSOR");
                permissions.set(Set.of(SessionPrincipal.Permission.SUBMIT));
                assertError(get(http, "alice", ref.scope(), firstPath + "/outputs?cursor=" + altered), 403, "FORBIDDEN");
                permissions.set(ALL);
                var restored = get(http, "alice", ref.scope(), firstPath + "/outputs?cursor=" + token);
                assertThat(restored.statusCode()).isEqualTo(200);
                assertThat(restored.body()).isEqualTo(original);
                assertThat(model.calls.get()).isEqualTo(2);
            }
        }
    }

    @Test
    void closingAndSealingKeepOriginalKeysWhileReadPermissionCannotResubmit() throws Exception {
        HeldModel model = new HeldModel(true);
        var permissions = new AtomicReference<>(ALL);
        try (HarnessAgent agent = agent(model);
                SessionHttpServer http = server(agent, permissions);
                AgentClient client = client(http, "alice");
                model) {
            ParentScopeRef parent = ParentScopeRef.of(await(client.creationScope()).scope());
            SessionRef ref = accepted(await(client.createSession(parent, CreateSessionRequest.defaults(),
                    CommandKey.of("create")))).result().sessionRef();
            try (SessionHandle handle = client.session(ref)) {
                CommandKey submitKey = CommandKey.of("original-submit");
                var original = accepted(await(handle.submit(SubmitRequest.text("original"), submitKey)));
                assertThat(model.entered.await(10, TimeUnit.SECONDS)).isTrue();
                var closed = accepted(await(handle.closeNewWork(CommandKey.of("close"))));
                assertRejected(await(handle.submit(SubmitRequest.text("new-after-close"), CommandKey.of("after-close"))), "SESSION_NEW_WORK_CLOSED");
                var sealed = accepted(await(handle.sealCommands(CommandKey.of("seal"))));
                assertRejected(await(handle.submit(SubmitRequest.text("new-after-seal"), CommandKey.of("after-seal"))), "SESSION_SEALED");
                assertThat(accepted(await(handle.submit(SubmitRequest.text("original"), submitKey))).receipt()).isEqualTo(original.receipt());
                assertThat(accepted(await(handle.closeNewWork(CommandKey.of("close")))).receipt()).isEqualTo(closed.receipt());
                assertThat(accepted(await(handle.sealCommands(CommandKey.of("seal")))).receipt()).isEqualTo(sealed.receipt());
                permissions.set(Set.of(SessionPrincipal.Permission.READ));
                assertThat(await(handle.command(submitKey)).commandView().orElseThrow().receipt()).isEqualTo(original.receipt());
                var forbidden = await(handle.submit(SubmitRequest.text("original"), submitKey));
                assertThat(forbidden).isInstanceOf(CommandReply.AcceptanceUnconfirmed.class);
                assertThat(((CommandReply.AcceptanceUnconfirmed<?>) forbidden).errorDeclaration().orElseThrow().code()).isEqualTo("FORBIDDEN");
                assertThat(await(handle.command(CommandKey.of("after-close"))).status()).isEqualTo(CommandLookup.Status.ABSENT_AT_READ);
                assertThat(await(handle.command(CommandKey.of("after-seal"))).status()).isEqualTo(CommandLookup.Status.ABSENT_AT_READ);
                var snapshot = await(handle.snapshot());
                assertThat(snapshot.lifecycle()).isEqualTo(SessionSnapshot.Lifecycle.SEALED);
                assertThat(snapshot.collections().commands().count()).isEqualTo(3);
                assertThat(snapshot.collections().turns().count()).isEqualTo(1);
                assertThat(model.calls.get()).isEqualTo(1);
                model.result.complete(answer("work-accepted-before-boundaries"));
                assertThat(terminal(handle, original.result().turnRef()).turn().progress().termination().orElseThrow().reason())
                        .isEqualTo(TurnView.Termination.Reason.COMPLETED);
                assertThat(model.calls.get()).isEqualTo(1);
            }
        }
    }

    @Test
    void oneLocalAuthorityKeepsItsHttpDomainAfterAllListenersClose() throws Exception {
        HeldModel model = new HeldModel(false);
        try (HarnessAgent agent = agent(model); model) {
            CommandKey key = CommandKey.of("same-domain-create");
            CommandReceipt receipt;
            String scope;
            try (SessionHttpServer first = server(agent, new AtomicReference<>(ALL));
                    SessionHttpServer second = server(agent, new AtomicReference<>(ALL));
                    AgentClient firstClient = client(first, "alice");
                    AgentClient secondClient = client(second, "alice")) {
                scope = await(firstClient.creationScope()).scope();
                assertThat(await(secondClient.creationScope()).scope()).isEqualTo(scope);
                receipt = accepted(await(firstClient.createSession(ParentScopeRef.of(scope), CreateSessionRequest.defaults(), key))).receipt();
                assertThat(await(secondClient.creationCommand(CommandLookupRef.of(scope, key))).commandView().orElseThrow().receipt()).isEqualTo(receipt);
                assertDomainRejected(agent, "other-tenant", "app");
                assertDomainRejected(agent, "tenant", "other-app");
            }
            assertDomainRejected(agent, "other-tenant", "app");
            try (SessionHttpServer reopened = server(agent, new AtomicReference<>(ALL));
                    AgentClient sameDomain = client(reopened, "alice")) {
                assertThat(await(sameDomain.creationCommand(CommandLookupRef.of(scope, key))).commandView().orElseThrow().receipt()).isEqualTo(receipt);
            }
            assertThat(model.calls.get()).isZero();
        }
    }

    @Test
    void expiredParentScopeKeepsItsAuthorityDeclarationAcrossTheRealHttpClient() throws Exception {
        ParentScopeRef originalScope;
        HeldModel originalModel = new HeldModel(false);
        try (HarnessAgent original = agent(originalModel);
                SessionHttpServer http = server(original, new AtomicReference<>(ALL));
                AgentClient client = client(http, "alice");
                originalModel) {
            originalScope = ParentScopeRef.of(await(client.creationScope()).scope());
        }
        HeldModel model = new HeldModel(false);
        try (HarnessAgent replacement = agent(model);
                SessionHttpServer http = server(replacement, new AtomicReference<>(ALL));
                AgentClient client = client(http, "alice");
                model) {
            assertThat(await(client.creationScope()).scope()).isNotEqualTo(originalScope.value());
            CommandLookupRef lookup = CommandLookupRef.of(originalScope.value(), CommandKey.of("original-scope-key"));
            assertThatThrownBy(() -> await(client.creationCommand(lookup)))
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(ReadFailure.class)
                    .satisfies(failure -> {
                        ReadFailure read = (ReadFailure) failure.getCause();
                        assertThat(read.reason()).isEqualTo(ReadFailure.Reason.AUTHORITY_ERROR);
                        ErrorInfo error = read.errorDeclaration().orElseThrow();
                        assertThat(error.code()).isEqualTo("SCOPE_UNAVAILABLE");
                        assertThat(error.phase()).isEqualTo(ErrorInfo.Phase.LOOKUP);
                        assertThat(error.admissionKnowledge()).isEqualTo(ErrorInfo.AdmissionKnowledge.COVERAGE_UNAVAILABLE);
                    });
            HttpResponse<byte[]> response = HTTP.send(HttpRequest.newBuilder(
                            http.uri().resolve("/v1/session-creations/commands")).timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Bearer alice").header("CFA-Command-Scope", originalScope.value())
                    .header("Idempotency-Key", lookup.key().value()).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            assertError(response, 410, "SCOPE_UNAVAILABLE");
            assertThat(model.calls.get()).isZero();
            assertThat(originalModel.calls.get()).isZero();
        }
    }

    private static void assertDomainRejected(HarnessAgent agent, String tenant, String application) {
        assertThatThrownBy(() -> {
            try (SessionHttpServer unexpected = SessionHttpServer.localV1(agent,
                    token -> Optional.of(new SessionPrincipal(tenant, application, ALICE, OWNER, ALL)),
                    tenant, application, 0, 2, 8)) {
                throw new AssertionError("Another domain was incorrectly bound");
            }
        }).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Local authority is already bound to another HTTP domain");
    }

    private static void assertError(HttpResponse<byte[]> response, int status, String code) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(ErrorEnvelopeReader.read(response.body(), 65_536).error().code()).isEqualTo(code);
    }

    private static void assertRejected(CommandReply<?> reply, String code) {
        assertThat(reply).isInstanceOf(CommandReply.Rejected.class);
        var error = ((CommandReply.Rejected<?>) reply).error();
        assertThat(error.code()).isEqualTo(code);
        assertThat(error.admissionKnowledge()).isEqualTo(ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT);
    }

    private static HarnessAgent agent(AgentModel model) {
        return HarnessAgent.of(Agent.builder().id("local-http-v1").version("1").instructions("Answer exactly")
                .model(model).build(), AgentHarness.builder().build());
    }

    private static SessionHttpServer server(HarnessAgent agent, AtomicReference<Set<SessionPrincipal.Permission>> permissions) throws Exception {
        return SessionHttpServer.localV1(agent, token -> {
            if (!token.equals("alice") && !token.equals("bob")) {
                return Optional.empty();
            }
            return Optional.of(new SessionPrincipal("tenant", "app", actor(token), OWNER, permissions.get()));
        }, "tenant", "app", 0, 4, 32);
    }

    private static AgentClient client(SessionHttpServer http, String subject) {
        return AgentClient.open(ClientOptions.of(http.uri(), () -> subject, "local-test", subject, ClientOptions.ActorKind.SERVICE,
                Duration.ofSeconds(10), 4_194_304, 1_048_576));
    }

    private static CommandIntentInput.IntentActor actor(String subject) {
        return new CommandIntentInput.IntentActor("local-test", subject, CommandIntentInput.ActorKind.SERVICE);
    }

    private static HttpResponse<byte[]> material(SessionHttpServer http, String token, String scope, String digest) throws Exception {
        return get(http, token, scope, "/v1/materials/" + digest);
    }

    private static HttpResponse<byte[]> get(SessionHttpServer http, String token, String scope, String path) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(http.uri().resolve(path)).timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + token).header("CFA-Command-Scope", scope).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static <R extends CommandReceipt.Result> CommandReply.Accepted<R> accepted(CommandReply<R> reply) {
        assertThat(reply).isInstanceOf(CommandReply.Accepted.class);
        return (CommandReply.Accepted<R>) reply;
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private static TurnResponse terminal(SessionHandle handle, TurnRef ref) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            TurnResponse value = await(handle.turn(ref));
            if (value.turn().progress().state() == TurnView.Progress.State.TERMINAL) {
                return value;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Local Turn did not settle");
    }

    private static ModelResponse answer(String text) {
        return ModelResponse.completed(AgentMessage.assistant(MessageId.of(UUID.randomUUID().toString()), text, List.of()));
    }

    private static final class HeldModel implements AgentModel, AutoCloseable {
        final AtomicInteger calls = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1);
        final CompletableFuture<ModelResponse> result = new CompletableFuture<>();
        private final boolean hold;

        HeldModel(boolean hold) {
            this.hold = hold;
        }

        @Override
        public void close() {
            result.complete(answer("release"));
        }

        @Override
        public String id() {
            return "local-http-fixture";
        }

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.toolCallingModel();
        }

        @Override
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> events) {
            int call = calls.incrementAndGet();
            entered.countDown();
            return hold && call == 1 ? result : CompletableFuture.completedFuture(answer("local-" + call));
        }
    }
}
