package io.github.ohyusu.longo.client;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import com.sun.net.httpserver.HttpHandler;
import java.io.IOException;
import java.util.function.Supplier;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.CommandReceiptCodec;
import io.github.ohyusu.longo.api.wire.PublicContentCodec;
import io.github.ohyusu.longo.api.wire.SessionObservationCodec;
import io.github.ohyusu.longo.protocol.decode.CommandReceiptReader;
import io.github.ohyusu.longo.protocol.decode.ObservationReader;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class AgentClientContractTest {
    private static final SessionRef SESSION = SessionRef.of("child-scope", "session-1");
    private static final TurnRef TURN = TurnRef.of(SESSION, "turn-1");
    private static final CommandIntentInput.IntentActor ACTOR =
            new CommandIntentInput.IntentActor("issuer", "alice", CommandIntentInput.ActorKind.HUMAN);
    private static final String CUT =
            "{\"scope\":\"child-scope\",\"revision\":\"8\",\"viewRef\":\"view-1\","
            + "\"observedAt\":\"2026-10-25T00:00:00.000000Z\"}";

    @Test
    void recognizesMixedCaseHttpsSchemeForRemoteAuthorities() {
        URI https = URI.create("HtTpS://agent.example");
        assertThat(SessionHttpTransport.checkedAuthority(https)).isEqualTo(https);
        assertThatThrownBy(() -> SessionHttpTransport.checkedAuthority(URI.create("HtTp://agent.example")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void readsSessionThroughMixedCaseLoopbackAuthority() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("localhost", 0), 8);
        server.createContext("/v1/sessions/session-1/turns/turn-1", exchange ->
                respond(exchange, 200, bytes(turnJson("RUNNING"))));
        server.start();
        URI authority = URI.create("HtTp://LoCaLhOsT:" + server.getAddress().getPort());
        try (AgentClient client = AgentClient.open(ClientOptions.of(authority, () -> "credential",
                "issuer", "alice", ClientOptions.ActorKind.HUMAN, Duration.ofSeconds(5), 4096, 4096));
                SessionHandle handle = client.session(SESSION)) {
            TurnRef turn = TurnRef.of(SESSION, "turn-1");
            assertThat(await(handle.turn(turn)).turn().turnRef()).isEqualTo(turn);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void updateReceiptMustMatchTheRequestedRevisionOverridesAndResets() throws Exception {
        var key = CommandKey.of("update-original");
        var request = new UpdateSessionRequest(1, OptionalLong.of(2), OptionalLong.empty(),
                OptionalLong.empty(), OptionalLong.empty(), Set.of(UpdateSessionRequest.Field.MAX_TOOL_CALLS));
        var intent = new CommandIntentInput.UpdateSession(SESSION, ACTOR, request, Optional.empty());
        var fingerprint = IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, CommandIntentCodec.encode(intent).digest());
        var template = CommandReceiptReader.readAccepted(accepted());
        var profile = EffectiveProfile.withSessionUpdates(template.effectiveProfile(), 4);
        var command = template.commandRef();
        var ceiling = RunLimits.builder().maxProviderTurns(8).maxToolCalls(6).maxInputMessages(12).build();
        var applied = ceiling.toBuilder().maxProviderTurns(2).maxInputMessages(4).build();
        var body = new AtomicReference<byte[]>();
        var attempts = new AtomicInteger();
        HttpServer server = server(exchange -> {
            attempts.incrementAndGet();
            respond(exchange, 202, body.get());
        });
        try (AgentClient client = client(server, () -> "credential"); SessionHandle handle = client.session(SESSION)) {
            for (var candidate : List.of(
                    new UpdateResult(2, applied, true),
                    new UpdateResult(3, applied, false),
                    new UpdateResult(2, applied.toBuilder().maxProviderTurns(3).build(), false),
                    new UpdateResult(2, applied.toBuilder().maxToolCalls(1).build(), false))) {
                var configuration = SessionConfiguration.of(SESSION, candidate.revision(), Optional.of(command),
                        Optional.of("sha256:" + "b".repeat(64)), 9, candidate.limits(), ceiling);
                var receipt = CommandReceipt.of(command, CommandReceipt.Kind.UPDATE_SESSION, fingerprint, 9,
                        template.acceptedAt(), profile, CommandReceipt.SessionUpdated.of(configuration));
                body.set(CommandReceiptCodec.encodeAccepted(receipt).bytes());

                var reply = await(handle.updateSession(request, key));
                if (candidate.matches()) {
                    assertThat(reply).isInstanceOf(CommandReply.Accepted.class);
                } else {
                    assertThat(reply).isInstanceOfSatisfying(CommandReply.AcceptanceUnconfirmed.class,
                            unknown -> assertThat(unknown.reason()).isEqualTo(CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY));
                }
                assertThat(reply.lookupRef()).isEqualTo(CommandLookupRef.of(SESSION.scope(), key));
            }
            assertThat(attempts).hasValue(4);
        } finally {
            server.stop(0);
        }
    }

    private record UpdateResult(long revision, RunLimits limits, boolean matches) {}

    @ParameterizedTest
    @CsvSource({
            "12, true, true",
            "12, false, false",
            "4, true, false"
    })
    void firstUpdateReceiptMustDeriveFromTheInitialConfiguration(
            int returnedInputMessages, boolean initialPredecessor, boolean matches) throws Exception {
        var key = CommandKey.of("first-update");
        var request = new UpdateSessionRequest(0, OptionalLong.of(2), OptionalLong.empty(),
                OptionalLong.empty(), OptionalLong.empty(), Set.of());
        var intent = new CommandIntentInput.UpdateSession(SESSION, ACTOR, request, Optional.empty());
        var fingerprint = IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, CommandIntentCodec.encode(intent).digest());
        var template = CommandReceiptReader.readAccepted(accepted());
        var ceiling = RunLimits.builder().maxProviderTurns(8).maxInputMessages(12).build();
        var initial = SessionConfiguration.initial(SESSION, ceiling);
        var limits = ceiling.toBuilder().maxProviderTurns(2).maxInputMessages(returnedInputMessages).build();
        var configuration = SessionConfiguration.of(SESSION, 1, Optional.of(template.commandRef()),
                Optional.of(initialPredecessor ? initial.digest() : "sha256:" + "b".repeat(64)), 9, limits, ceiling);
        var receipt = CommandReceipt.of(template.commandRef(), CommandReceipt.Kind.UPDATE_SESSION, fingerprint, 9,
                template.acceptedAt(), EffectiveProfile.withSessionUpdates(template.effectiveProfile(), 4),
                CommandReceipt.SessionUpdated.of(configuration));
        var attempts = new AtomicInteger();
        HttpServer server = server(exchange -> {
            attempts.incrementAndGet();
            respond(exchange, 202, CommandReceiptCodec.encodeAccepted(receipt).bytes());
        });
        try (AgentClient client = client(server, () -> "credential"); SessionHandle handle = client.session(SESSION)) {
            var reply = await(handle.updateSession(request, key));
            if (matches) {
                assertThat(reply).isInstanceOf(CommandReply.Accepted.class);
            } else {
                assertThat(reply).isInstanceOfSatisfying(CommandReply.AcceptanceUnconfirmed.class,
                        unknown -> assertThat(unknown.reason()).isEqualTo(CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY));
            }
            assertThat(reply.lookupRef()).isEqualTo(CommandLookupRef.of(SESSION.scope(), key));
            assertThat(attempts).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @CsvSource({"410, CURSOR_EXPIRED", "409, CURSOR_GAP", "409, VIEW_CHANGED"})
    void restoringAnUnavailableCursorReportsTheOriginalErrorWithoutSkippingEvents(int status, String code)
            throws Exception {
        var requests = new java.util.concurrent.CopyOnWriteArrayList<String>();
        HttpServer server = server(exchange -> {
            requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            respond(exchange, status, bytes(error(code, "OBSERVE", "UNDETERMINED")));
        });
        try (AgentClient client = client(server, () -> "credential"); SessionHandle handle = client.session(SESSION)) {
            EventCursor cursor = EventCursor.restore(SESSION, "view-1", "original-token", OptionalLong.of(7));
            assertThatThrownBy(() -> await(handle.events(cursor, PageReadLimits.maximum())))
                    .hasCauseInstanceOf(ReadFailure.class)
                    .satisfies(failure -> {
                        ReadFailure read = (ReadFailure) failure.getCause();
                        assertThat(read.reason()).isEqualTo(ReadFailure.Reason.AUTHORITY_ERROR);
                        assertThat(read.errorDeclaration().orElseThrow().code()).isEqualTo(code);
                    });
            assertThat(requests).containsExactly("GET /v1/sessions/session-1/events?cursor=original-token");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void restoredCursorPreservesSessionViewAndCoverageAndRejectsMalformedFields() {
        EventCursor saved = EventCursor.restore(SESSION, "view-1", "original-token", OptionalLong.of(7));
        ReadCut cut = ReadCut.of(SESSION.scope(), 12, "view-1", Instant.EPOCH);
        assertThatThrownBy(() -> saved.requirePage(EventPage.of(SessionRef.of(SESSION.scope(), "other"), "view-1",
                cut, List.of(), "next", 8))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> saved.requirePage(EventPage.of(SESSION, "other-view",
                ReadCut.of(SESSION.scope(), 12, "other-view", Instant.EPOCH), List.of(), "next", 8)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> saved.requirePage(EventPage.of(SESSION, "view-1", cut, List.of(), "next", 6)))
                .isInstanceOf(IllegalArgumentException.class);
        SessionEvent duplicated = SessionEvent.of(7, 12, SessionEvent.Kind.SESSION_BOUNDARY,
                SessionEvent.Subject.session(SESSION), "observed");
        assertThatThrownBy(() -> saved.requirePage(EventPage.of(SESSION, "view-1", cut, List.of(duplicated), "next", 8)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EventCursor.restore(SESSION, "bad view", "token", OptionalLong.empty()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EventCursor.restore(SESSION, "view-1", "", OptionalLong.empty()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> EventCursor.restore(SESSION, "view-1", "token", OptionalLong.of(-1)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void typedCommandPreservesOriginalIdentityAndKnownReceiptSurvivesReadFailure() throws Exception {
        byte[] accepted = accepted();
        AtomicReference<String> credential = new AtomicReference<>("first");
        AtomicReference<String> authorization = new AtomicReference<>();
        AtomicInteger posts = new AtomicInteger();
        HttpServer server = server(exchange -> {
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            if (exchange.getRequestMethod().equals("POST")) {
                posts.incrementAndGet();
                assertThat(exchange.getRequestHeaders().getFirst("Idempotency-Key")).isEqualTo("original-key");
                assertThat(exchange.getRequestHeaders().getFirst("CFA-Command-Scope")).isEqualTo(SESSION.scope());
                respond(exchange, 202, accepted);
            } else {
                respond(exchange, 200, bytes("{\"apiVersion\":\"1\",\"unknownRequiredState\":true}"));
            }
        });
        try (AgentClient client = client(server, credential::get)) {
            var handle = client.session(SESSION);
            var reply = await(handle.submit(SubmitRequest.text("hello"), CommandKey.of("original-key")));
            assertThat(reply).isInstanceOf(CommandReply.Accepted.class);
            var original = ((CommandReply.Accepted<?>) reply).receipt();
            byte[] originalBytes = CommandReceiptCodec.encode(original).bytes();
            credential.set("rotated");
            assertThatThrownBy(() -> await(handle.snapshot()))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(ReadFailure.class);
            assertThat(authorization).hasValue("Bearer rotated");
            assertThat(CommandReceiptCodec.encode(((CommandReply.Accepted<?>) reply).receipt()).bytes()).isEqualTo(
                    originalBytes);
            assertThat(posts).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void commandErrorRequiresKnownMatrixMatchingStatusAndRetainsLookupOnUncertainty() throws Exception {
        AtomicInteger status = new AtomicInteger(409);
        AtomicReference<String> response =
                new AtomicReference<>(error("PRECONDITION_FAILED", "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT"));
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = server(exchange -> {
            requests.incrementAndGet();
            respond(exchange, status.get(), bytes(response.get()));
        });
        try (AgentClient client = client(server, () -> "credential")) {
            SessionHandle handle = client.session(SESSION);
            CommandKey key = CommandKey.of("original-key");
            assertThat(await(handle.submit(SubmitRequest.text("hello"), key))).isInstanceOf(CommandReply.Rejected.class);
            status.set(503);
            var wrongStatus = await(handle.submit(SubmitRequest.text("hello"), key));
            assertThat(wrongStatus).isInstanceOf(CommandReply.AcceptanceUnconfirmed.class);
            assertThat(wrongStatus.lookupRef()).isEqualTo(CommandLookupRef.of(SESSION.scope(), key));
            status.set(409);
            response.set(error("FUTURE_RULE", "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT"));
            assertThat(await(handle.submit(SubmitRequest.text("hello"), key)))
                .isInstanceOf(CommandReply.AcceptanceUnconfirmed.class);
            response.set(error("PRECONDITION_FAILED", "UNKNOWN", "UNDETERMINED"));
            assertThat(await(handle.submit(SubmitRequest.text("hello"), key)))
                .isInstanceOf(CommandReply.AcceptanceUnconfirmed.class);
            assertThat(requests).hasValue(4);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void closedParentRejectsBothCreationRoutesWhileSealedSessionDoesNotExplainCreate() throws Exception {
        var code = new AtomicReference<>("SESSION_NEW_WORK_CLOSED");
        HttpServer server = server(exchange -> respond(exchange, 409,
                bytes(error(code.get(), "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT"))));
        try (var client = client(server, () -> "credential")) {
            var parent = ParentScopeRef.of("creation-scope");
            var request = CreateSessionRequest.defaults();
            var createKey = CommandKey.of("create");
            var forkKey = CommandKey.of("fork");
            var fork = new ForkSessionRequest(SESSION, new ForkSessionRequest.Prefix(7), request);
            var created = await(client.createSession(parent, request, createKey));
            var forked = await(client.forkSession(parent, fork, forkKey));
            assertThat(created).isInstanceOf(CommandReply.Rejected.class);
            assertThat(created.lookupRef()).isEqualTo(client.creationLookup(parent, createKey));
            assertThat(forked).isInstanceOf(CommandReply.Rejected.class);
            assertThat(forked.lookupRef()).isEqualTo(client.creationLookup(parent, forkKey));
            code.set("SESSION_SEALED");
            var unknown = await(client.createSession(parent, request, createKey));
            assertThat(unknown).isInstanceOf(CommandReply.AcceptanceUnconfirmed.class);
            assertThat(unknown.lookupRef()).isEqualTo(created.lookupRef());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectionForAnotherOperationPreservesTheLookupAndRemainsUnconfirmed() throws Exception {
        AtomicReference<String> code = new AtomicReference<>();
        HttpServer server = server(exchange -> respond(exchange, 409,
                bytes(error(code.get(), "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT"))));
        try (var client = client(server, () -> "credential")) {
            var session = client.session(SESSION);
            for (String unrelated : List.of("INTERACTION_ALREADY_DECIDED", "INTERACTION_REVISION_CONFLICT",
                    "INTERACTION_PREPARED_CALL_MISMATCH", "ALREADY_RELEASED", "ALREADY_NEW_WORK_CLOSED",
                    "ALREADY_SEALED", "TARGET_TERMINAL", "TARGET_NOT_ACTIONABLE")) {
                code.set(unrelated);
                var key = CommandKey.of("original-" + unrelated);
                var reply = await(session.submit(SubmitRequest.text("hello"), key));
                assertThat(reply).isInstanceOf(CommandReply.AcceptanceUnconfirmed.class);
                var unknown = (CommandReply.AcceptanceUnconfirmed<?>) reply;
                assertThat(unknown.lookupRef()).isEqualTo(CommandLookupRef.of(SESSION.scope(), key));
                assertThat(unknown.reason()).isEqualTo(CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY);
                assertThat(unknown.errorDeclaration().orElseThrow().code()).isEqualTo(unrelated);
            }
            code.set("INTERACTION_PREPARED_CALL_MISMATCH");
            var interaction = InteractionRef.of(TURN, "interaction-1");
            assertThat(await(session.respond(interaction, RespondRequest.reject(1, "denied"), CommandKey.of("decline"))))
                    .isInstanceOf(CommandReply.AcceptanceUnconfirmed.class);
            code.set("SESSION_SEALED");
            assertThat(await(session.submit(SubmitRequest.text("hello"), CommandKey.of("sealed"))))
                    .isInstanceOf(CommandReply.Rejected.class);
            code.set("ALREADY_SEALED");
            assertThat(await(session.sealCommands(CommandKey.of("seal")))).isInstanceOf(CommandReply.Rejected.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void interactionRejectionsStayDefinitiveAndRetainTheOriginalLookup() throws Exception {
        AtomicInteger status = new AtomicInteger(409);
        AtomicReference<String> response = new AtomicReference<>();
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = server(exchange -> {
            requests.incrementAndGet();
            respond(exchange, status.get(), bytes(response.get()));
        });
        try (AgentClient client = client(server, () -> "credential")) {
            SessionHandle handle = client.session(SESSION);
            InteractionRef interaction = InteractionRef.of(TURN, "interaction-1");
            RespondRequest decision = RespondRequest.approve(1, "sha256:" + "1".repeat(64));
            for (String code :
                    List.of("INTERACTION_ALREADY_DECIDED", "INTERACTION_REVISION_CONFLICT",
                            "INTERACTION_PREPARED_CALL_MISMATCH")) {
                CommandKey key = CommandKey.of("original-" + code);
                response.set(error(code, "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT"));
                status.set(409);
                var reply = await(handle.respond(interaction, decision, key));
                assertThat(reply).isInstanceOf(CommandReply.Rejected.class);
                var rejected = (CommandReply.Rejected<?>) reply;
                assertThat(rejected.error().code()).isEqualTo(code);
                assertThat(rejected.error().admissionKnowledge())
                    .isEqualTo(
                            ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT);
                assertThat(reply.lookupRef()).isEqualTo(CommandLookupRef.of(SESSION.scope(), key));
                status.set(503);
                var inconsistent = await(handle.respond(interaction, decision, key));
                assertThat(inconsistent).isInstanceOf(CommandReply.AcceptanceUnconfirmed.class);
                assertThat(inconsistent.lookupRef()).isEqualTo(reply.lookupRef());
            }
            assertThat(requests).hasValue(6);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void readErrorsVerifyStatusCodeAndReadPhaseWithoutChangingAdmissionKnowledge() throws Exception {
        AtomicInteger status = new AtomicInteger(422);
        AtomicReference<String> body =
                new AtomicReference<>(error("OBSERVATION_UNAVAILABLE", "OBSERVE", "UNDETERMINED"));
        HttpServer server = server(exchange -> respond(exchange, status.get(), bytes(body.get())));
        try (AgentClient client = client(server, () -> "credential")) {
            SessionHandle handle = client.session(SESSION);
            assertReadReason(handle.snapshot(), ReadFailure.Reason.AUTHORITY_ERROR);
            status.set(503);
            assertReadReason(handle.snapshot(), ReadFailure.Reason.AUTHORITY_ERROR);
            status.set(409);
            assertReadReason(handle.snapshot(), ReadFailure.Reason.INVALID_REPLY);
            body.set(error("PRECONDITION_FAILED", "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT"));
            assertReadReason(handle.snapshot(), ReadFailure.Reason.INVALID_REPLY);
            body.set(error("FUTURE_OBSERVATION", "OBSERVE", "UNDETERMINED"));
            assertReadReason(handle.snapshot(), ReadFailure.Reason.INVALID_REPLY);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void earlyServiceRejectionDoesNotTurnLateOrContradictoryFailureIntoNonAdmission() throws Exception {
        AtomicInteger status = new AtomicInteger(503);
        AtomicReference<String> response =
                new AtomicReference<>(error("SERVICE_UNAVAILABLE", "ADMIT", "NOT_ACCEPTED_THIS_ATTEMPT"));
        AtomicInteger requests = new AtomicInteger();
        HttpServer server = server(exchange -> {
            requests.incrementAndGet();
            respond(exchange, status.get(), bytes(response.get()));
        });
        try (AgentClient client = client(server, () -> "credential")) {
            var handle = client.session(SESSION);
            var key = CommandKey.of("original-key");
            var lookup = CommandLookupRef.of(SESSION.scope(), key);
            var initial = await(handle.submit(SubmitRequest.text("hello"), key));
            assertThat(initial).isInstanceOf(CommandReply.Rejected.class);
            assertThat(initial.lookupRef()).isEqualTo(lookup);
            var declared = ((CommandReply.Rejected<?>) initial).error();
            assertThat(declared.code()).isEqualTo("SERVICE_UNAVAILABLE");
            assertThat(declared.admissionKnowledge())
                .isEqualTo(
                        ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT);

            status.set(500);
            var wrongStatus = await(handle.submit(SubmitRequest.text("hello"), key));
            assertThat(wrongStatus).isInstanceOf(CommandReply.AcceptanceUnconfirmed.class);
            assertThat(wrongStatus.lookupRef()).isEqualTo(lookup);
            status.set(503);
            for (String body :
                    List.of(error("SERVICE_UNAVAILABLE", "COMMIT", "NOT_ACCEPTED_THIS_ATTEMPT"),
                            error("SERVICE_UNAVAILABLE", "UNKNOWN", "UNDETERMINED"),
                            error("SERVICE_UNAVAILABLE", "ADMIT", "UNDETERMINED"))) {
                response.set(body);
                var invalid = await(handle.submit(SubmitRequest.text("hello"), key));
                assertThat(invalid).isInstanceOf(CommandReply.AcceptanceUnconfirmed.class);
                assertThat(invalid.lookupRef()).isEqualTo(lookup);
            }
            response.set(error("INTERNAL_ERROR", "UNKNOWN", "UNDETERMINED"));
            var late = await(handle.submit(SubmitRequest.text("hello"), key));
            assertThat(late).isInstanceOf(CommandReply.AcceptanceUnconfirmed.class);
            assertThat(late.lookupRef()).isEqualTo(lookup);
            assertThat(((CommandReply.AcceptanceUnconfirmed<?>) late).reason())
                .isEqualTo(CommandReply.AcceptanceUnconfirmed.Reason.AUTHORITY_UNDETERMINED);
            assertThat(requests).hasValue(6);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void cancellingReturnedWaitAndClosingHandleDoesNotCancelIssuedCommand() throws Exception {
        byte[] accepted = accepted();
        CountDownLatch received = new CountDownLatch(1), release = new CountDownLatch(1), committed =
                new CountDownLatch(1);
        AtomicInteger posts = new AtomicInteger();
        HttpServer server = server(exchange -> {
            posts.incrementAndGet();
            received.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("release not signalled");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
            committed.countDown();
            respond(exchange, 202, accepted);
        });
        try (AgentClient client = client(server, () -> "credential")) {
            SessionHandle handle = client.session(SESSION);
            var consumer =
                    handle.submit(SubmitRequest.text("hello"), CommandKey.of("original-key")).toCompletableFuture();
            assertThat(received.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(consumer.cancel(true)).isTrue();
            handle.close();
            client.close();
            release.countDown();
            assertThat(committed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(consumer).isCancelled();
            assertThat(posts).hasValue(1);
            assertThatThrownBy(() -> handle.cancelTurn(TURN, CommandKey.of("cancel"))).isInstanceOf(ReadFailure.class);
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void completeTargetMismatchIsRejectedBeforeAnyRequestAndUnknownTurnStateFailsRead() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AtomicReference<String> body = new AtomicReference<>(turnJson("RUNNING"));
        HttpServer server = server(exchange -> {
            calls.incrementAndGet();
            respond(exchange, 200, bytes(body.get()));
        });
        try (AgentClient client = client(server, () -> "credential")) {
            SessionHandle handle = client.session(SESSION);
            assertThatThrownBy(() -> handle.turn(TurnRef.of(SessionRef.of("another-scope", "session-1"), "turn-1")))
                .isInstanceOf(IllegalArgumentException.class);
            assertThat(calls).hasValue(0);
            assertThat(await(handle.turn(TURN)).turn().turnRef()).isEqualTo(TURN);
            body.set(turnJson("FUTURE_SUCCESS"));
            assertThatThrownBy(() -> await(handle.turn(TURN)))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(ReadFailure.class);
            body.set(turnJson("RUNNING").replace("turn-1", "other-turn"));
            assertThatThrownBy(() -> await(handle.turn(TURN)))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(ReadFailure.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void fixedCollectionAcceptsSamePrefixObservationTimeAndRejectsNewerCutOrWrongCollection() throws Exception {
        TurnResponse turn = ObservationReader.turn(bytes(turnJson("RUNNING")));
        OutputCursor cursor = OutputCursor.first(turn);
        String matching = "{\"apiVersion\":\"1\",\"collectionRef\":\"outputs-1\",\"readCut\":"
                + CUT.replace("00:00:00.000000", "00:00:01.000000") + ",\"items\":[]}";
        AtomicReference<String> body = new AtomicReference<>(matching);
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = server(exchange -> {
            calls.incrementAndGet();
            assertThat(exchange.getRequestURI().getRawQuery()).isEqualTo("cursor=outputs-1");
            respond(exchange, 200, bytes(body.get()));
        });
        try (AgentClient client = client(server, () -> "credential")) {
            SessionHandle handle = client.session(SESSION);
            assertThat(await(handle.outputs(cursor, PageReadLimits.maximum())).items()).isEmpty();
            body.set(matching.replace("\"revision\":\"8\"", "\"revision\":\"9\""));
            assertThatThrownBy(() -> await(handle.outputs(cursor, PageReadLimits.maximum())))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(ReadFailure.class);
            body.set(matching.replace("outputs-1", "other-outputs"));
            assertThatThrownBy(() -> await(handle.outputs(cursor, PageReadLimits.maximum())))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(ReadFailure.class);
            assertThat(calls).hasValue(3);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void itemLimitCanBeRaisedOnTheOriginalOutputAndEffectCursors() throws Exception {
        var turn = ObservationReader.turn(bytes(turnJson("RUNNING")
                .replace("\"count\":\"0\"", "\"count\":\"2\"")
                .replace("\"unknown\":\"0\"", "\"unknown\":\"2\"")));
        var ids = List.of("first", "second");
        var outputs = OutputPage.of("outputs-1", turn.readCut(), ids.stream()
                .map(id -> OutputRef.of(id, OutputRef.Kind.MESSAGE, "sha256:" + "a".repeat(64), 1, "application/json"))
                .toList(), Optional.empty());
        var effects = EffectPage.of("effects-1", turn.readCut(), ids.stream()
                .map(id -> EffectObservation.of(OperationRef.of(SESSION.scope(), id), 8, EffectObservation.EffectKind.WRITE,
                        EffectObservation.EffectKnowledge.UNKNOWN, EffectObservation.DispatchKnowledge.MAY_HAVE_DISPATCHED,
                        List.of())).toList(), Optional.empty());
        var replies = java.util.Map.of("cursor=outputs-1", SessionObservationCodec.encode(outputs).bytes(),
                "cursor=effects-1", SessionObservationCodec.encode(effects).bytes());
        HttpServer server = server(exchange -> respond(exchange, 200, replies.get(exchange.getRequestURI().getRawQuery())));
        try (AgentClient client = client(server, () -> "credential"); SessionHandle handle = client.session(SESSION)) {
            var outputCursor = OutputCursor.first(turn);
            var effectCursor = EffectCursor.first(turn);
            var one = PageReadLimits.of(1, 65_536);
            var two = PageReadLimits.of(2, one.maxBytes());
            assertReadReason(handle.outputs(outputCursor, one), ReadFailure.Reason.ITEM_LIMIT);
            assertReadReason(handle.effects(effectCursor, one), ReadFailure.Reason.ITEM_LIMIT);
            assertThat(await(handle.outputs(outputCursor, two))).isEqualTo(outputs);
            assertThat(await(handle.effects(effectCursor, two))).isEqualTo(effects);
        } finally {
            server.stop(0);
        }
    }

    @ParameterizedTest
    @CsvSource({"another-scope, 9223372036854775807, true", "child-scope, 9, false"})
    void effectPageRevisionIsComparedOnlyWithinTheRequestedAuthority(String scope, long revision, boolean accepted) throws Exception {
        TurnResponse turn = ObservationReader.turn(bytes(turnJson("RUNNING").replace("\"unknown\":\"0\"", "\"unknown\":\"1\"")));
        EffectCursor cursor = EffectCursor.first(turn);
        String matching = "{\"apiVersion\":\"1\",\"collectionRef\":\"effects-1\",\"readCut\":" + CUT
                + ",\"items\":[{\"operationRef\":{\"scope\":\"child-scope\",\"operationId\":\"operation\"},\"revision\":\"8\","
                + "\"effectKind\":\"WRITE\",\"effectKnowledge\":\"UNKNOWN\",\"dispatchKnowledge\":\"MAY_HAVE_DISPATCHED\",\"evidenceRefs\":[]}]}";
        AtomicReference<String> body = new AtomicReference<>(matching);
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = server(exchange -> {
            calls.incrementAndGet();
            assertThat(exchange.getRequestURI().getRawQuery()).isEqualTo("cursor=effects-1");
            respond(exchange, 200, bytes(body.get()));
        });
        try (AgentClient client = client(server, () -> "credential")) {
            SessionHandle handle = client.session(SESSION);
            assertThat(await(handle.effects(cursor, PageReadLimits.maximum())).items()).hasSize(1);
            String reply = matching.replace("\"operationRef\":{\"scope\":\"child-scope\"",
                    "\"operationRef\":{\"scope\":\"" + scope + "\"")
                    .replace("\"operationId\":\"operation\"},\"revision\":\"8\"",
                            "\"operationId\":\"operation\"},\"revision\":\"" + revision + "\"");
            assertThat(reply).isNotEqualTo(matching);
            body.set(reply);
            if (accepted) {
                var item = await(handle.effects(cursor, PageReadLimits.maximum())).items().get(0);
                assertThat(item.operationRef().scope()).isEqualTo(scope);
                assertThat(item.revision()).isEqualTo(revision);
            } else {
                assertReadReason(handle.effects(cursor, PageReadLimits.maximum()), ReadFailure.Reason.INVALID_REPLY);
            }
            assertThat(calls).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void contentUsesDeclaredKindExplicitByteBoundAndDigestWithoutFetchingLocator() throws Exception {
        var material = PublicContentCodec.messagePayload(List.of(MessageContent.text("original")));
        AtomicReference<byte[]> body = new AtomicReference<>(material.bytes());
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = server(exchange -> {
            calls.incrementAndGet();
            respond(exchange, 200, body.get());
        });
        try (AgentClient client = client(server, () -> "credential")) {
            SessionHandle handle = client.session(SESSION);
            var ref = PublicMaterialRef.of(material.digest(), PublicMaterialRef.Kind.MESSAGE, material.byteLength());
            assertThatThrownBy(() -> await(handle.content(ref, ContentReadOptions.of(material.byteLength() - 1))))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(ReadFailure.class);
            assertThat(calls).hasValue(0);
            PublicContent value = await(handle.content(ref, ContentReadOptions.of(material.byteLength())));
            assertThat(((PublicContent.Message) value).content()).containsExactly(MessageContent.text("original"));
            // A digest-only prepared view has no declared byte length. Actual bytes still require the exact digest/schema.
            var digestOnly = PublicMaterialRef.of(material.digest(), PublicMaterialRef.Kind.MESSAGE);
            assertThat(await(handle.content(digestOnly, ContentReadOptions.of(material.byteLength()))))
                .isInstanceOf(PublicContent.Message.class);
            body.set(PublicContentCodec.messagePayload(List.of(MessageContent.text("changed!"))).bytes());
            assertThatThrownBy(() -> await(handle.content(ref, ContentReadOptions.of(1024))))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(ReadFailure.class);
            assertThat(calls).hasValue(3);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void effectEvidenceContentIsTypedAndBoundedWithoutFollowingItsSources() throws Exception {
        var evidence = EffectEvidence.of(OperationRef.of(SESSION.scope(), "operation-1"),
                EffectObservation.EffectKind.WRITE, EffectObservation.EffectKnowledge.APPLIED,
                EffectObservation.DispatchKnowledge.ACKNOWLEDGED, EffectEvidence.Basis.TARGET_RECEIPT,
                List.of("sha256:" + "a".repeat(64)), Instant.parse("2026-10-25T00:00:00.000000Z"));
        var material = PublicContentCodec.effectEvidence(evidence);
        AtomicReference<byte[]> body = new AtomicReference<>(material.bytes());
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = server(exchange -> {
            calls.incrementAndGet();
            respond(exchange, 200, body.get());
        });
        try (AgentClient client = client(server, () -> "credential")) {
            var handle = client.session(SESSION);
            var ref =
                    PublicMaterialRef.of(material.digest(), PublicMaterialRef.Kind.EFFECT_EVIDENCE,
                            material.byteLength());
            var content = await(handle.content(ref, ContentReadOptions.of(65536)));
            assertThat(content).isInstanceOf(PublicContent.EffectEvidence.class);
            assertThat(((PublicContent.EffectEvidence) content).evidence()).isEqualTo(evidence);
            assertThat(calls).hasValue(1);
            assertReadReason(handle.content(PublicMaterialRef.of(material.digest(),
                                    PublicMaterialRef.Kind.EFFECT_EVIDENCE, 16385), ContentReadOptions.of(65536)),
                    ReadFailure.Reason.BYTE_LIMIT);
            assertThat(calls).hasValue(1);
            body.set(PublicContentCodec.messagePayload(List.of(MessageContent.text("wrong kind"))).bytes());
            assertThatThrownBy(() -> await(handle.content(ref, ContentReadOptions.of(65536))))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(ReadFailure.class);
            assertThat(calls).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    private static void assertReadReason(CompletionStage<?> stage, ReadFailure.Reason expected) {
        assertThatThrownBy(() -> await(stage))
            .isInstanceOfSatisfying(ExecutionException.class, failure -> assertThat(((ReadFailure) failure.getCause())
                .reason())
                .isEqualTo(expected));
    }

    private static String turnJson(String state) {
        return "{\"apiVersion\":\"1\",\"readCut\":" + CUT + ",\"turn\":{"
                + "\"turnRef\":{\"sessionRef\":{\"scope\":\"child-scope\",\"sessionId\":\"session-1\"},\"turnId\":\"turn-1\"},"
                + "\"submitCommandRef\":{\"scope\":\"child-scope\",\"commandId\":\"command-1\"},\"revision\":\"7\",\"acceptedAt\":\"2026-10-25T00:00:00.000000Z\","
                + "\"binding\":{\"kind\":\"BOUND\",\"boundAt\":\"2026-10-25T00:00:00.000000Z\",\"historyHead\":\"0\",\"executionRef\":{\"kind\":\"CF_DURABLE\",\"runId\":\"run-1\"}},"
                + "\"progress\":{\"state\":\"" + state
                + "\"},\"outputs\":{\"count\":\"0\",\"collectionRef\":\"outputs-1\"},"
                + "\"effects\":{\"coverage\":\"PARTIAL\",\"knownApplied\":\"0\",\"knownNotApplied\":\"0\",\"unknown\":\"0\",\"pending\":\"0\",\"collectionRef\":\"effects-1\"},"
                + "\"verification\":{\"state\":\"NOT_REQUESTED\"},\"delivery\":{\"state\":\"NOT_REQUESTED\"}}}";
    }

    private static byte[] accepted() throws Exception {
        var intent = new CommandIntentInput.Submit(SESSION, ACTOR,
                new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(List.of(MessageContent.text(
                                        "hello")), Optional.empty()), Optional.empty(), OptionalLong.empty(),
                        Optional.empty()), Optional.empty());
        try (var input = AgentClientContractTest.class.getResourceAsStream("/submit-accepted.json")) {
            return bytes(new String(input.readAllBytes(), StandardCharsets.UTF_8)
                .replace("sha256:" + "a".repeat(64), CommandIntentCodec.encode(intent).digest()));
        }
    }

    private static String error(String code, String phase, String knowledge) {
        return "{\"apiVersion\":\"1\",\"reply\":\"error\",\"error\":{\"code\":\"" + code + "\",\"phase\":\"" + phase
                + "\",\"admissionKnowledge\":\"" + knowledge + "\",\"recovery\":[]}}";
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static <T> T await(CompletionStage<T> stage) throws Exception {
        return stage.toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static HttpServer server(HttpHandler handler) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", handler);
        server.start();
        return server;
    }

    private static void respond(HttpExchange exchange, int status, byte[] bytes) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static AgentClient client(HttpServer server, Supplier<String> credentials) {
        return AgentClient.open(ClientOptions.of(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                credentials, "issuer", "alice", ClientOptions.ActorKind.HUMAN, Duration.ofSeconds(5), 4_194_304,
                16_777_216));
    }
}
