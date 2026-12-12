package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.appserver.protocol.AppSessionProtocol;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static io.github.ohyusu.longo.producthost.session.ProductSessionService.WorkspaceReadinessState.*;
import static org.junit.jupiter.api.Assertions.*;

class ProductSessionWorkspaceReadinessTest {
    @TempDir Path temporary;
    private static final CommandIntentInput.IntentActor ACTOR = new CommandIntentInput.IntentActor(
            "local-resource-test", "actor", CommandIntentInput.ActorKind.SERVICE);

    @Test void acceptedCreationWaitingForCapacityIsObservableUntilItsOriginalPlanCanProceed() throws Exception {
        try (var f = fixture()) {
            var root = f.original.data().resolve("catalog-v10/sessions");
            var held = WorkspaceResourceDocuments.encode(
                    Map.of("resourceRelation", Map.of("workspacePreparation", "PREPARING")), 4096);
            for (int i = 0; i < 32; i++) {
                var path = OwnerPrivateStateFiles.privateDirectory(root.resolve("other-" + i), "busy preparation fixture");
                OwnerPrivateStateFiles.atomicCreate(path.resolve("metadata.json"), "fixture", output -> output.write(held));
            }
            var plan = f.plan();
            assertThrows(WorkspacePreparationQueue.Full.class, () -> f.prepare(plan));
            var before = snapshot(f.original.data());
            try (var reopened = new ProductSessionCodeHost(f.assembly)) {
                var params = new AppSessionProtocol.SessionTargetParams(f.session.scope(), f.session.sessionId());
                var result = reopened.workspaceReadiness(params).toCompletableFuture().join();
                assertEquals(AppSessionProtocol.SessionWorkspaceReadinessState.WAITING_FOR_CAPACITY, result.state());
                assertTrue(result.preparationFailure().isEmpty(), "No worker attempt has begun");
            }
            assertEquals(before, snapshot(f.original.data()));
            f.allowed.set(false);
            assertEquals(UNKNOWN, f.observe().state());
            f.allowed.set(true);
            f.original.readAllowed().set(false);
            assertEquals(UNKNOWN, f.observe().state());
            f.original.readAllowed().set(true);
            assertEquals(WAITING_FOR_CAPACITY, f.observe().state());
            var timers = new java.util.ArrayDeque<Runnable>();
            var tasks = new java.util.ArrayDeque<Runnable>();
            var closed = new AtomicBoolean();
            var wakeup = new WorkspacePreparationQueue.Wakeup(f.original.store(), timers::add, tasks::add,
                    closed::get, () -> f.prepare(plan));
            wakeup.request();
            wakeup.request();
            assertEquals(1, timers.size());
            timers.remove().run();
            assertEquals(1, tasks.size());
            tasks.remove().run();
            assertNull(f.committed);
            assertEquals(1, timers.size(), "Full queue must retry without an extra user command");
            Files.write(root.resolve("other-31/metadata.json"), WorkspaceResourceDocuments.encode(
                    Map.of("resourceRelation", Map.of("workspacePreparation", "READY")), 4096));
            timers.remove().run();
            tasks.remove().run();
            assertTrue(timers.isEmpty());
            wakeup.request();
            closed.set(true);
            timers.remove().run();
            assertTrue(tasks.isEmpty());
            assertEquals(plan.resourceOperationId(), f.committed.plan().resourceOperationId());
            assertEquals(NOT_READY, f.observe().state());
            f.preparation("READY");
            assertEquals(READY, f.observe().state());
            assertEquals(0, f.original.models().get());
        }
    }

    @Test void originalOpenSessionWithoutResourcesAndPreparingResourcesAreNotReady() throws Exception {
        try (var f = fixture()) {
            assertEquals(NOT_READY, f.observe().state());
            f.prepare();
            assertEquals(NOT_READY, f.observe().state());
            assertEquals(1, f.permissionChecks.get());
            assertEquals(0, f.original.models().get());
        }
    }

    @Test void readyRequiresOriginalBindingAndCurrentPermissionWithoutWritingIntentOrResources() throws Exception {
        try (var f = fixture()) {
            f.prepare(); f.preparation("READY");
            var before = snapshot(f.original.data());
            int sessions = f.original.sessions().size();
            assertEquals(new ProductSessionService.WorkspaceReadiness(f.session, READY), f.observe());
            assertEquals(1, f.permissionChecks.get());
            assertEquals(before, snapshot(f.original.data()));
            assertEquals(sessions, f.original.sessions().size());
            assertEquals(0, f.original.models().get());
        }
    }

    @Test void currentAuthorityReadOrResourcePermissionRevocationMakesObservationUnknown() throws Exception {
        try (var f = fixture()) {
            f.prepare(); f.preparation("READY");
            f.original.readAllowed().set(false);
            assertEquals(UNKNOWN, f.observe().state());
            assertEquals(0, f.permissionChecks.get());
            f.original.readAllowed().set(true); f.allowed.set(false);
            assertEquals(UNKNOWN, f.observe().state());
            f.allowed.set(true);
            assertEquals(READY, f.observe().state());
        }
    }

    @Test void copiedScopeProjectionAndChangedOriginalBindingCannotReportReady() throws Exception {
        try (var f = fixture()) {
            f.prepare(); f.preparation("READY");
            var other = SessionRef.of("another-scope", f.session.sessionId());
            Path projections = f.original.data().resolve("catalog-v10/session-projections");
            Path copied = projections.resolve(ProductSessionIdentity.storageKey(other) + ".json");
            Files.copy(projections.resolve(ProductSessionIdentity.storageKey(f.session) + ".json"), copied);
            OwnerPrivateStateFiles.ownerOnlyFile(copied);
            assertEquals(new ProductSessionService.WorkspaceReadiness(other, UNKNOWN),
                    f.service.workspaceReadiness(other).toCompletableFuture().join());
            Path binding = f.committed.originalPackage().resolve("resource-binding.json");
            String original = Files.readString(binding);
            String changed = original.replace(f.created.receipt().commandRef().commandId(), "changed-command");
            assertNotEquals(original, changed);
            Files.writeString(binding, changed);
            assertEquals(UNKNOWN, f.observe().state());
            assertEquals(0, f.permissionChecks.get());
        }
    }

    @Test void changedProjectionReceiptOrMalformedPlanCannotReportReady() throws Exception {
        try (var f = fixture()) {
            f.prepare(); f.preparation("READY");
            Path projection = f.original.data().resolve("catalog-v10/session-projections")
                    .resolve(ProductSessionIdentity.storageKey(f.session) + ".json");
            byte[] original = Files.readAllBytes(projection);
            var document = WorkspaceResourceDocuments.read(original, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
            ((tools.jackson.databind.node.ObjectNode) document).put("creationReceiptDigest", "sha256:" + "f".repeat(64));
            Files.write(projection, WorkspaceResourceDocuments.encode(document, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES));
            assertEquals(UNKNOWN, f.observe().state());
            Files.write(projection, original);
            Files.writeString(f.committed.originalPackage().resolve("resource-plan.json"), "{}");
            assertEquals(UNKNOWN, f.observe().state());
            assertEquals(0, f.permissionChecks.get());
        }
    }

    @Test void readinessIsNotAnAdmissionTokenAndExplicitOriginalRetryRechecksCurrentPermission() throws Exception {
        try (var f = fixture()) {
            f.prepare(); f.preparation("READY");
            assertEquals(READY, f.observe().state());
            f.allowed.set(false);
            var key = CommandKey.of("stale-ready-submit");
            var request = SubmitRequest.text("must be rechecked");
            var denied = assertThrows(CompletionException.class,
                    () -> f.service.submit(f.session, request, key).toCompletableFuture().join());
            assertEquals("resource-revoked", denied.getCause().getMessage());
            assertTrue(new ProductSessionCatalog(f.assembly).find(CommandLookupRef.of(f.session.scope(), key),
                    Optional.of(f.session)).isEmpty());
            var retryDenied = assertThrows(CompletionException.class,
                    () -> f.service.retryOriginalSubmit(f.session, request, key).toCompletableFuture().join());
            assertEquals("resource-revoked", retryDenied.getCause().getMessage());
            assertTrue(new ProductSessionCatalog(f.assembly).find(CommandLookupRef.of(f.session.scope(), key),
                    Optional.of(f.session)).isPresent(), "explicit browser original is retained before the authority lookup");
            assertEquals(0, f.original.models().get());
        }
    }

    @Test void settledFailureIsBoundToCurrentAttemptAndReadDoesNotAdvanceOrWrite() throws Exception {
        try (var f = fixture()) {
            f.prepare();
            var worker = f.failPreparation("session.git-volume-space-budget");
            var attempt = WorkspaceResourceAttempt.read(worker.path);
            var before = snapshot(f.original.data());
            var observed = f.observe();
            assertEquals(NOT_READY, observed.state());
            assertEquals(new ProductSessionService.WorkspacePreparationFailure(
                    f.committed.plan().resourceOperationId(), attempt.binding().attemptId(),
                    ProductSessionService.WorkspacePreparationFailureReason.VOLUME_SPACE_BUDGET_EXCEEDED),
                    observed.preparationFailure().orElseThrow());
            assertEquals(before, snapshot(f.original.data()));
            assertEquals(1, worker.executions.get());
            assertEquals(2, f.permissionChecks.get());
            assertEquals(0, f.original.models().get());
        }
    }

    @Test void opaqueFailureReasonIsNotDisclosedAndRevokedAuthorityClearsFailure() throws Exception {
        try (var f = fixture()) {
            f.prepare(); f.failPreparation("secret /private/path token-value");
            assertEquals(ProductSessionService.WorkspacePreparationFailureReason.PREPARATION_FAILED,
                    f.observe().preparationFailure().orElseThrow().reasonCode());
            f.allowed.set(false);
            assertEquals(new ProductSessionService.WorkspaceReadiness(f.session, UNKNOWN), f.observe());
            f.allowed.set(true); f.original.readAllowed().set(false);
            assertEquals(new ProductSessionService.WorkspaceReadiness(f.session, UNKNOWN), f.observe());
        }
    }

    @Test void failureDisclosureRechecksPermissionAfterTheLockedObservation() throws Exception {
        try (var f = fixture()) {
            f.prepare(); f.failPreparation("session.git-volume-space-budget");
            f.denyAtPermissionCheck = 2;
            assertEquals(new ProductSessionService.WorkspaceReadiness(f.session, UNKNOWN), f.observe());
            assertEquals(2, f.permissionChecks.get());
        }
    }

    @Test void failedMetadataWithoutCurrentGroupOrCurrentAttemptIsUnknown() throws Exception {
        try (var f = fixture()) {
            f.prepare(); f.preparation("FAILED");
            assertEquals(new ProductSessionService.WorkspaceReadiness(f.session, UNKNOWN), f.observe());
            var worker = f.failPreparation("session.git-volume-space-budget");
            Files.delete(worker.path);
            assertEquals(new ProductSessionService.WorkspaceReadiness(f.session, UNKNOWN), f.observe());
        }
    }

    @Test void replacementPreparingGroupDoesNotDisclosePreviousFailedAttempt() throws Exception {
        try (var f = fixture()) {
            f.prepare(); var worker = f.failPreparation("session.git-volume-space-budget");
            var terminal = WorkspaceResourceGroup.read(worker.path.resolveSibling("group.json"));
            var old = terminal.identity();
            var replacement = new WorkspaceResourceGroup.Identity(old.dataDirectory(), old.storeId(), old.ownerSessionId(),
                    old.ownerKey(), old.resourceOperationId(), old.planDigest(), UUID.randomUUID(), UUID.randomUUID(),
                    old.action(), old.requiredWorkspaces());
            var wrongOrigin = new WorkspaceResourceGroup.Identity(old.dataDirectory(), UUID.randomUUID(),
                    old.ownerSessionId(), old.ownerKey(), old.resourceOperationId(), old.planDigest(),
                    replacement.groupId(), replacement.attemptId(), old.action(), old.requiredWorkspaces());
            byte[] terminalBytes = Files.readAllBytes(old.groupPath());
            assertThrows(IllegalStateException.class, () -> WorkspaceResourceGroup.beginNext(terminal, wrongOrigin));
            assertArrayEquals(terminalBytes, Files.readAllBytes(old.groupPath()));
            var preparing = WorkspaceResourceGroup.beginNext(terminal, replacement);
            var before = snapshot(f.original.data());
            assertEquals(new ProductSessionService.WorkspaceReadiness(f.session, NOT_READY), f.observe());
            assertEquals(before, snapshot(f.original.data()));
            // The writer rejects premature settlement. Direct corruption must also fail at observation.
            var retained = WorkspaceResourceGroup.transition(preparing, WorkspaceResourceGroup.Phase.RETAINED);
            assertThrows(IllegalStateException.class, () ->
                    WorkspaceResourceGroup.transition(retained, WorkspaceResourceGroup.Phase.SETTLED_TERMINAL));
            Files.write(replacement.groupPath(), WorkspaceResourceGroup.encode(
                    new WorkspaceResourceGroup.State(replacement, WorkspaceResourceGroup.Phase.SETTLED_TERMINAL)));
            assertEquals(new ProductSessionService.WorkspaceReadiness(f.session, UNKNOWN), f.observe());
        }
    }

    @Test void observedFailureWithoutAttemptSettlementCannotBeDisclosed() throws Exception {
        try (var f = fixture()) {
            f.prepare(); var worker = f.failPreparation("session.git-volume-space-budget");
            var settled = WorkspaceResourceAttempt.read(worker.path);
            var entered = new WorkspaceResourceAttempt.State(settled.binding(), WorkspaceResourceAttempt.Phase.ENTERED,
                    settled.enteredDomainIdentity(), settled.observedResult());
            Files.write(worker.path, WorkspaceResourceAttempt.encode(entered));
            assertEquals(new ProductSessionService.WorkspaceReadiness(f.session, UNKNOWN), f.observe());
        }
    }

    @Test void settledAttemptWithoutObservationRemainsNotReadyWithoutInventingFailure() throws Exception {
        try (var f = fixture()) {
            f.prepare();
            var worker = new FailedWorker("unused"); worker.observe = false;
            var result = new WorkspaceResourceExecution(f.original.store(), (session, plan) -> {}, worker).advance(f.committed);
            assertEquals(WorkspaceResourceExecution.Outcome.RETRY_SAME, result.outcome());
            var attempt = WorkspaceResourceAttempt.read(worker.path);
            assertEquals(WorkspaceResourceAttempt.Phase.SETTLED, attempt.phase());
            assertTrue(attempt.observedResult().isEmpty());
            var before = snapshot(f.original.data());
            assertEquals(new ProductSessionService.WorkspaceReadiness(f.session, NOT_READY), f.observe());
            assertEquals(before, snapshot(f.original.data()));
            assertEquals(1, worker.executions.get());
        }
    }

    @Test void failureCannotAttachToReadyOrUnknownObservation() {
        var failure = new ProductSessionService.WorkspacePreparationFailure(UUID.randomUUID(), UUID.randomUUID(),
                ProductSessionService.WorkspacePreparationFailureReason.PREPARATION_FAILED);
        var session = SessionRef.of("scope", "session");
        assertThrows(IllegalArgumentException.class, () -> new ProductSessionService.WorkspaceReadiness(session, READY, Optional.of(failure)));
        assertThrows(IllegalArgumentException.class, () -> new ProductSessionService.WorkspaceReadiness(session, UNKNOWN, Optional.of(failure)));
    }

    private Fixture fixture() throws Exception {
        var factory = new WorkspaceResourceAdmissionTest(); factory.temporary = temporary;
        var original = factory.fixture();
        try { return new Fixture(original); }
        catch (Throwable failure) { original.close(); throw failure; }
    }

    private static final class Fixture implements AutoCloseable {
        final WorkspaceResourceAdmissionTest.Fixture original;
        final AtomicBoolean allowed = new AtomicBoolean(true);
        final AtomicInteger permissionChecks = new AtomicInteger();
        int denyAtPermissionCheck = Integer.MAX_VALUE;
        final ProductSessionAssembly assembly;
        final ProductSessionService service;
        final CommandReply.Accepted<CommandReceipt.SessionCreated> created;
        final SessionRef session;
        WorkspaceResourcePreparation.CommittedResourcePlan committed;

        @SuppressWarnings("unchecked") Fixture(WorkspaceResourceAdmissionTest.Fixture original) {
            this.original = original;
            assembly = ProductSessionAssembly.ephemeralDevelopment(original.access(), ACTOR, original.store(), ref -> {
                int check = permissionChecks.incrementAndGet();
                if (!allowed.get() || check >= denyAtPermissionCheck) throw new IllegalStateException("resource-revoked");
            });
            service = new ProductSessionService(assembly);
            created = (CommandReply.Accepted<CommandReceipt.SessionCreated>) service.create(
                    ParentScopeRef.of(original.created().lookupRef().scope()), CreateSessionRequest.defaults(),
                    CommandKey.of("readiness-create")).toCompletableFuture().join().command();
            session = created.result().sessionRef();
        }

        void prepare() { prepare(plan()); }

        WorkspaceResourcePlan plan() {
            var p = original.plan(); var alias = ProductSessionIdentity.alias(session);
            var storage = ProductSessionIdentity.storageKey(session); var target = p.targetRepositoryRoot().resolveSibling(storage);
            return new WorkspaceResourcePlan(p.storeId(), p.layoutVersion(), alias, storage, UUID.randomUUID(),
                    p.sourceRepositoryRoot(), p.sourceGitCommonDirectory(), p.sourceWorkspaceRelative(),
                    p.sourceBaseBranch(), p.sourceBaseCommit(), p.sourceDirty(), p.sourceCapabilityDigest(),
                    p.checkoutPolicySnapshot(), target, target.resolve(".git"), target.resolve(p.sourceWorkspaceRelative()),
                    p.taskRef(), p.materializationBudget(), p.createdAt());
        }

        void prepare(WorkspaceResourcePlan plan) {
            committed = original.admission((s, resource) -> {}, resource -> {}).prepare(created.lookupRef(), session, plan, "");
        }

        FailedWorker failPreparation(String reason) {
            var worker = new FailedWorker(reason);
            var result = new WorkspaceResourceExecution(original.store(), (session, plan) -> {}, worker).advance(committed);
            assertEquals(WorkspaceResourceExecution.Outcome.FAILED, result.outcome());
            return worker;
        }

        // Explicit component fixture; this does not certify a real materialization worker.
        void preparation(String state) throws Exception {
            Path path = committed.originalPackage().resolve("metadata.json");
            var document = WorkspaceResourceDocuments.read(Files.readAllBytes(path), WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
            ((tools.jackson.databind.node.ObjectNode) document.get("resourceRelation")).put("workspacePreparation", state);
            Files.write(path, WorkspaceResourceDocuments.encode(document, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES));
        }

        ProductSessionService.WorkspaceReadiness observe() { return service.workspaceReadiness(session).toCompletableFuture().join(); }
        public void close() { service.close(); original.close(); }
    }

    /** Scripted settled worker result tests projection proof, not Git/process qualification. */
    private static final class FailedWorker implements WorkspaceResourceExecution.FixedWorker {
        final String reason;
        final AtomicInteger executions = new AtomicInteger();
        Path path;
        boolean observe = true;
        FailedWorker(String reason) { this.reason = reason; }
        public WorkspaceResourceExecution.RuntimeBinding binding() {
            return new WorkspaceResourceExecution.RuntimeBinding("c".repeat(64), "d".repeat(64), "readiness-test-only");
        }
        public void execute(Path attempt, UUID expected) {
            try {
                path = attempt; executions.incrementAndGet();
                if (!observe) return;
                var grant = WorkspaceResourceAttempt.requireGrant(attempt, expected);
                var entered = grant.state().entered("readiness-test-domain");
                WorkspaceResourceAttempt.transition(attempt, grant.state(), entered);
                WorkspaceResourceAttempt.transition(attempt, entered, entered.observed(
                        new WorkspaceResourceAttempt.ObservedResult("FAILED", Map.of("reason", reason))));
            } catch (Exception failure) { throw new IllegalStateException(failure); }
        }
        public void revokeAndSettle(Path attempt, UUID expected) {
            try {
                var state = WorkspaceResourceAttempt.requireGrant(attempt, expected).state();
                if (state.phase() == WorkspaceResourceAttempt.Phase.SETTLED) return;
                if (state.phase() != WorkspaceResourceAttempt.Phase.REVOKED) {
                    var revoked = state.revoked();
                    WorkspaceResourceAttempt.transition(attempt, state, revoked); state = revoked;
                }
                WorkspaceResourceAttempt.transition(attempt, state, state.settled());
            } catch (Exception failure) { throw new IllegalStateException(failure); }
        }
        public void verifyReady(Path attempt, UUID expected, WorkspaceResourcePlan plan,
                WorkspaceResourceAttempt.ObservedResult observed) { fail("Failed worker cannot verify READY"); }
    }

    private static TreeMap<String, String> snapshot(Path root) throws Exception {
        var result = new TreeMap<String, String>();
        try (var paths = Files.walk(root)) {
            for (Path path : paths.filter(Files::isRegularFile).toList())
                result.put(root.relativize(path).toString(), WorkspaceResourceDocuments.digest(Files.readAllBytes(path)));
        }
        return result;
    }
}
