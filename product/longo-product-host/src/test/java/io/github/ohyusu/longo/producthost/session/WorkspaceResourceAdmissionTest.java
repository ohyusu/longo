package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.session.AgentSession;
import io.github.ohyusu.longo.harness.session.LocalSessionAccess;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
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

class WorkspaceResourceAdmissionTest {
    @TempDir Path temporary;
    private static final ProductModelProfile PROFILE = ProductModelProfile.parse("deepseek", "fixture", "max", 131072, "FIXED");

    @Test void stagedPlanIsResumedBeforeAnotherSourceInspectionAndOnlyWithCurrentAuthority() throws Exception {
        try (var f = fixture()) {
            var parent = OwnerPrivateStateFiles.privateDirectory(f.data.resolve("catalog-v10/resource-requests"), "plan fixture");
            var path = parent.resolve("original.plan.json");
            var preparing = path.resolveSibling(path.getFileName() + ".preparing");
            var expected = WorkspaceResourceDocuments.plan(f.plan);
            assertTrue(ManagedWorkspacePreparation.recoverPlan(path, p -> fail("No plan yet")).isEmpty());
            WorkspaceResourcePreparation.writeExact(preparing, expected);
            assertThrows(IllegalStateException.class, () -> f.store.withProductControl(() ->
                    ManagedWorkspacePreparation.recoverPlan(path, p -> { throw new IllegalStateException("access revoked"); })));
            assertFalse(Files.exists(path));
            assertArrayEquals(expected, Files.readAllBytes(preparing));
            var retained = f.store.withProductControl(() -> ManagedWorkspacePreparation.recoverPlan(path,
                    p -> assertEquals(f.plan, p))).orElseThrow();
            assertEquals(f.plan.resourceOperationId(), retained.resourceOperationId());
            assertFalse(Files.exists(preparing));
            assertArrayEquals(expected, Files.readAllBytes(path));
            Files.move(path, preparing);
            Files.writeString(preparing, "{");
            assertThrows(tools.jackson.core.exc.UnexpectedEndOfInputException.class, () -> f.store.withProductControl(() ->
                    ManagedWorkspacePreparation.recoverPlan(path, p -> fail("Truncated plan cannot be authorized"))));
            assertFalse(Files.exists(path));
            assertEquals("{", Files.readString(preparing));
        }
    }

    @Test void realLocalReceiptPublishesUnderOriginalWholeSourceWAndReplaysWithoutAnotherSession() throws Exception {
        try (var f = fixture()) {
            var checks = new AtomicInteger();
            var admission = f.admission((session, plan) -> {
                assertEquals(f.created.result().sessionRef(), session);
                assertEquals(f.plan, plan); checks.incrementAndGet();
            }, plan -> {
                assertTrue(Files.exists(plan.sourceGitCommonDirectory()));
                for (Path path : f.required()) assertThrows(IllegalStateException.class, () -> WorkspaceRunLeases.acquireRunLease(path));
            });
            var first = admission.prepare(f.created.lookupRef(), f.created.result().sessionRef(), f.plan, "");
            var second = admission.prepare(f.created.lookupRef(), f.created.result().sessionRef(), f.plan, "");
            assertEquals(first.digest(), second.digest()); assertEquals(4, checks.get());
            assertEquals(1, f.sessions.size()); assertEquals(0, f.models.get());
            assertEquals(f.created.receipt().commandRef(), second.creation().command());
            assertFalse(Files.exists(f.plan.targetRepositoryRoot()));
            for (Path path : f.required()) try (var lease = WorkspaceRunLeases.acquireRunLease(path)) { assertNotNull(lease); }
        }
    }

    @Test void historicalReadyAndFailedPackagesDoNotExhaustConcurrentPreparationSlots() throws Exception {
        try (var f = fixture()) {
            var root = f.data.resolve("catalog-v10/sessions");
            for (int i = 0; i < 33; i++) {
                var path = OwnerPrivateStateFiles.privateDirectory(root.resolve("retained-" + i), "history fixture");
                String state = i == 32 ? "FAILED" : "READY";
                byte[] metadata = WorkspaceResourceDocuments.encode(java.util.Map.of("resourceRelation",
                        java.util.Map.of("workspacePreparation", state)), 4096);
                OwnerPrivateStateFiles.atomicCreate(path.resolve("metadata.json"), "history", output -> output.write(metadata));
            }
            var admission = f.admission((s, p) -> {}, p -> {});
            var retained = admission.prepare(f.created.lookupRef(), f.created.result().sessionRef(), f.plan, "");
            assertEquals(f.plan, retained.plan());
            assertEquals(1, f.sessions.size());
        }
    }

    @Test void outstandingPreparationLimitReleasesOnlyWhenWorkSettles() throws Exception {
        try (var f = fixture()) {
            var root = f.data.resolve("catalog-v10/sessions");
            byte[] preparing = WorkspaceResourceDocuments.encode(java.util.Map.of("resourceRelation",
                    java.util.Map.of("workspacePreparation", "PREPARING")), 4096);
            for (int i = 0; i < 32; i++) {
                var path = OwnerPrivateStateFiles.privateDirectory(root.resolve("retained-" + i), "history fixture");
                OwnerPrivateStateFiles.atomicCreate(path.resolve("metadata.json"), "history", output -> output.write(preparing));
            }
            var admission = f.admission((s, p) -> {}, p -> {});
            var unavailable = assertThrows(IllegalStateException.class,
                    () -> admission.prepare(f.created.lookupRef(), f.created.result().sessionRef(), f.plan, ""));
            assertEquals("session.resource-capacity-exhausted", unavailable.getMessage());
            Files.write(root.resolve("retained-31/metadata.json"), WorkspaceResourceDocuments.encode(
                    java.util.Map.of("resourceRelation", java.util.Map.of("workspacePreparation", "READY")), 4096));
            assertEquals(f.plan, admission.prepare(f.created.lookupRef(), f.created.result().sessionRef(), f.plan, "").plan());
            assertEquals(1, f.sessions.size());
        }
    }

    @Test void readableOriginalReceiptDoesNotGrantCurrentResourcePermission() throws Exception {
        try (var f = fixture()) {
            assertEquals(CommandLookup.Status.FOUND, f.access.creationCommand(f.created.lookupRef()).toCompletableFuture().join().status());
            var inspections = new AtomicInteger();
            var denied = f.admission(WorkspaceResourceAdmission.CurrentResourceAccess.deny(), p -> inspections.incrementAndGet());
            assertThrows(IllegalStateException.class, () -> denied.prepare(f.created.lookupRef(), f.created.result().sessionRef(), f.plan, ""));
            assertEquals(0, inspections.get()); assertEmpty(f.data.resolve("catalog-v10/sessions"));
            assertEquals(1, f.sessions.size());
        }
    }

    @Test void resourceRevocationAtTheHeldWCheckPreventsPublication() throws Exception {
        try (var f = fixture()) {
            var checks = new AtomicInteger();
            var admission = f.admission((s, p) -> { if (checks.incrementAndGet() == 2) throw new IllegalStateException("revoked"); }, p -> {});
            assertThrows(IllegalStateException.class, () -> admission.prepare(f.created.lookupRef(), f.created.result().sessionRef(), f.plan, ""));
            assertEmpty(f.data.resolve("catalog-v10/sessions"));
            assertEquals(CommandLookup.Status.FOUND, f.access.creationCommand(f.created.lookupRef()).toCompletableFuture().join().status());
            assertFalse(Files.exists(f.plan.targetRepositoryRoot()));
        }
    }

    @Test void sourceWConflictAndRevokedLocalReadCannotPublishOrAllocateReplacement() throws Exception {
        try (var f = fixture()) {
            var admission = f.admission((s, p) -> {}, p -> {});
            try (var lease = WorkspaceRunLeases.acquireRunLease(f.plan.sourceGitCommonDirectory())) {
                assertThrows(IllegalStateException.class, () -> admission.prepare(f.created.lookupRef(), f.created.result().sessionRef(), f.plan, ""));
            }
            f.readAllowed.set(false);
            assertThrows(IllegalStateException.class, () -> admission.prepare(f.created.lookupRef(), f.created.result().sessionRef(), f.plan, ""));
            assertEmpty(f.data.resolve("catalog-v10/sessions")); assertEquals(1, f.sessions.size());
            f.readAllowed.set(true);
            assertNotNull(admission.prepare(f.created.lookupRef(), f.created.result().sessionRef(), f.plan, ""));
        }
    }

    @Test void sourceChangeDuringOriginalLookupFailsBeforePackagePublicationAndReleasesOnlyNativeAdmission() throws Exception {
        try (var f = fixture()) {
            var scans = new AtomicInteger();
            var admission = f.admission((s, p) -> {}, p -> { if (scans.incrementAndGet() == 2) throw new IllegalStateException("source changed"); });
            assertThrows(IllegalStateException.class, () -> admission.prepare(f.created.lookupRef(), f.created.result().sessionRef(), f.plan, ""));
            assertEmpty(f.data.resolve("catalog-v10/sessions"));
            for (Path path : f.required()) try (var lease = WorkspaceRunLeases.acquireRunLease(path)) { assertNotNull(lease); }
        }
    }

    @Test void unavailableFixedInspectorFailsClosedDespiteValidPermissionAndOriginalReceipt() throws Exception {
        try (var f = fixture()) {
            var admission = f.admission((s, p) -> {}, WorkspaceResourceAdmission.SourceInspection.unavailable());
            assertThrows(IllegalStateException.class, () -> admission.prepare(f.created.lookupRef(), f.created.result().sessionRef(), f.plan, ""));
            assertEmpty(f.data.resolve("catalog-v10/sessions")); assertEquals(1, f.sessions.size());
        }
    }

    Fixture fixture() throws Exception {
        temporary = temporary.toRealPath();
        Path data = temporary.resolve("data");
        Path source = OwnerPrivateStateFiles.privateDirectory(temporary.resolve("source"), "source");
        Path common = OwnerPrivateStateFiles.privateDirectory(source.resolve(".git"), "common");
        Path workspace = OwnerPrivateStateFiles.privateDirectory(source.resolve("workspace"), "workspace");
        AtomicInteger models = new AtomicInteger(); var sessions = new ArrayList<AgentSession>();
        AgentModel model = new AgentModel() {
            public String id() { return "unused-resource-model"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.toolCallingModel(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context, Consumer<ModelStreamEvent> sink) {
                models.incrementAndGet(); throw new AssertionError("Resource preparation must not invoke a model");
            }
        };
        var definition = Agent.builder().id("resource-admission").instructions("unused").model(model).build();
        var owner = new LocalSessionAccess.Owner(turns -> {
            var session = new AgentSession(definition, AgentHarness.builder().build(), AgentRunnerOptions.defaults(), turns);
            sessions.add(session); return session;
        }, Clock.systemUTC());
        var readAllowed = new AtomicBoolean(true);
        var access = owner.access(new CommandIntentInput.IntentActor("local-resource-test", "actor", CommandIntentInput.ActorKind.SERVICE),
                "owner-binding", permission -> permission != LocalSessionAccess.Permission.READ || readAllowed.get());
        var scope = ParentScopeRef.of(access.creationScope().toCompletableFuture().join().scope());
        var created = assertInstanceOf(CommandReply.Accepted.class,
                access.createSession(scope, CreateSessionRequest.defaults(), CommandKey.of("original-create")).toCompletableFuture().join());
        @SuppressWarnings("unchecked") CommandReply.Accepted<CommandReceipt.SessionCreated> receipt = created;
        var store = ProductResourceStore.initializeFresh(data, workspace, PROFILE);
        var ordinary = new ProductSessionStore(temporary.resolve("ordinary"), workspace, PROFILE);
        var id = sessions.get(0).id(); String key = SessionStorageKey.of(id); UUID storeId = store.storeId();
        Path target = temporary.resolve("managed-workspaces").resolve(storeId.toString())
                .resolve(WorkspaceResourceDocuments.digest(source.toString().getBytes(StandardCharsets.UTF_8))).resolve(key);
        var budget = new WorkspaceResourcePlan.MaterializationBudget(1000000,2000000,100,10000,1000000,20,1000,5000,1000,new BigDecimal("0.05"),1);
        var plan = new WorkspaceResourcePlan(storeId,1,id,key,UUID.randomUUID(),source,common,"workspace",Optional.of("main"),"a".repeat(40),true,"b".repeat(64),
                new WorkspaceResourcePlan.CheckoutPolicy(true,true,WorkspaceResourcePlan.AutoCrlf.FALSE,WorkspaceResourcePlan.Eol.LF),target,target.resolve(".git"),target.resolve("workspace"),
                "refs/heads/longo/task",budget,Instant.parse("2026-10-29T00:00:00Z"));
        return new Fixture(data,store,ordinary,owner,access,receipt,plan,sessions,models,readAllowed);
    }
    record Fixture(Path data,ProductResourceStore store,ProductSessionStore ordinary,LocalSessionAccess.Owner owner,
            LocalSessionAccess access,CommandReply.Accepted<CommandReceipt.SessionCreated> created,WorkspaceResourcePlan plan,
            List<AgentSession> sessions,AtomicInteger models,AtomicBoolean readAllowed) implements AutoCloseable {
        WorkspaceResourceAdmission admission(WorkspaceResourceAdmission.CurrentResourceAccess auth,WorkspaceResourceAdmission.SourceInspection inspect) {
            return new WorkspaceResourceAdmission(store,access,auth,inspect);
        }
        List<Path> required() { return List.of(plan.sourceRepositoryRoot(),plan.sourceGitCommonDirectory(),plan.sourceRepositoryRoot().resolve(plan.sourceWorkspaceRelative())); }
        public void close() { owner.end(); sessions.forEach(AgentSession::close); }
    }
    private static void assertEmpty(Path path) throws Exception { try(var entries=Files.list(path)){assertEquals(0,entries.count());} }
}
