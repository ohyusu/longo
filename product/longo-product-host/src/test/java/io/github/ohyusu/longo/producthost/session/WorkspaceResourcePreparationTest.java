package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.profile.GuaranteeRef;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.ProfileCodec;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class WorkspaceResourcePreparationTest {
    @TempDir Path temporary;
    private static final SessionRef SESSION = SessionRef.of("session-scope", "original-session");
    private static final CommandLookupRef LOOKUP = CommandLookupRef.of("parent-scope", CommandKey.of("original-key"));
    private static final Instant NOW = Instant.parse("2026-10-29T00:00:00Z");

    @Test void canonicalPlanPreservesMalformedOwnerWithoutAliasesOrCyclicDigest() throws Exception {
        var f = fixture(SessionId.of("owner-\ud800"));
        byte[] bytes = WorkspaceResourceDocuments.plan(f.plan);
        assertEquals(f.plan, WorkspaceResourceDocuments.readPlan(bytes));
        String wire = new String(bytes, StandardCharsets.UTF_8);
        assertTrue(wire.contains("utf16be"));
        assertTrue(f.plan.ownerKey().startsWith("u16-"));
        String owner = new String(WorkspaceResourceDocuments.owner(f.plan), StandardCharsets.UTF_8);
        assertFalse(owner.contains("planDigest"));
        assertFalse(owner.contains("ownerRecordDigest"));
        assertTrue(wire.contains(WorkspaceResourceDocuments.digest(WorkspaceResourceDocuments.owner(f.plan))));
    }

    @Test void unknownOrContradictoryFieldsAndOversizeDocumentsAreRejected() throws Exception {
        var f = fixture(SessionId.of("owner"));
        String original = new String(WorkspaceResourceDocuments.plan(f.plan), StandardCharsets.UTF_8);
        for (String invalid : List.of(original.replace("\"formatVersion\":2", "\"formatVersion\":99"),
                original.replace("\"sourceDirty\":true", "\"sourceDirty\":\"true\""),
                original.substring(0, original.length()-1) + ",\"foreign\":true}",
                original.replace("ISOLATED_REPOSITORY", "WORKTREE"),
                original.replace("refs/heads/longo/task", "refs/heads/longo/unrelated"),
                original.replace("\"component\":\"catalog\"", "\"component\":\"resources\""))) {
            assertThrows(RuntimeException.class, () -> WorkspaceResourceDocuments.readPlan(invalid.getBytes(StandardCharsets.UTF_8)));
        }
        assertThrows(RuntimeException.class, () -> WorkspaceResourceDocuments.readPlan(new byte[32769]));
    }

    @Test void stagingIsIdempotentAndNeverTouchesManagedTargetOrAllocatesAnotherSession() throws Exception {
        var f = fixture(SessionId.of("owner"));
        var verified = verified(receipt("create-command"), SESSION);
        f.participant.stage(f.stage, verified, f.plan);
        byte[] first = Files.readAllBytes(f.stage.resolve("resource-plan.json"));
        f.participant.stage(f.stage, verified, f.plan);
        assertArrayEquals(first, Files.readAllBytes(f.stage.resolve("resource-plan.json")));
        assertFalse(Files.exists(f.plan.targetRepositoryRoot()));
        try (var names = Files.list(f.packages)) { assertEquals(0, names.count()); }
        assertThrows(RuntimeException.class, () -> f.participant.readPublished(f.plan.ownerSessionId(), verified,
                f.plan.resourceOperationId(), WorkspaceResourceDocuments.digest(first)));
    }

    @Test void originalPackagePublicationAndFreshParticipantRestoreExactlyOnePlan() throws Exception {
        var f = fixture(SessionId.of("owner"));
        var creation = verified(receipt("create-command"), SESSION);
        f.participant.stage(f.stage, creation, f.plan);
        String planDigest = WorkspaceResourceDocuments.digest(WorkspaceResourceDocuments.plan(f.plan));
        var relation = java.util.Map.of("kind", "OWNED", "ownerSessionId", WorkspaceResourceDocuments.text(f.plan.ownerSessionId().value()),
                "ownerKey", f.plan.ownerKey(), "resourceOperationId", f.plan.resourceOperationId().toString(),
                "planDigest", planDigest, "executionWorkspace", f.plan.executionWorkspace().toString(), "workspacePreparation", "PREPARING");
        byte[] metadata = WorkspaceResourceDocuments.encode(java.util.Map.of("formatVersion", 10, "storeId", f.plan.storeId().toString(),
                "sessionId", WorkspaceResourceDocuments.text(f.plan.ownerSessionId().value()), "storageKey", f.plan.ownerKey(),
                "resourceRelation", relation), 32768);
        OwnerPrivateStateFiles.atomicCreate(f.stage.resolve("metadata.json"), "Test original-store metadata",
                output -> output.write(metadata));
        Path published = f.packages.resolve(f.plan.ownerKey());
        // Unit fixture performs only the original package's one atomic publication; it is not a full S1/store qualification.
        Files.move(f.stage, published, StandardCopyOption.ATOMIC_MOVE);
        OwnerPrivateStateFiles.forceDirectory(f.packages);
        String digest = WorkspaceResourceDocuments.digest(WorkspaceResourceDocuments.plan(f.plan));
        var restored = new WorkspaceResourcePreparation(f.data, f.staging, f.packages)
                .readPublished(f.plan.ownerSessionId(), verified(receipt("create-command"), SESSION),
                        f.plan.resourceOperationId(), digest);
        assertEquals(f.plan, restored.plan());
        assertEquals(published, restored.originalPackage());
        assertEquals(digest, restored.digest());
        assertThrows(RuntimeException.class, () -> f.participant.readPublished(f.plan.ownerSessionId(),
                verified(receipt("another-command"), SESSION), f.plan.resourceOperationId(), digest));
        assertThrows(RuntimeException.class, () -> f.participant.readPublished(f.plan.ownerSessionId(), creation,
                UUID.randomUUID(), digest));
        assertFalse(Files.exists(f.plan.targetRepositoryRoot()));
    }

    @Test void durablePreparedPrefixResumesWithoutChangingOriginalBytes() throws Exception {
        var f = fixture(SessionId.of("owner"));
        byte[] expected = WorkspaceResourceDocuments.plan(f.plan);
        OwnerPrivateStateFiles.atomicCreate(f.stage.resolve("resource-plan.json.preparing"), "Original prepared plan",
                output -> output.write(expected));
        f.participant.stage(f.stage, verified(receipt("create-command"), SESSION), f.plan);
        assertArrayEquals(expected, Files.readAllBytes(f.stage.resolve("resource-plan.json")));
        assertFalse(Files.exists(f.stage.resolve("resource-plan.json.preparing")));
    }

    @Test void foreignOrPartialPrefixIsPreservedAndNeverAdopted() throws Exception {
        var f = fixture(SessionId.of("owner"));
        byte[] foreign = "foreign-original-bytes".getBytes(StandardCharsets.UTF_8);
        Path conflict = f.stage.resolve("resource-plan.json.preparing");
        OwnerPrivateStateFiles.atomicCreate(conflict, "Foreign prepared plan", output -> output.write(foreign));
        assertThrows(RuntimeException.class, () -> f.participant.stage(f.stage,
                verified(receipt("create-command"), SESSION), f.plan));
        assertArrayEquals(foreign, Files.readAllBytes(conflict));
        assertFalse(Files.exists(f.stage.resolve("resource-binding.json")));
        assertFalse(Files.exists(f.plan.targetRepositoryRoot()));
    }

    @Test void differentCreationCannotReplaceOriginalPreparingBinding() throws Exception {
        var f = fixture(SessionId.of("owner"));
        f.participant.stage(f.stage, verified(receipt("create-command"), SESSION), f.plan);
        byte[] original = Files.readAllBytes(f.stage.resolve("resource-binding.json"));
        assertThrows(RuntimeException.class, () -> f.participant.stage(f.stage,
                verified(receipt("another-command"), SESSION), f.plan));
        assertArrayEquals(original, Files.readAllBytes(f.stage.resolve("resource-binding.json")));
    }

    @Test void originalLookupAbsenceOrAnotherTargetDoesNotBecomeCreationProof() {
        var cut = ReadCut.of("parent-scope", 1, "view", NOW);
        var absent = CommandLookup.absent("parent-scope", cut, ReceiptCoverage.of(1));
        assertThrows(RuntimeException.class, () -> verifier(absent).verify(LOOKUP, SESSION).toCompletableFuture().join());
        assertThrows(RuntimeException.class, () -> verified(receipt("create-command"), SessionRef.of("other", "other")));
    }

    @Test void legacyCatalogAndRedirectedPackageCannotAcquireResourceParticipant() throws Exception {
        Path data = privateDir(temporary.resolve("data"));
        Path oldStage = privateDir(data.resolve("catalog-v9/staging"));
        Path oldPackages = privateDir(data.resolve("catalog-v9/sessions"));
        assertThrows(IllegalArgumentException.class, () -> new WorkspaceResourcePreparation(data, oldStage, oldPackages));
        var f = fixture(SessionId.of("owner"));
        Path link = f.staging.resolve("redirect");
        Files.createSymbolicLink(link, f.stage);
        assertThrows(IllegalArgumentException.class, () -> f.participant.stage(link,
                verified(receipt("create-command"), SESSION), f.plan));
    }

    private Fixture fixture(SessionId owner) throws Exception {
        Path data = privateDir(temporary.resolve("data-" + UUID.randomUUID()));
        Path staging = privateDir(data.resolve("catalog-v10/staging"));
        Path packages = privateDir(data.resolve("catalog-v10/sessions"));
        Path stage = privateDir(staging.resolve("stage-original"));
        Path source = privateDir(temporary.resolve("source-" + UUID.randomUUID()));
        String ownerKey = SessionStorageKey.of(owner);
        UUID store = UUID.randomUUID();
        Path target = data.getParent().resolve("managed-workspaces").resolve(store.toString())
                .resolve(WorkspaceResourceDocuments.digest(source.toString().getBytes(StandardCharsets.UTF_8))).resolve(ownerKey);
        var budget = new WorkspaceResourcePlan.MaterializationBudget(1_000_000, 2_000_000, 100, 10_000,
                1_000_000, 20, 1000, 60_000, 1000, new BigDecimal("0.05"), 1);
        var plan = new WorkspaceResourcePlan(store, 1, owner, ownerKey, UUID.randomUUID(), source, source.resolve(".git"),
                ".", Optional.of("main"), "a".repeat(40), true, "b".repeat(64),
                new WorkspaceResourcePlan.CheckoutPolicy(true, true, WorkspaceResourcePlan.AutoCrlf.FALSE,
                        WorkspaceResourcePlan.Eol.LF), target, target.resolve(".git"), target,
                "refs/heads/longo/task", budget, NOW);
        return new Fixture(data, staging, packages, stage, plan, new WorkspaceResourcePreparation(data, staging, packages));
    }
    private static Path privateDir(Path path) throws Exception { return OwnerPrivateStateFiles.privateDirectory(path, "Test original store"); }
    private record Fixture(Path data, Path staging, Path packages, Path stage, WorkspaceResourcePlan plan,
            WorkspaceResourcePreparation participant) { }
    private static WorkspaceResourceCreation.Verified verified(CommandReceipt receipt, SessionRef expected) {
        return verifier(CommandLookup.found("parent-scope", ReadCut.of("parent-scope", 1, "view", NOW),
                ReceiptCoverage.of(1), CommandView.of(receipt, Optional.empty())))
                .verify(LOOKUP, expected).toCompletableFuture().join();
    }
    private static WorkspaceResourceCreation verifier(CommandLookup observed) {
        SessionAccess access = (SessionAccess) Proxy.newProxyInstance(SessionAccess.class.getClassLoader(),
                new Class<?>[] {SessionAccess.class}, (proxy, method, args) -> {
                    if (!method.getName().equals("creationCommand") || !LOOKUP.equals(args[0]))
                        throw new AssertionError("Only the original lookup is authorized by this unit fixture");
                    return CompletableFuture.completedFuture(observed);
                });
        return new WorkspaceResourceCreation(access);
    }
    private static CommandReceipt receipt(String commandId) {
        var limits = EffectiveProfile.Limits.of(EffectiveProfile.SessionLimits.of(2, 1, 1, 1000, 16_777_216, 8, 2, 0),
                EffectiveProfile.ObservationLimits.of(100, 4_194_304, 300, 300, 32), EffectiveProfile.MaterialLimits.of(16_777_216));
        List<String> materials = List.of("cfa.control-authority-ack/1", "cfa.control-integrity-conflict/1",
                "cfa.control-never-claimed-closure/1", "cfa.session-atomic-control/1", "cfa.turn-barrier/1",
                "compileflow-agent.command-material/v1", "compileflow-agent.command-trust/v1",
                "compileflow-agent.effect-evidence/v1", "compileflow-agent.message-payload/v1",
                "compileflow-agent.output-artifact/v1", "compileflow-agent.release/v1",
                "compileflow-agent.runtime-attestation/v1", "compileflow-agent.runtime-compatibility/v1",
                "compileflow-agent.runtime-descriptor/v1", "compileflow-agent.session-binding/v1",
                "compileflow-agent.step-material/v1", "compileflow-agent.tool-result-payload/v1");
        var formats = EffectiveProfile.Formats.of("1", List.of("1"), "cfa.command-intent/1", List.of("cfa.command-intent/1"),
                "cfa.effective-profile/1", List.of("cfa.effective-profile/1"), materials, materials);
        var guarantees = List.of("cfa.cancel.before-start-zero-dispatch", "cfa.cancel.explicit-ack",
                "cfa.command.original-receipt", "cfa.command.scope-authoritative-lookup", "cfa.observation.consistent-cut",
                "cfa.retention.open-scope-key-preservation", "cfa.session.parent-create-recovery", "cfa.session.serial-history-at-start")
                .stream().map(name -> GuaranteeRef.of(name, 1)).toList();
        var value = EffectiveProfile.Value.of("local-owner-session", List.of(),
                EffectiveProfile.LocalExecution.of("incarnation", List.of(EffectiveProfile.Action.CANCEL_TURN,
                        EffectiveProfile.Action.CLOSE_NEW_WORK, EffectiveProfile.Action.SEAL_COMMANDS, EffectiveProfile.Action.SUBMIT)),
                guarantees, limits, EffectiveProfile.LocalRetention.of(), EffectiveProfile.LocalControlRecovery.of(), formats);
        return CommandReceipt.of(CommandRef.of("parent-scope", commandId), CommandReceipt.Kind.CREATE_SESSION,
                IntentFingerprint.of("cfa.command-intent/1", "sha256:" + "c".repeat(64)), 1, NOW,
                EffectiveProfile.of(value, ProfileCodec.encode(value).digest()), CommandReceipt.SessionCreated.of(SESSION));
    }
}
