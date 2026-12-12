package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

/** Original authority/retained-W protocol tests. These do not qualify Git FF or process settlement. */
class WorkspaceResourceDeliveryProtocolTest {
    @TempDir Path temporary;

    @Test void deliveryActionCannotBorrowTheCreationGrantAndUsesItsOriginalStringIdentity() throws Exception {
        try (var f = fixture()) {
            var plan = cleanPlan(f.plan()); var authority = authority(plan, "deliver/original:1");
            authority.validateAgainst(plan);
            assertEquals(authority, WorkspaceResourceDeliveryAuthority.read(authority.canonicalBytes()));
            var group = group(f.data(), plan, authority);
            assertEquals(authority.requiredWorkspaces(), group.requiredWorkspaces());
            assertTrue(group.operationDirectory().toString().contains("/deliveries/"));
            assertNotEquals(group.operationDirectory(), group(f.data(), plan, authority(plan, "deliver/original:2")).operationDirectory());
            assertThrows(IllegalStateException.class, () -> new WorkspaceResourceGroup.Identity(f.data(), plan.storeId(),
                    plan.ownerSessionId(), plan.ownerKey(), plan.resourceOperationId(), group.planDigest(), UUID.randomUUID(),
                    UUID.randomUUID(), WorkspaceResourceAttempt.Action.DELIVERY_IMPORT_AND_FF, group.requiredWorkspaces()));
            assertThrows(IllegalStateException.class, () -> new WorkspaceResourceGroup.Identity(f.data(), plan.storeId(),
                    plan.ownerSessionId(), plan.ownerKey(), plan.resourceOperationId(), group.planDigest(), UUID.randomUUID(),
                    UUID.randomUUID(), WorkspaceResourceAttempt.Action.SNAPSHOT_IMPORT, group.requiredWorkspaces(), Optional.of(authority)));
            assertThrows(IllegalStateException.class, () -> WorkspaceResourceGroup.required(plan, WorkspaceResourceAttempt.Action.DELIVERY_IMPORT_AND_FF));
        }
    }

    @Test void restartReusesOnlyTheCompletePreparingGroupForEachOriginalAuthority() throws Exception {
        try (var f = fixture()) {
            var plan = cleanPlan(f.plan());
            var delivery = group(f.data(), plan, authority(plan, "restart-delivery"));
            var action = WorkspaceResourceAttempt.Action.SNAPSHOT_IMPORT;
            var resource = new WorkspaceResourceGroup.Identity(f.data(), plan.storeId(), plan.ownerSessionId(),
                    plan.ownerKey(), plan.resourceOperationId(), delivery.planDigest(), UUID.randomUUID(), UUID.randomUUID(),
                    action, WorkspaceResourceGroup.required(plan, action));
            for (var identity : List.of(resource, delivery)) {
                OwnerPrivateStateFiles.privateDirectory(identity.operationDirectory(), "restart fixture");
                var original = WorkspaceResourceGroup.begin(identity);
                var path = identity.groupPath();
                byte[] expected = Files.readAllBytes(path);
                Path pending = path.resolveSibling("group.json.preparing");
                Files.move(path, pending, StandardCopyOption.ATOMIC_MOVE);
                var restarted = new WorkspaceResourceGroup.Identity(identity.dataDirectory(), identity.storeId(),
                        identity.ownerSessionId(), identity.ownerKey(), identity.resourceOperationId(), identity.planDigest(),
                        UUID.randomUUID(), UUID.randomUUID(), identity.action(), identity.requiredWorkspaces(), identity.deliveryAuthority());
                var foreign = new WorkspaceResourceGroup.Identity(identity.dataDirectory(), UUID.randomUUID(),
                        identity.ownerSessionId(), identity.ownerKey(), identity.resourceOperationId(), identity.planDigest(),
                        UUID.randomUUID(), UUID.randomUUID(), identity.action(), identity.requiredWorkspaces(), identity.deliveryAuthority());
                assertThrows(IllegalStateException.class, () -> WorkspaceResourceGroup.begin(foreign));
                assertFalse(Files.exists(path));
                assertArrayEquals(expected, Files.readAllBytes(pending));
                assertEquals(original, WorkspaceResourceGroup.begin(restarted));
                assertArrayEquals(expected, Files.readAllBytes(path));
                assertFalse(Files.exists(pending));
                assertEquals(original, WorkspaceResourceGroup.read(path));
            }
        }
    }

    @Test void originalReadyMetadataAndDeliveryAuthorityAreBothRequiredWhileFullUnionRemainsRetained() throws Exception {
        try (var f = fixture()) {
            var plan = cleanPlan(f.plan());
            var committed = f.admission((s,p) -> {}, p -> {}).prepare(f.created().lookupRef(), f.created().result().sessionRef(), plan, "");
            var delivery = authority(plan, "original-delivery"); var group = group(f.data(), plan, delivery);
            try (var lease = f.store().acquireDeliveryGroup(committed, delivery, Optional.empty())) {
                OwnerPrivateStateFiles.privateDirectory(group.operationDirectory(), "delivery protocol fixture");
                var preparing = WorkspaceResourceGroup.begin(group);
                byte[] originalGroup = Files.readAllBytes(group.groupPath());
                assertThrows(IllegalStateException.class, () ->
                        WorkspaceResourceGroup.transition(preparing, WorkspaceResourceGroup.Phase.SETTLED_TERMINAL));
                assertArrayEquals(originalGroup, Files.readAllBytes(group.groupPath()));
                lease.retain(group);
                var retained = WorkspaceResourceGroup.transition(preparing, WorkspaceResourceGroup.Phase.RETAINED);
                Path gate = group.operationDirectory().resolve("execution.lock"); UUID gateId = UUID.randomUUID();
                Files.writeString(gate, gateId.toString(), StandardCharsets.US_ASCII); OwnerPrivateStateFiles.ownerOnlyFile(gate);
                var binding = new WorkspaceResourceAttempt.Binding(plan.storeId(), plan.ownerSessionId(), plan.ownerKey(),
                        plan.resourceOperationId(), group.planDigest(), group.groupId(), group.digest(), group.attemptId(), group.action(),
                        gateId, WorkspaceResourceAttempt.fileIdentity(gate), "c".repeat(64), "d".repeat(64), "protocol-only", Optional.of(delivery));
                Path attemptPath = group.operationDirectory().resolve("attempt.json");
                var prepared = new WorkspaceResourceAttempt.State(binding, WorkspaceResourceAttempt.Phase.PREPARED, Optional.empty(), Optional.empty());
                WorkspaceResourcePreparation.writeExact(attemptPath, WorkspaceResourceAttempt.encode(prepared));
                byte[] retainedGroup = Files.readAllBytes(group.groupPath());
                assertThrows(IllegalStateException.class, () ->
                        WorkspaceResourceGroup.transition(retained, WorkspaceResourceGroup.Phase.SETTLED_TERMINAL));
                assertThrows(IllegalStateException.class, () ->
                        WorkspaceResourceGroup.transition(retained, WorkspaceResourceGroup.Phase.PREPARING));
                assertThrows(IllegalStateException.class, () ->
                        WorkspaceResourceGroup.transition(preparing, WorkspaceResourceGroup.Phase.RETAINED));
                assertArrayEquals(retainedGroup, Files.readAllBytes(group.groupPath()));
                var wrongStore = new WorkspaceResourceAttempt.Binding(UUID.randomUUID(), binding.ownerSessionId(),
                        binding.ownerKey(), binding.resourceOperationId(), binding.planDigest(), binding.groupId(),
                        binding.groupDigest(), binding.attemptId(), binding.action(), binding.gateId(),
                        binding.gateFileIdentity(), binding.workerBuildDigest(), binding.policyDigest(),
                        binding.platformBinding(), binding.deliveryAuthority());
                var wrong = new WorkspaceResourceAttempt.State(wrongStore, WorkspaceResourceAttempt.Phase.SETTLED,
                        Optional.empty(), Optional.empty());
                assertThrows(IllegalStateException.class, () -> WorkspaceResourceGroup.requireAttempt(group, wrong));
                Path authorityPath = group.operationDirectory().resolve("delivery-authority.json");
                WorkspaceResourcePreparation.writeExact(authorityPath, delivery.canonicalBytes());
                assertThrows(IllegalStateException.class, () -> WorkspaceResourceAttempt.requireGrant(attemptPath, group.attemptId()));
                // Fixture projects READY only to exercise the independent worker-side binding check.
                Path metadata = committed.originalPackage().resolve("metadata.json"); byte[] originalMetadata = Files.readAllBytes(metadata);
                var document = WorkspaceResourceDocuments.read(originalMetadata, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
                ((tools.jackson.databind.node.ObjectNode)document.get("resourceRelation")).put("workspacePreparation", "READY");
                Files.write(metadata, WorkspaceResourceDocuments.encode(document, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES));
                assertEquals(delivery, WorkspaceResourceAttempt.requireGrant(attemptPath, group.attemptId()).state().binding().deliveryAuthority().orElseThrow());
                assertEquals(group, WorkspaceResourceGroup.read(group.groupPath()).identity());
                for (Path path : group.requiredWorkspaces()) assertThrows(IllegalStateException.class, () -> WorkspaceRunLeases.acquireRunLease(path));
                byte[] originalAuthority = Files.readAllBytes(authorityPath);
                Files.write(authorityPath, authority(plan, "different-original-delivery").canonicalBytes());
                assertThrows(IllegalStateException.class, () -> WorkspaceResourceAttempt.requireGrant(attemptPath, group.attemptId()));
                assertArrayEquals(originalAuthority, delivery.canonicalBytes());
                Files.write(authorityPath, originalAuthority);
                var revoked = prepared.revoked(); WorkspaceResourceAttempt.transition(attemptPath, prepared, revoked);
                WorkspaceResourceAttempt.transition(attemptPath, revoked, revoked.settled());
                var terminal = WorkspaceResourceGroup.transition(retained, WorkspaceResourceGroup.Phase.SETTLED_TERMINAL);
                byte[] terminalBytes = Files.readAllBytes(group.groupPath());
                assertThrows(IllegalStateException.class, () ->
                        WorkspaceResourceGroup.transition(terminal, WorkspaceResourceGroup.Phase.RETAINED));
                assertThrows(IllegalStateException.class, () ->
                        WorkspaceResourceGroup.beginNext(terminal, group(f.data(), plan, delivery)));
                assertArrayEquals(terminalBytes, Files.readAllBytes(group.groupPath()));
                lease.release(group); Files.write(metadata, originalMetadata);
            }
            assertEquals(1, f.sessions().size()); assertEquals(0, f.models().get());
            assertFalse(Files.exists(plan.targetRepositoryRoot()));
        }
    }

    private WorkspaceResourceAdmissionTest.Fixture fixture() throws Exception {
        var factory = new WorkspaceResourceAdmissionTest(); factory.temporary = temporary; return factory.fixture();
    }
    private static WorkspaceResourcePlan cleanPlan(WorkspaceResourcePlan p) {
        return new WorkspaceResourcePlan(p.storeId(), p.layoutVersion(), p.ownerSessionId(), p.ownerKey(), p.resourceOperationId(),
                p.sourceRepositoryRoot(), p.sourceGitCommonDirectory(), p.sourceWorkspaceRelative(), Optional.of("refs/heads/main"),
                p.sourceBaseCommit(), false, p.sourceCapabilityDigest(), p.checkoutPolicySnapshot(), p.targetRepositoryRoot(),
                p.targetGitDirectory(), p.executionWorkspace(), p.taskRef(), p.materializationBudget(), p.createdAt());
    }
    private static WorkspaceResourceDeliveryAuthority authority(WorkspaceResourcePlan p, String operation) {
        return new WorkspaceResourceDeliveryAuthority(operation, "1".repeat(64), "2".repeat(64), p.ownerSessionId(), "original-run",
                WorkspaceResourceDocuments.digest(WorkspaceResourceDocuments.plan(p)), p.targetRepositoryRoot(), p.targetGitDirectory(),
                p.executionWorkspace(), "b".repeat(40), "c".repeat(40), "3".repeat(64), p.sourceRepositoryRoot(), p.sourceGitCommonDirectory(),
                p.sourceRepositoryRoot().resolve(p.sourceWorkspaceRelative()), "refs/heads/main", p.sourceBaseCommit());
    }
    private static WorkspaceResourceGroup.Identity group(Path data, WorkspaceResourcePlan p, WorkspaceResourceDeliveryAuthority authority) {
        return new WorkspaceResourceGroup.Identity(data, p.storeId(), p.ownerSessionId(), p.ownerKey(), p.resourceOperationId(),
                authority.resourcePlanDigest(), UUID.randomUUID(), UUID.randomUUID(), WorkspaceResourceAttempt.Action.DELIVERY_IMPORT_AND_FF,
                authority.requiredWorkspaces(), Optional.of(authority));
    }
}
