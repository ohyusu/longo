package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.profile.GuaranteeRef;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.session.AgentSession;
import io.github.ohyusu.longo.harness.session.LocalSessionAccess;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import java.lang.reflect.*;
import java.nio.file.*;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Product controls use the original authority even while the Workspace is unavailable. */
class ProductSessionControlTest {
    @TempDir Path temporary;
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor(
            "local-resource-test", "actor", CommandIntentInput.ActorKind.SERVICE);
    private static final Instant TIME = Instant.parse("2026-10-31T00:00:00Z");
    private static final String PREPARED = "sha256:" + "a".repeat(64);

    @Test void queuedCancellationWithoutWorkspaceSurvivesLostReplyAndDoesNotStartAnotherModel() throws Exception {
        try (var f = fixture()) {
            var ref = f.create();
            TurnRef active = f.submit(ref, "active");
            assertTrue(f.entered.await(5, TimeUnit.SECONDS));
            TurnRef queued = f.submit(ref, "queued");
            assertEquals(TurnView.Progress.State.QUEUED, f.service.turn(queued).toCompletableFuture().join().turn().progress().state());
            assertThrows(IllegalStateException.class, () -> new ProductSessionCatalog(f.assembly).requireReady(ref));
            f.access.dropCancelReply.set(true);
            var key = CommandKey.of("cancel-queued");
            assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class,
                    f.service.cancelTurn(queued, key).toCompletableFuture().join().command());
            var original = accepted(f.service.cancelTurn(queued, key).toCompletableFuture().join().command());
            var retry = accepted(f.service.retryOriginalCancelTurn(queued, key).toCompletableFuture().join().command());
            assertEquals(original.receipt(), retry.receipt());
            assertEquals(CommandReceipt.TurnTargeted.of(queued), original.receipt().result());
            assertEquals(1, f.access.cancels.get());
            var cancelled = f.service.turn(queued).toCompletableFuture().join().turn();
            assertEquals(TurnView.Progress.State.TERMINAL, cancelled.progress().state());
            assertEquals(TurnView.Termination.Reason.CANCELLED, cancelled.progress().termination().orElseThrow().reason());
            f.response.complete(answer());
            f.sessions.get(0).completion(active.turnId()).toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(1, f.models.get(), "the cancelled queued Turn must never reach the provider");
            assertEquals(0, f.resourceChecks.get());
        }
    }

    @Test void revokedCancellationBlocksNewAdmissionButAllowsOriginalReceiptLookup() throws Exception {
        try (var f = fixture()) {
            var ref = f.create();
            f.submit(ref, "active"); assertTrue(f.entered.await(5, TimeUnit.SECONDS));
            var queued = f.submit(ref, "queued"); var other = f.submit(ref, "other");
            var key = CommandKey.of("accepted-cancel");
            var original = accepted(f.service.cancelTurn(queued, key).toCompletableFuture().join().command());
            f.cancelAllowed.set(false);
            var found = accepted(f.service.retryOriginalCancelTurn(queued, key).toCompletableFuture().join().command());
            assertEquals(original.receipt(), found.receipt());
            assertEquals(1, f.access.cancels.get());
            var denied = f.service.cancelTurn(other, CommandKey.of("revoked-cancel")).toCompletableFuture().join().command();
            CommandReply.AcceptanceUnconfirmed<?> hidden = assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class, denied);
            assertEquals(CommandReply.AcceptanceUnconfirmed.Reason.AUTHORITY_UNDISCLOSED, hidden.reason());
            assertEquals("FORBIDDEN", hidden.errorDeclaration().orElseThrow().code());
            assertEquals(TurnView.Progress.State.QUEUED, f.service.turn(other).toCompletableFuture().join().turn().progress().state());
            assertEquals(CommandLookup.Status.ABSENT_AT_READ,
                    f.service.command(ref, CommandKey.of("revoked-cancel")).toCompletableFuture().join().status());
            assertEquals(0, f.resourceChecks.get());
        }
    }

    @Test void retainedCancellationRequiresExplicitExactRetryBeforeFirstDispatch() throws Exception {
        try (var f = fixture()) {
            var ref = f.create(); f.submit(ref, "active"); assertTrue(f.entered.await(5, TimeUnit.SECONDS));
            var target = f.submit(ref, "queued"); var key = CommandKey.of("cancel-before-send");
            var catalog = new ProductSessionCatalog(f.assembly);
            var lookup = CommandLookupRef.of(ref.scope(), key);
            var intent = catalog.prepare(lookup, Optional.of(ref), CommandReceipt.Kind.CANCEL_TURN, cancelInput(target));
            byte[] original = intent.canonical();
            assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class,
                    f.service.cancelTurn(target, key).toCompletableFuture().join().command());
            assertEquals(0, f.access.cancels.get());
            int reads = f.access.lookups.get();
            assertEquals("product.original-intent-mismatch", assertThrows(IllegalArgumentException.class,
                    () -> f.service.retryOriginalCancelTurn(TurnRef.of(ref, "changed-turn"), key)).getMessage());
            assertEquals(reads, f.access.lookups.get());
            accepted(f.service.retryOriginalCancelTurn(target, key).toCompletableFuture().join().command());
            assertEquals(1, f.access.cancels.get());
            assertArrayEquals(original, catalog.find(lookup, Optional.of(ref)).orElseThrow().canonical());
            assertEquals(0, f.resourceChecks.get());
        }
    }

    @Test void browserOriginalCancellationBeforeServerOfferUsesOneKeyAndNoNewWorkAdmission() throws Exception {
        try (var f = fixture()) {
            var ref = f.create(); f.submit(ref, "active"); assertTrue(f.entered.await(5, TimeUnit.SECONDS));
            var target = f.submit(ref, "queued"); var key = CommandKey.of("browser-cancel-before-send");
            var first = accepted(f.service.retryOriginalCancelTurn(target, key).toCompletableFuture().join().command());
            var second = accepted(f.service.retryOriginalCancelTurn(target, key).toCompletableFuture().join().command());
            assertEquals(first.receipt(), second.receipt());
            assertEquals(1, f.access.cancels.get());
            assertEquals(0, f.resourceChecks.get());
            assertArrayEquals(io.github.ohyusu.longo.api.wire.CommandIntentCodec.encode(cancelInput(target)).bytes(),
                    new ProductSessionCatalog(f.assembly).find(CommandLookupRef.of(ref.scope(), key), Optional.of(ref))
                            .orElseThrow().canonical());
        }
    }

    @Test void unsupportedNewResponseIsRejectedBeforeRetainingAnIntent() throws Exception {
        try (var f = fixture()) {
            var ref = f.create();
            var target = InteractionRef.of(TurnRef.of(ref, "original-turn"), "original-interaction");
            var key = CommandKey.of("local-respond");
            assertEquals("product.response-not-supported", assertThrows(UnsupportedOperationException.class,
                    () -> f.service.respond(target, RespondRequest.reject(3, "USER_REJECTED"), key)).getMessage());
            assertTrue(new ProductSessionCatalog(f.assembly).find(CommandLookupRef.of(ref.scope(), key), Optional.of(ref)).isEmpty());
            assertEquals(CommandLookup.Status.ABSENT_AT_READ, f.service.command(ref, key).toCompletableFuture().join().status());
            assertEquals(0, f.access.responses.get());
            assertEquals(0, f.models.get()); assertEquals(0, f.resourceChecks.get());
        }
    }

    @Test void responseKeepsExactRevisionDecisionAndPreparedDigestAcrossLookupAndExplicitRetry() throws Exception {
        try (var f = fixture(true)) {
            var ref = f.create();
            var target = InteractionRef.of(TurnRef.of(ref, "original-turn"), "original-interaction");
            var request = RespondRequest.approve(7, PREPARED); var key = CommandKey.of("approve-original");
            var lookup = CommandLookupRef.of(ref.scope(), key); var catalog = new ProductSessionCatalog(f.assembly);
            var original = catalog.prepare(lookup, Optional.of(ref), CommandReceipt.Kind.RESPOND, responseInput(target, request));
            assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class,
                    f.service.respond(target, request, key).toCompletableFuture().join().command());
            assertEquals(0, f.access.responses.get());
            int reads = f.access.lookups.get();
            for (var changed : List.of(RespondRequest.approve(8, PREPARED),
                    RespondRequest.approve(7, "sha256:" + "b".repeat(64)), RespondRequest.reject(7, "USER_REJECTED"))) {
                assertEquals("product.original-intent-mismatch", assertThrows(IllegalArgumentException.class,
                        () -> f.service.retryOriginalRespond(target, changed, key)).getMessage());
            }
            assertEquals(reads, f.access.lookups.get()); assertEquals(0, f.access.responses.get());
            var accepted = accepted(f.service.retryOriginalRespond(target, request, key).toCompletableFuture().join().command());
            assertEquals(original.fingerprint(), accepted.receipt().intentFingerprint().digest());
            assertEquals(CommandReceipt.InteractionTargeted.of(target), accepted.receipt().result());
            assertEquals(accepted.receipt(), accepted(f.service.respond(target, request, key).toCompletableFuture().join().command()).receipt());
            assertEquals(accepted.receipt(), accepted(f.service.retryOriginalRespond(target, request, key).toCompletableFuture().join().command()).receipt());
            assertEquals(1, f.access.responses.get());
            assertArrayEquals(original.canonical(), catalog.find(lookup, Optional.of(ref)).orElseThrow().canonical());
            var rejected = RespondRequest.reject(9, "USER_REJECTED"); var rejectKey = CommandKey.of("reject-original");
            var rejection = accepted(f.service.respond(target, rejected, rejectKey).toCompletableFuture().join().command());
            assertEquals(CommandIntentCodec.encode(responseInput(target, rejected)).digest(), rejection.receipt().intentFingerprint().digest());
            assertEquals(0, f.resourceChecks.get());
        }
    }

    @Test void wrongFullControlTargetIsInvalidEvenWhenScopeAndFingerprintMatch() throws Exception {
        try (var f = fixture(true)) {
            var ref = f.create(); f.access.corruptTarget = true;
            var target = InteractionRef.of(TurnRef.of(ref, "original-turn"), "original-interaction");
            var request = RespondRequest.approve(1, PREPARED); var key = CommandKey.of("wrong-response-target");
            assertInvalid(f.service.respond(target, request, key).toCompletableFuture().join().command());
            assertInvalid(f.service.respond(target, request, key).toCompletableFuture().join().command());
            assertInvalid(f.service.retryOriginalRespond(target, request, key).toCompletableFuture().join().command());
            assertEquals(1, f.access.responses.get(), "an invalid found receipt must never trigger resend");
            f.submit(ref, "active"); assertTrue(f.entered.await(5, TimeUnit.SECONDS));
            var queued = f.submit(ref, "queued");
            assertInvalid(f.service.cancelTurn(queued, CommandKey.of("wrong-cancel-target")).toCompletableFuture().join().command());
            assertEquals(1, f.access.cancels.get());
            assertEquals(0, f.resourceChecks.get());
        }
    }

    @Test void pauseAndResumeRetainOriginalCausesAcrossLostRepliesAndDoNotInferPhysicalStop() throws Exception {
        try (var f = fixture()) {
            var ref = f.create(); var active = f.submit(ref, "active");
            assertTrue(f.entered.await(5, TimeUnit.SECONDS));
            var request = new PauseTurnRequest("review original operation"); var key = CommandKey.of("pause-original");
            f.access.dropPauseReply.set(true);
            assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class,
                    f.service.pauseTurn(active, request, key).toCompletableFuture().join().command());
            var first = accepted(f.service.pauseTurn(active, request, key).toCompletableFuture().join().command());
            assertEquals(1, f.access.pauses.get(), "an ordinary repeat only looks up the accepted original");
            var cause = ((CommandReceipt.PauseCauseTargeted) first.result()).causeRef();
            var observed = f.service.pauseState(active).toCompletableFuture().join();
            assertEquals(TurnPauseResponse.Gate.PAUSE_REQUESTED, observed.gate(),
                    "the blocked model has not reached a safe execution boundary");
            assertEquals(List.of(cause), observed.activeCauses());
            var second = accepted(f.service.pauseTurn(active, new PauseTurnRequest("independent review"),
                    CommandKey.of("pause-second")).toCompletableFuture().join().command());
            var other = ((CommandReceipt.PauseCauseTargeted) second.result()).causeRef();
            var release = new ResumeTurnRequest(cause); var resumeKey = CommandKey.of("resume-original");
            f.access.dropResumeReply.set(true);
            assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class,
                    f.service.resumeTurn(active, release, resumeKey).toCompletableFuture().join().command());
            var resumed = accepted(f.service.retryOriginalResumeTurn(active, release, resumeKey).toCompletableFuture().join().command());
            assertEquals(cause, ((CommandReceipt.PauseCauseTargeted) resumed.result()).causeRef());
            assertEquals(1, f.access.resumes.get());
            assertEquals(List.of(other), f.service.pauseState(active).toCompletableFuture().join().activeCauses());
            accepted(f.service.resumeTurn(active, new ResumeTurnRequest(other), CommandKey.of("resume-second"))
                    .toCompletableFuture().join().command());
            assertEquals(TurnPauseResponse.Gate.OPEN, f.service.pauseState(active).toCompletableFuture().join().gate());
            assertEquals(1, f.models.get()); assertEquals(0, f.resourceChecks.get());
        }
    }

    @Test void retainedPauseRequiresExplicitOriginalRetryAndRejectsChangedReason() throws Exception {
        try (var f = fixture()) {
            var ref = f.create(); var active = f.submit(ref, "active");
            assertTrue(f.entered.await(5, TimeUnit.SECONDS));
            var request = new PauseTurnRequest("original reason"); var key = CommandKey.of("pause-before-send");
            var catalog = new ProductSessionCatalog(f.assembly); var lookup = CommandLookupRef.of(ref.scope(), key);
            byte[] original = catalog.prepare(lookup, Optional.of(ref), CommandReceipt.Kind.PAUSE_TURN,
                    new CommandIntentInput.PauseTurn(active, ACTOR, request, Optional.empty())).canonical();
            assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class,
                    f.service.pauseTurn(active, request, key).toCompletableFuture().join().command());
            assertEquals(0, f.access.pauses.get());
            assertThrows(IllegalArgumentException.class, () -> f.service.retryOriginalPauseTurn(
                    active, new PauseTurnRequest("changed reason"), key));
            accepted(f.service.retryOriginalPauseTurn(active, request, key).toCompletableFuture().join().command());
            assertEquals(1, f.access.pauses.get());
            assertArrayEquals(original, catalog.find(lookup, Optional.of(ref)).orElseThrow().canonical());
        }
    }

    @Test void resumeRejectsStructurallyValidReceiptForAnotherOriginalPauseCause() throws Exception {
        try (var f = fixture()) {
            var ref = f.create(); var active = f.submit(ref, "active");
            assertTrue(f.entered.await(5, TimeUnit.SECONDS));
            var paused = accepted(f.service.pauseTurn(active, new PauseTurnRequest("original cause"),
                    CommandKey.of("pause")).toCompletableFuture().join().command());
            var cause = ((CommandReceipt.PauseCauseTargeted) paused.result()).causeRef();
            f.access.corruptTarget = true;
            assertInvalid(f.service.resumeTurn(active, new ResumeTurnRequest(cause), CommandKey.of("resume"))
                    .toCompletableFuture().join().command());
            assertEquals(1, f.access.resumes.get());
            assertThrows(IllegalArgumentException.class, () -> f.service.resumeTurn(TurnRef.of(ref, "another-turn"),
                    new ResumeTurnRequest(cause), CommandKey.of("cross-turn")));
            assertEquals(1, f.access.resumes.get());
        }
    }

    @Test void reopenedClientReadsOriginalCreationProfileAndCannotFallBackAfterReadRevocation() throws Exception {
        try (var f = fixture()) {
            var ref = f.create();
            try (var reopened = new ProductSessionService(f.assembly)) {
                var lookup = reopened.creationReceipt(ref).toCompletableFuture().join();
                assertEquals(CommandLookup.Status.FOUND, lookup.status());
                assertEquals(f.access.creationReceipt, lookup.commandView().orElseThrow().receipt());
                assertEquals(f.access.creationReceipt.commandRef().scope(), lookup.scope());
                assertTrue(lookup.commandView().orElseThrow().receipt().effectiveProfile().value().execution()
                        .actions().contains(EffectiveProfile.Action.PAUSE_TURN));
                f.readAllowed.set(false);
                assertThrows(RuntimeException.class, () -> reopened.creationReceipt(ref).toCompletableFuture().join());
                assertEquals(0, f.models.get());
            }
        }
    }

    @Test void productPauseBridgeUsesOriginalReadersAndASeparateAuthorityObservation() throws Exception {
        try (var f = fixture(); var bridge = new ProductSessionCodeHost(f.assembly)) {
            var ref = f.create(); var active = f.submit(ref, "active");
            assertTrue(f.entered.await(5, TimeUnit.SECONDS));
            var params = new io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol.TurnPauseParams(
                    ref.scope(), ref.sessionId(), active.turnId(), "bridge-pause", CommandIntentCodec.INTENT_VERSION,
                    Map.of("reason", "exact original reason"), false);
            var result = bridge.pause(params).toCompletableFuture().join();
            assertEquals(io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol.SessionCommandDisposition.ACCEPTED,
                    result.disposition());
            var observation = bridge.pauseState(new io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol.TurnTargetParams(
                    ref.scope(), ref.sessionId(), active.turnId())).toCompletableFuture().join().declaration();
            assertEquals("PAUSE_REQUESTED", observation.get("gate"));
            assertFalse(result.declaration().containsKey("gate"), "a receipt cannot invent observed execution state");
            assertThrows(IllegalArgumentException.class, () -> bridge.pause(
                    new io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol.TurnPauseParams(
                            ref.scope(), ref.sessionId(), active.turnId(), "forged", CommandIntentCodec.INTENT_VERSION,
                            Map.of("reason", "reason", "actor", "administrator"), false)));
            assertEquals(1, f.access.pauses.get());
        }
    }

    private Fixture fixture() throws Exception { return fixture(false); }
    private Fixture fixture(boolean typedControl) throws Exception { return new Fixture(temporary.toRealPath(), typedControl); }
    private static ModelResponse answer() { return ModelResponse.completed(AgentMessage.assistant(MessageId.of("control-answer"), "done", List.of())); }
    private static CommandReply.Accepted<?> accepted(CommandReply<?> reply) { return assertInstanceOf(CommandReply.Accepted.class, reply); }
    private static void assertInvalid(CommandReply<?> reply) {
        assertEquals(CommandReply.AcceptanceUnconfirmed.Reason.INVALID_REPLY,
                assertInstanceOf(CommandReply.AcceptanceUnconfirmed.class, reply).reason());
    }
    private static CommandIntentInput.CancelTurn cancelInput(TurnRef target) {
        return new CommandIntentInput.CancelTurn(target, ACTOR, Optional.empty());
    }
    private static CommandIntentInput.Respond responseInput(InteractionRef target, RespondRequest request) {
        CommandIntentInput.Decision decision = request.decision() == RespondRequest.Decision.APPROVE
                ? new CommandIntentInput.Approve(request.preparedCallRef().orElseThrow())
                : new CommandIntentInput.Reject(request.reasonCode().orElseThrow());
        return new CommandIntentInput.Respond(target, ACTOR,
                new CommandIntentInput.RespondRequest(request.expectedRevision(), decision), Optional.empty());
    }

    private static final class Fixture implements AutoCloseable {
        final AtomicInteger models = new AtomicInteger(), resourceChecks = new AtomicInteger();
        final AtomicBoolean cancelAllowed = new AtomicBoolean(true), readAllowed = new AtomicBoolean(true);
        final CountDownLatch entered = new CountDownLatch(1);
        final CompletableFuture<ModelResponse> response = new CompletableFuture<>();
        final List<AgentSession> sessions = new ArrayList<>();
        final LocalSessionAccess.Owner owner;
        final ControlAccess access;
        final ProductSessionAssembly assembly;
        final ProductSessionService service;
        Fixture(Path root, boolean typedControl) throws Exception {
            var model = new AgentModel() {
                public String id() { return "controlled-product-model"; }
                public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                    models.incrementAndGet(); entered.countDown(); return response;
                }
            };
            var definition = Agent.builder().id("product-control").instructions("control test").model(model).build();
            owner = new LocalSessionAccess.Owner(turns -> {
                var session = new AgentSession(definition, AgentHarness.builder().build(), AgentRunnerOptions.defaults(), turns);
                sessions.add(session); return session;
            }, Clock.systemUTC(), new Object(), 0, 8);
            access = new ControlAccess(owner.access(ACTOR, "owner-binding",
                    p -> (p != LocalSessionAccess.Permission.CANCEL_TURN || cancelAllowed.get())
                            && (p != LocalSessionAccess.Permission.READ || readAllowed.get())));
            access.typedResponses = typedControl;
            Path workspace = Files.createDirectory(root.resolve("workspace"));
            var store = ProductResourceStore.initializeFresh(root.resolve("data"), workspace,
                    ProductModelProfile.parse("deepseek", "fixture", "max", 131072, "FIXED"));
            ProductSessionAssembly.CurrentResourceAccess resources = ref -> {
                resourceChecks.incrementAndGet(); throw new AssertionError("Control must not require Workspace execution permission");
            };
            assembly = typedControl ? ProductSessionAssembly.managed(access, ACTOR, PREPARED, store, resources)
                    : ProductSessionAssembly.ephemeralDevelopment(access, ACTOR, store, resources);
            service = new ProductSessionService(assembly);
        }
        SessionRef create() {
            var scope = ParentScopeRef.of(service.creationScope().toCompletableFuture().join().scope());
            var created = accepted(service.create(scope, assembly.defaultCreationRequest(), CommandKey.of("create"))
                    .toCompletableFuture().join().command());
            access.creationReceipt = created.receipt();
            return ((CommandReceipt.SessionCreated) created.result()).sessionRef();
        }
        TurnRef submit(SessionRef ref, String key) {
            try (var handle = access.original.session(ref)) {
                return ((CommandReceipt.TurnAccepted) accepted(handle.submit(SubmitRequest.text(key), CommandKey.of(key))
                        .toCompletableFuture().join()).result()).turnRef();
            }
        }
        public void close() { response.complete(answer()); service.close(); owner.end(); sessions.forEach(AgentSession::close); }
    }


    private static EffectiveProfile typedProfile() {
        var actions = Arrays.stream("CANCEL_TURN,CLOSE_NEW_WORK,RESPOND,SEAL_COMMANDS,SUBMIT".split(",")).map(EffectiveProfile.Action::valueOf).toList();
        var guarantees = Arrays.stream("cfa.approval.exact-prepared-call:1,cfa.cancel.before-bind-zero-run:1,cfa.cancel.before-start-zero-dispatch:1,cfa.cancel.explicit-ack:1,cfa.command.original-receipt:1,cfa.command.scope-authoritative-lookup:1,cfa.control.same-target-redelivery:1,cfa.effect.target-receipt-reconciliation:1,cfa.effect.target-transactional-authorization:1,cfa.material.exact-release-recovery:1,cfa.observation.consistent-cut:1,cfa.retention.open-scope-key-preservation:1,cfa.session.atomic-first-bind:1,cfa.session.parent-create-recovery:1,cfa.session.serial-history-at-start:1".split(",")).map(value -> {
            var pair = value.split(":"); return GuaranteeRef.of(pair[0], Long.parseLong(pair[1]));
        }).toList();
        var formats = List.of("cfa.content-cleanup/1,cfa.control-authority-ack/1,cfa.control-first-stop-proof/1,cfa.control-integrity-conflict/1,cfa.control-never-claimed-closure/1,cfa.interaction-adoption/1,cfa.interaction-decision/1,cfa.interaction-preclusion/1,cfa.interaction-source/1,cfa.retention-permit/1,cfa.session-atomic-control/1,cfa.source-retention-ack/1,cfa.turn-barrier/1,compileflow-agent.approval-fact/v1,compileflow-agent.approval-policy/v1,compileflow-agent.command-material/v1,compileflow-agent.command-trust/v1,compileflow-agent.dispatch-evidence/v1,compileflow-agent.effect-evidence/v1,compileflow-agent.invocation-authority/v1,compileflow-agent.message-payload/v1,compileflow-agent.output-artifact/v1,compileflow-agent.prepared-call-view/v1,compileflow-agent.prepared-call/v1,compileflow-agent.refund-intent/v1,compileflow-agent.refund-result/v1,compileflow-agent.release/v1,compileflow-agent.runtime-attestation/v1,compileflow-agent.runtime-compatibility/v1,compileflow-agent.runtime-descriptor/v1,compileflow-agent.session-binding/v1,compileflow-agent.step-material/v1,compileflow-agent.target-receipt/v1,compileflow-agent.tool-result-payload/v1".split(","));
        var value = EffectiveProfile.Value.of("pg-trusted-write", List.of(),
                EffectiveProfile.PgExecution.of("typed-product-control-domain", actions, "sha256:" + "2".repeat(64)), guarantees,
                EffectiveProfile.Limits.of(EffectiveProfile.SessionLimits.of(128, 32, 1, 262144, 16777216, 1410, 128, 8),
                        EffectiveProfile.ObservationLimits.of(100, 4194304, 300, 900, 32), EffectiveProfile.MaterialLimits.of(16777216)),
                EffectiveProfile.PgRetention.of(604800, 86400),
                EffectiveProfile.PgControlRecovery.of(8, 30, List.of(1L, 2L, 4L, 8L, 16L, 30L, 30L)),
                EffectiveProfile.Formats.of("1", List.of("1"), "cfa.command-intent/1", List.of("cfa.command-intent/1"),
                        "cfa.effective-profile/1", List.of("cfa.effective-profile/1"), formats, formats));
        return EffectiveProfile.of(value, ProfileCodec.encode(value).digest());
    }

    /** Typed control fixture for adapter validation only; it does not implement Managed adoption. */
    private static final class ControlAccess implements SessionAccess {
        final SessionAccess original;
        final AtomicInteger cancels = new AtomicInteger(), responses = new AtomicInteger(), lookups = new AtomicInteger(), pauses = new AtomicInteger(), resumes = new AtomicInteger();
        final AtomicBoolean dropCancelReply = new AtomicBoolean(), dropPauseReply = new AtomicBoolean(), dropResumeReply = new AtomicBoolean();
        final Map<CommandKey, CommandReceipt> responseReceipts = new HashMap<>();
        CommandReceipt creationReceipt;
        boolean typedResponses, corruptTarget;
        ControlAccess(SessionAccess original) { this.original = original; }
        public CompletionStage<ParentScopeView> creationScope() { return original.creationScope(); }
        public CompletionStage<CommandReply<CommandReceipt.SessionCreated>> createSession(ParentScopeRef scope,
                CreateSessionRequest request, CommandKey key) {
            if (!typedResponses) return original.createSession(scope, request, key);
            // Typed fixture only: Local supplies stable test identities, while a declared PG envelope exercises the adapter.
            // No database, durable execution or approval adoption is claimed by this test.
            return original.createSession(scope, CreateSessionRequest.defaults(), key).thenApply(reply -> {
                var accepted = accepted(reply); var originalReceipt = accepted.receipt();
                var canonical = CommandIntentCodec.encode(new CommandIntentInput.CreateSession(scope.value(), ACTOR,
                        new CommandIntentInput.CreateRequest(request.releaseRef(), Optional.empty(), Optional.empty()), Optional.empty()));
                var receipt = CommandReceipt.of(originalReceipt.commandRef(), CommandReceipt.Kind.CREATE_SESSION,
                        IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, canonical.digest()), originalReceipt.admittedRevision(),
                        originalReceipt.acceptedAt(), typedProfile(), originalReceipt.result());
                return CommandReply.Accepted.of(accepted.lookupRef(), receipt, CommandReceipt.SessionCreated.class);
            });
        }
        public CompletionStage<CommandLookup> creationCommand(CommandLookupRef lookup) { return original.creationCommand(lookup); }
        public SessionHandle session(SessionRef ref) {
            var delegate = original.session(ref);
            return (SessionHandle) Proxy.newProxyInstance(SessionHandle.class.getClassLoader(), new Class<?>[]{SessionHandle.class},
                    (proxy, method, args) -> {
                        if (method.getName().equals("cancelTurn")) {
                            cancels.incrementAndGet();
                            var target = (TurnRef) args[0]; var key = (CommandKey) args[1];
                            return delegate.cancelTurn(target, key).thenCompose(reply -> {
                                if (dropCancelReply.getAndSet(false)) return CompletableFuture.failedFuture(new IllegalStateException("lost reply"));
                                if (corruptTarget && reply instanceof CommandReply.Accepted<?> accepted) {
                                    var r = accepted.receipt();
                                    return CompletableFuture.completedFuture(CommandReply.Accepted.of(accepted.lookupRef(),
                                            copyTarget(r, CommandReceipt.TurnTargeted.of(TurnRef.of(ref, "another-turn"))), CommandReceipt.TurnTargeted.class));
                                }
                                return CompletableFuture.completedFuture(reply);
                            });
                        }
                        if (method.getName().equals("pauseTurn") || method.getName().equals("resumeTurn")) {
                            boolean pause = method.getName().equals("pauseTurn");
                            (pause ? pauses : resumes).incrementAndGet();
                            CompletionStage<?> original;
                            try { original = (CompletionStage<?>) method.invoke(delegate, args); }
                            catch (InvocationTargetException cause) { throw cause.getCause(); }
                            return original.thenApply(reply -> {
                                if ((pause ? dropPauseReply : dropResumeReply).getAndSet(false))
                                    throw new IllegalStateException("lost original control reply");
                                if (corruptTarget && reply instanceof CommandReply.Accepted<?> accepted) {
                                    var r = accepted.receipt(); var turn = (TurnRef) args[0];
                                    var altered = pause ? TurnRef.of(ref, "another-turn") : turn;
                                    var command = pause ? r.commandRef() : CommandRef.of(ref.scope(), "another-pause-command");
                                    return CommandReply.Accepted.of(accepted.lookupRef(), copyTarget(r,
                                            CommandReceipt.PauseCauseTargeted.of(altered, PauseCauseRef.of(altered, command))),
                                            CommandReceipt.PauseCauseTargeted.class);
                                }
                                return reply;
                            });
                        }
                        if (method.getName().equals("respond") && typedResponses) {
                            responses.incrementAndGet();
                            var target = (InteractionRef) args[0]; var request = (RespondRequest) args[1]; var key = (CommandKey) args[2];
                            var canonical = CommandIntentCodec.encode(responseInput(target, request));
                            var result = CommandReceipt.InteractionTargeted.of(corruptTarget
                                    ? InteractionRef.of(TurnRef.of(ref, "another-turn"), target.interactionId()) : target);
                            var receipt = CommandReceipt.of(CommandRef.of(ref.scope(), "response-" + responses.get()), CommandReceipt.Kind.RESPOND,
                                    IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, canonical.digest()), 1, TIME,
                                    creationReceipt.effectiveProfile(), result);
                            responseReceipts.put(key, receipt);
                            return CompletableFuture.completedFuture(CommandReply.Accepted.of(CommandLookupRef.of(ref.scope(), key), receipt,
                                    CommandReceipt.InteractionTargeted.class));
                        }
                        if (method.getName().equals("command")) {
                            lookups.incrementAndGet(); var receipt = responseReceipts.get((CommandKey) args[0]);
                            if (receipt != null) {
                                var control = ControlObservation.of(receipt.commandRef(), 1, receipt.result(), ControlObservation.Application.pending());
                                return CompletableFuture.completedFuture(CommandLookup.found(ref.scope(), ReadCut.of(ref.scope(), 1, "typed-test", TIME),
                                        ReceiptCoverage.of(1), CommandView.of(receipt, Optional.of(control))));
                            }
                        }
                        try { return method.invoke(delegate, args); }
                        catch (InvocationTargetException cause) { throw cause.getCause(); }
                    });
        }
        private static CommandReceipt copyTarget(CommandReceipt receipt, CommandReceipt.Result target) {
            return CommandReceipt.of(receipt.commandRef(), receipt.kind(), receipt.intentFingerprint(), receipt.admittedRevision(),
                    receipt.acceptedAt(), receipt.effectiveProfile(), target);
        }
    }
}
