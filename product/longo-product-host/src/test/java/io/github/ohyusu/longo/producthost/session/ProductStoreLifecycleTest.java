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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import static org.junit.jupiter.api.Assertions.*;

class ProductStoreLifecycleTest {
    @TempDir Path temporary;
    @org.junit.jupiter.api.BeforeEach void canonicalTemporaryRoot() throws Exception { temporary = temporary.toRealPath(); }
    private static final SessionRef SESSION = SessionRef.of("session-scope", "original-session");
    private static final CommandLookupRef LOOKUP = CommandLookupRef.of("parent-scope", CommandKey.of("original-key"));
    private static final Instant NOW = Instant.parse("2026-10-29T00:00:00Z");
    private static final io.github.ohyusu.longo.producthost.configuration.ProductModelProfile PROFILE =
            io.github.ohyusu.longo.producthost.configuration.ProductModelProfile.parse("deepseek", "deepseek-fixture", "max", 131072, "FIXED");

    @Test void bootstrapUsesTheFrozenFieldOrderAndOrdinaryResourceCodecKeepsItsSortedContract() throws Exception {
        var root=temporary.resolve("ordered");var active=ProductStoreLifecycle.initializeFresh(root);
        String descriptor=Files.readString(root.resolve("store.json"));
        assertTrue(descriptor.startsWith("{\"formatVersion\":1,\"layoutVersion\":1,\"storeId\":\""+active.storeId()+"\",\"canonicalDataDirectory\":"));
        assertTrue(descriptor.endsWith("\"createdAt\":\""+active.createdAt()+"\"}\n"));
        assertTrue(Files.readString(root.resolve("resources/component.json")).startsWith("{\"formatVersion\":1,\"storeId\":\""+active.storeId()+"\",\"bootstrapOperationId\":"));
        var reversed=new java.util.LinkedHashMap<String,Object>();reversed.put("z",1);reversed.put("a",2);
        assertEquals("{\"a\":2,\"z\":1}",new String(WorkspaceResourceDocuments.encode(reversed,100),StandardCharsets.UTF_8));
    }

    @Test void ordinaryAbsentOpenAndForeignFreshCreateNoControlPaths() throws Exception {
        Path absent = temporary.resolve("absent");
        assertThrows(IllegalStateException.class, () -> ProductStoreLifecycle.openExisting(absent));
        assertFalse(Files.exists(absent));
        Path source = privateDir(temporary.resolve("source"));
        assertThrows(NullPointerException.class, () -> ProductResourceStore.initializeFresh(absent, source, null));
        assertFalse(Files.exists(absent));
        Path foreign = privateDir(temporary.resolve("foreign"));
        Files.writeString(foreign.resolve("foreign.txt"), "retain");
        assertThrows(IllegalArgumentException.class, () -> ProductStoreLifecycle.initializeFresh(foreign));
        assertEquals(java.util.Set.of("foreign.txt"), names(foreign));
    }

    @Test void freshOpenAndReinitializeKeepOriginalIdentityAndAllBytes() throws Exception {
        Path root = temporary.resolve("data");
        var first = ProductStoreLifecycle.initializeFresh(root);
        var before = snapshot(root);
        assertEquals(first, ProductStoreLifecycle.openExisting(root));
        assertEquals(first, ProductStoreLifecycle.initializeFresh(root));
        assertEquals(before, snapshot(root));
        try (var paths = Files.walk(root)) {
            assertEquals(9, paths.filter(path -> path.getFileName().toString().equals("component.json")).count());
        }
    }

    @Test void twoFreshContendersPublishOnlyOneStoreOperation() throws Exception {
        Path root = temporary.resolve("data");
        var gate = new java.util.concurrent.CountDownLatch(1);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> {gate.await(); return ProductStoreLifecycle.initializeFresh(root);});
            var b = pool.submit(() -> {gate.await(); return ProductStoreLifecycle.initializeFresh(root);});
            gate.countDown();
            assertEquals(a.get(10, java.util.concurrent.TimeUnit.SECONDS), b.get(10, java.util.concurrent.TimeUnit.SECONDS));
        } finally { pool.shutdownNow(); }
    }

    @Test void initializingAndMissingComponentCannotBeRepairedByOrdinaryOpen() throws Exception {
        Path root = temporary.resolve("data");
        var original = ProductStoreLifecycle.initializeFresh(root);
        Files.write(root.resolve("store.json"), original.descriptor(false));
        var before = snapshot(root);
        assertThrows(IllegalStateException.class, () -> ProductStoreLifecycle.openExisting(root));
        assertEquals(before, snapshot(root));
        assertEquals(original, ProductStoreLifecycle.initializeFresh(root));
        Files.delete(root.resolve("resources/component.json"));
        before = snapshot(root);
        assertThrows(RuntimeException.class, () -> ProductStoreLifecycle.openExisting(root));
        assertThrows(RuntimeException.class, () -> ProductStoreLifecycle.initializeFresh(root));
        assertEquals(before, snapshot(root));
    }

    @Test void completeInitialTemporaryResumesOriginalIdentityAndPartialKnownPrefixCanRestart() throws Exception {
        Path root = privateDir(temporary.resolve("data"));
        var original = new ProductStoreLifecycle.Active(root, UUID.randomUUID(), UUID.randomUUID(), "2024-02-29T23:59:59.123Z");
        privateWrite(root.resolve("store.initializing.tmp"), original.descriptor(false));
        assertEquals(original, ProductStoreLifecycle.initializeFresh(root));
        Path second = privateDir(temporary.resolve("partial"));
        var incomplete = new ProductStoreLifecycle.Active(second, UUID.randomUUID(), UUID.randomUUID(), "2024-02-29T23:59:59.123Z");
        privateWrite(second.resolve("store.initializing.tmp"), java.util.Arrays.copyOf(incomplete.descriptor(false), 50));
        var resumed = ProductStoreLifecycle.initializeFresh(second);
        assertNotEquals(incomplete.storeId(), resumed.storeId());
        assertFalse(Files.exists(second.resolve("store.initializing.tmp")));
    }

    @Test void finiteInitialScannerAcceptsEveryBytePrefixAndRejectsImpossibleSlots() throws Exception {
        Path root = temporary.resolve("路径-\"-11111111-1111-4111-8111-111111111111");
        var original = new ProductStoreLifecycle.Active(root, UUID.randomUUID(), UUID.randomUUID(), "2024-02-29T23:59:59.123Z");
        byte[] bytes = original.descriptor(false);
        for (int cut=0; cut<bytes.length; cut++) assertTrue(ProductStoreLifecycle.initialPrefix(java.util.Arrays.copyOf(bytes, cut), root), "cut="+cut);
        assertFalse(ProductStoreLifecycle.initialPrefix(bytes, root));
        String json = new String(bytes, StandardCharsets.UTF_8);
        for (String bad : List.of(json.replace("formatVersion", "formatXersion"), json.replace("2024-02-29", "2023-02-29"),
                json.replace("T23:59", "T24:59"), json.replace("2024-02-29", "0000-02-29"), json.replace("INITIALIZING", "UNINITIALIZ"), json.replace("resourcePreparation", "resourcePreparatioX"),
                json.replace(original.storeId().toString(),original.storeId().toString().substring(0,14)+"3"+original.storeId().toString().substring(15)))) {
            byte[] truncated = bad.substring(0,bad.length()-1).getBytes(StandardCharsets.UTF_8);
            assertFalse(ProductStoreLifecycle.initialPrefix(truncated,root),bad);
        }
    }

    @Test void foreignOrInvalidTemporaryIsPreservedAndActiveTempRequiresExplicitResume() throws Exception {
        Path root = privateDir(temporary.resolve("invalid"));
        byte[] invalid="{\"foreign\":1}".getBytes(StandardCharsets.UTF_8);
        privateWrite(root.resolve("store.initializing.tmp"),invalid);
        assertThrows(RuntimeException.class,()->ProductStoreLifecycle.initializeFresh(root));
        assertArrayEquals(invalid,Files.readAllBytes(root.resolve("store.initializing.tmp")));
        Path activeRoot=temporary.resolve("active");
        var active=ProductStoreLifecycle.initializeFresh(activeRoot);
        privateWrite(activeRoot.resolve("store.activating.tmp"),java.util.Arrays.copyOf(active.descriptor(true),55));
        var before=snapshot(activeRoot);
        assertThrows(IllegalStateException.class,()->ProductStoreLifecycle.openExisting(activeRoot));
        assertEquals(before,snapshot(activeRoot));
        assertEquals(active,ProductStoreLifecycle.initializeFresh(activeRoot));
        assertFalse(Files.exists(activeRoot.resolve("store.activating.tmp")));
    }

    @Test void acceptedCreationPublishesOnePreparingPackageAndNoManagedTarget() throws Exception {
        var f=fixture();
        var creation=verified(receipt("create-command"),SESSION);
        assertEquals(java.util.Set.of(),names(f.data.resolve("catalog-v10/sessions")));
        var reopened=ProductResourceStore.openExisting(f.data,f.source,PROFILE);
        var committed=reopened.publishPreparing(creation,f.plan,"");
        assertEquals(f.plan,committed.plan());
        byte[] before=Files.readAllBytes(committed.originalPackage().resolve("resource-binding.json"));
        assertEquals(committed.digest(),reopened.publishPreparing(creation,f.plan,"").digest());
        assertArrayEquals(before,Files.readAllBytes(committed.originalPackage().resolve("resource-binding.json")));
        assertEquals(java.util.Set.of(f.plan.ownerKey()),names(f.data.resolve("catalog-v10/sessions")));
        assertFalse(Files.exists(f.plan.targetRepositoryRoot()));
        assertFalse(io.github.ohyusu.longo.harness.session.SessionStore.class.isInstance(reopened));
    }

    @Test void changedOriginalCreationAndSpecCannotReplacePublishedPreparingPackage() throws Exception {
        var f=fixture(); var creation=verified(receipt("create-command"),SESSION);
        f.store.publishPreparing(creation,f.plan,""); var before=snapshot(f.data);
        assertThrows(RuntimeException.class,()->f.store.publishPreparing(verified(receipt("other-command"),SESSION),f.plan,""));
        assertThrows(RuntimeException.class,()->f.store.publishPreparing(creation,f.plan,"other-profile"));
        assertEquals(before,snapshot(f.data));
    }

    @Test void originalPartialStageIsPreservedAndNeverBecomesAnIndependentSession() throws Exception {
        var f=fixture();
        Path stage=privateDir(f.data.resolve("catalog-v10/staging").resolve(f.plan.ownerKey()+"-"+f.plan.resourceOperationId()));
        byte[] original="partial-foreign-plan".getBytes(StandardCharsets.UTF_8);
        privateWrite(stage.resolve("resource-plan.json.preparing"),original);
        assertThrows(RuntimeException.class,()->f.store.publishPreparing(verified(receipt("create-command"),SESSION),f.plan,""));
        assertArrayEquals(original,Files.readAllBytes(stage.resolve("resource-plan.json.preparing")));
        assertEquals(java.util.Set.of(),names(f.data.resolve("catalog-v10/sessions")));
        assertFalse(Files.exists(f.plan.targetRepositoryRoot()));
    }

    @ParameterizedTest
    @EnumSource(ProductModelProfile.OutputBudgetMode.class)
    void samePreparedPackageKeepsItsOriginalResolvedModelAndBudgetModeAfterRestart(ProductModelProfile.OutputBudgetMode mode) throws Exception {
        var profile = new ProductModelProfile(PROFILE.provider(), PROFILE.model(), PROFILE.reasoningEffort(),
                PROFILE.maxOutputTokens(), mode);
        var f=fixture(SessionId.of("owner"),profile);var creation=verified(receipt("create-command"),SESSION);
        var published=f.store.publishPreparing(creation,f.plan,"");
        byte[] original=Files.readAllBytes(published.originalPackage().resolve("metadata.json"));
        var metadata = WorkspaceResourceDocuments.read(original, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
        var resolved = metadata.get("creationOrigin").get("initialCreationSpec").get("resolvedInitialModelProfile");
        assertEquals(mode.name(), resolved.get("outputBudgetMode").stringValue());
        Path staged=f.data.resolve("catalog-v10/staging").resolve(f.plan.ownerKey()+"-"+f.plan.resourceOperationId());
        Files.move(published.originalPackage(),staged,StandardCopyOption.ATOMIC_MOVE);
        var changed = new ProductModelProfile(PROFILE.provider(), "deepseek-changed", "high", 65536,
                mode == ProductModelProfile.OutputBudgetMode.FIXED
                ? ProductModelProfile.OutputBudgetMode.PROVIDER_MANAGED : ProductModelProfile.OutputBudgetMode.FIXED);
        var reopened=ProductResourceStore.openExisting(f.data,f.source,changed);
        var restored=reopened.publishPreparing(creation,f.plan,"");
        assertArrayEquals(original,Files.readAllBytes(restored.originalPackage().resolve("metadata.json")));
        assertFalse(Files.exists(staged));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "null", "unknown"})
    void resourceReplayRejectsMissingOrInvalidBudgetMode(String invalidMode) throws Exception {
        var f=fixture(); var creation=verified(receipt("create-command"),SESSION);
        Path path=f.store.publishPreparing(creation,f.plan,"").originalPackage().resolve("metadata.json");
        var metadata = WorkspaceResourceDocuments.read(Files.readAllBytes(path), WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
        var profile = (tools.jackson.databind.node.ObjectNode) metadata.get("creationOrigin")
                .get("initialCreationSpec").get("resolvedInitialModelProfile");
        assertEquals("FIXED", profile.get("outputBudgetMode").stringValue());
        switch (invalidMode) {
            case "missing" -> profile.remove("outputBudgetMode");
            case "null" -> profile.putNull("outputBudgetMode");
            default -> profile.put("outputBudgetMode", "INFER");
        }
        byte[] changed = WorkspaceResourceDocuments.encode(metadata, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
        Files.write(path, changed);
        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> f.store.publishPreparing(creation,f.plan,""));
        switch (invalidMode) {
            case "missing" -> {
                assertInstanceOf(IllegalStateException.class, failure);
                assertEquals("session.creation-conflict", failure.getMessage());
            }
            case "null" -> {
                assertInstanceOf(IllegalArgumentException.class, failure);
                assertEquals("Invalid resource document", failure.getMessage());
            }
            default -> {
                assertInstanceOf(IllegalArgumentException.class, failure);
                assertTrue(failure.getMessage().endsWith("OutputBudgetMode.INFER"));
            }
        }
        assertArrayEquals(changed, Files.readAllBytes(path));
    }

    @Test void unknownPublishedMetadataCannotBecomeAValidReplay() throws Exception {
        var f=fixture();var creation=verified(receipt("create-command"),SESSION);
        Path metadata=f.store.publishPreparing(creation,f.plan,"").originalPackage().resolve("metadata.json");
        String original=Files.readString(metadata);
        byte[] foreign=(original.substring(0,original.length()-1)+",\"foreign\":true}").getBytes(StandardCharsets.UTF_8);
        Files.write(metadata,foreign);
        assertThrows(IllegalStateException.class,()->f.store.publishPreparing(creation,f.plan,""));
        assertArrayEquals(foreign,Files.readAllBytes(metadata));
    }

    @Test void invalidCreationFactsAreRejectedByObservationAndControlNotOnlyPublicationReplay() throws Exception {
        var f=fixture(); var creation=verified(receipt("create-command"),SESSION);
        var committed=f.store.publishPreparing(creation,f.plan,"");
        Path path=committed.originalPackage().resolve("metadata.json");
        byte[] original=Files.readAllBytes(path);
        for (String defect : List.of("missingRevision","negativeRevision","unknownField","missingBudgetMode")) {
            var root=(tools.jackson.databind.node.ObjectNode) WorkspaceResourceDocuments.read(original,WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
            switch (defect) {
                case "missingRevision" -> root.remove("bindingRevision");
                case "negativeRevision" -> root.put("bindingRevision",-1);
                case "unknownField" -> root.put("unexpected",true);
                case "missingBudgetMode" -> ((tools.jackson.databind.node.ObjectNode)root.get("creationOrigin")
                    .get("initialCreationSpec").get("resolvedInitialModelProfile")).remove("outputBudgetMode");
                default -> throw new AssertionError(defect);
            }
            byte[] invalid=WorkspaceResourceDocuments.encode(root,WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
            Files.write(path,invalid);
            assertThrows(RuntimeException.class,()->f.store.readResourceCreation(f.plan.ownerSessionId()),defect);
            assertThrows(RuntimeException.class,()->f.store.readCommittedResourcePlan(f.plan.ownerSessionId(),creation),defect);
            assertThrows(RuntimeException.class,()->f.store.withResourceControl(committed,()->{
                throw new AssertionError("Invalid metadata reached original resource control");
            }),defect);
            assertArrayEquals(invalid,Files.readAllBytes(path));
            assertFalse(Files.exists(f.plan.targetRepositoryRoot()));
        }
        Files.write(path,original);
        assertEquals(committed.digest(),f.store.readCommittedResourcePlan(f.plan.ownerSessionId(),creation).digest());
        assertEquals("checked", f.store.withResourceControl(committed,()->"checked"));
    }

    @Test void existingOnlyLockNeverCreatesAndUncertainOperationStaysFenced() throws Exception {
        Path root=privateDir(temporary.resolve("locks"));Path lock=root.resolve("store.lock");
        assertThrows(java.io.IOException.class,()->OwnerPrivateStateFiles.withExistingLock(lock,"test",()->null));
        assertFalse(Files.exists(lock));
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        assertThrows(java.io.IOException.class,()->OwnerPrivateStateFiles.withLock(lock,"test",()->{
            var failure=new java.io.IOException("synthetic publication uncertainty");
            OwnerPrivateStateFiles.retainUncertainOperation(lock,failure);throw failure;
        }));
        assertThrows(java.io.IOException.class,()->OwnerPrivateStateFiles.withExistingLock(lock,"test",()->calls.incrementAndGet()));
        assertEquals(0,calls.get());
        assertTrue(Files.exists(lock));
    }

    @Test void exactOwnerIdentitySurvivesOriginalPreparingPublicationAndReplay() throws Exception {
        List<SessionId> owners = List.of(SessionId.of("owner-\ud800"), SessionId.of("owner-\udc00"), SessionId.of("owner-?"));
        java.util.Set<String> expectedPackages = new java.util.HashSet<>();
        int index = 0;
        for (SessionId owner : owners) {
            var f = fixture(owner);
            var session = SessionRef.of("session-scope", "original-owner-" + index);
            var creation = verified(receipt("owner-key-command-" + index, session), session);
            var first = f.store.publishPreparing(creation, f.plan, "");
            Path exactPackage = f.data.resolve("catalog-v10/sessions").resolve(f.plan.ownerKey());
            assertEquals(exactPackage, first.originalPackage());
            assertEquals(owner, first.plan().ownerSessionId());
            assertTrue(expectedPackages.add(f.plan.ownerKey()), "Every exact owner needs a distinct package");
            var originalBytes = snapshot(exactPackage);
            assertEquals(first.digest(), f.store.publishPreparing(creation, f.plan, "").digest());
            var reopened = ProductResourceStore.openExisting(f.data, f.source, PROFILE);
            var replay = reopened.publishPreparing(creation, f.plan, "");
            assertEquals(first.plan(), replay.plan());
            assertEquals(first.originalPackage(), replay.originalPackage());
            assertEquals(originalBytes, snapshot(exactPackage));
            assertTrue(Files.isRegularFile(f.data.resolve("catalog-v10/locks").resolve(f.plan.ownerKey() + ".lock")));
            assertFalse(Files.exists(f.plan.targetRepositoryRoot()));
            index++;
        }
        assertEquals(3, expectedPackages.size());
        assertEquals(expectedPackages, names(temporary.resolve("data/catalog-v10/sessions")));
        assertEquals(java.util.Set.of("deletions"), names(temporary.resolve("data/catalog-v10/staging")));
    }

    private Fixture fixture() throws Exception {
        return fixture(SessionId.of("owner"));
    }

    private Fixture fixture(SessionId owner) throws Exception {
        return fixture(owner, PROFILE);
    }

    private Fixture fixture(SessionId owner, ProductModelProfile profile) throws Exception {
        Path data=temporary.resolve("data"); Path source=privateDir(temporary.resolve("source"));
        var store=ProductResourceStore.initializeFresh(data,source,profile);
        String key=SessionStorageKey.of(owner); UUID id=store.storeId();
        Path target=data.getParent().resolve("managed-workspaces").resolve(id.toString())
                .resolve(WorkspaceResourceDocuments.digest(source.toString().getBytes(StandardCharsets.UTF_8))).resolve(key);
        var budget=new WorkspaceResourcePlan.MaterializationBudget(1_000_000,2_000_000,100,10_000,1_000_000,20,1000,60_000,1000,new BigDecimal("0.05"),1);
        var plan=new WorkspaceResourcePlan(id,1,owner,key,UUID.randomUUID(),source,source.resolve(".git"),".",Optional.of("main"),"a".repeat(40),true,"b".repeat(64),
                new WorkspaceResourcePlan.CheckoutPolicy(true,true,WorkspaceResourcePlan.AutoCrlf.FALSE,WorkspaceResourcePlan.Eol.LF),target,target.resolve(".git"),target,
                "refs/heads/compileflow/task",budget,NOW);
        return new Fixture(data,source,store,plan);
    }
    private record Fixture(Path data,Path source,ProductResourceStore store,WorkspaceResourcePlan plan){}
    private static Path privateDir(Path path)throws Exception{return OwnerPrivateStateFiles.privateDirectory(path,"test");}
    private static void privateWrite(Path path,byte[] bytes)throws Exception{Files.write(path,bytes);OwnerPrivateStateFiles.ownerOnlyFile(path);}
    private static java.util.Set<String> names(Path path)throws Exception{try(var files=Files.list(path)){return files.map(p->p.getFileName().toString()).collect(java.util.stream.Collectors.toSet());}}
    private static java.util.Map<String,String> snapshot(Path root)throws Exception{
        var result=new java.util.TreeMap<String,String>();
        try(var paths=Files.walk(root)){for(Path path:paths.toList())result.put(root.relativize(path).toString(),Files.isDirectory(path)?"directory":java.util.HexFormat.of().formatHex(Files.readAllBytes(path)));}
        return result;
    }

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
        return receipt(commandId, SESSION);
    }

    private static CommandReceipt receipt(String commandId, SessionRef assigned) {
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
                EffectiveProfile.of(value, ProfileCodec.encode(value).digest()), CommandReceipt.SessionCreated.of(assigned));
    }
}
