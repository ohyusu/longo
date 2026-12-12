package io.github.ohyusu.longo.producthost.session;

import static io.github.ohyusu.longo.producthost.session.ProductCatalogFiles.*;
import static io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles.forceDirectory;

import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Original ACTIVE Product resource catalog. Session commands and transcript ownership remain
 * with the borrowed SessionAccess; this store owns only resource publication and control.
 * @hidden
 */
public final class ProductResourceStore {
    private static final String METADATA_FILE = "metadata.json";
    private final ProductStoreLifecycle.Active activeStore;
    private final Path directory;
    private final Path catalogDirectory;
    private final Path sessionsDirectory;
    private final Path stagingDirectory;
    private final Path locksDirectory;
    private final String workspace;
    private final ProductModelProfile defaultModelProfile;

    /** Explicit fresh/resume lifecycle for the original fixed-layout resource store. */
    public static ProductResourceStore initializeFresh(Path dataDirectory, Path workspace, ProductModelProfile profile) {
        Objects.requireNonNull(profile, "profile");
        requireSeparateData(dataDirectory, workspace);
        try { return new ProductResourceStore(ProductStoreLifecycle.initializeFresh(dataDirectory), workspace, profile); }
        catch (IOException failure) { throw failure("store.initialize-failed", "Product store initialization failed", failure); }
    }

    /** Opens only an existing ACTIVE fixed-layout store. This method creates no path or Session. */
    public static ProductResourceStore openExisting(Path dataDirectory, Path workspace, ProductModelProfile profile) {
        Objects.requireNonNull(profile, "profile");
        requireSeparateData(dataDirectory, workspace);
        try { return new ProductResourceStore(ProductStoreLifecycle.openExisting(dataDirectory), workspace, profile); }
        catch (IOException failure) { throw failure("store.open-failed", "Product store open failed", failure); }
    }

    private ProductResourceStore(ProductStoreLifecycle.Active active, Path source, ProductModelProfile profile) {
        this.activeStore = active;
        this.directory = active.directory();
        this.catalogDirectory = directory.resolve("catalog-v10");
        this.sessionsDirectory = catalogDirectory.resolve("sessions");
        this.stagingDirectory = catalogDirectory.resolve("staging");
        this.locksDirectory = catalogDirectory.resolve("locks");
        this.workspace = source.toAbsolutePath().normalize().toString();
        // Retain the original existing-directory validation without owning a Session execution binding.
        ProductExecutionEnvironment.local(Path.of(workspace));
        this.defaultModelProfile = Objects.requireNonNull(profile, "profile");
    }

    private static void requireSeparateData(Path data, Path source) {
        Path root = Objects.requireNonNull(data).toAbsolutePath().normalize();
        Path workspace = Objects.requireNonNull(source).toAbsolutePath().normalize();
        try {
            root = OwnerPrivateStateFiles.prospectiveRealPath(root);
            workspace = OwnerPrivateStateFiles.prospectiveRealPath(workspace);
        } catch (IOException failure) {
            throw new IllegalArgumentException("Product data/source paths could not be verified", failure);
        }
        if (root.startsWith(workspace) || workspace.startsWith(root))
            throw new IllegalArgumentException("Product data must be outside the source workspace");
    }

    WorkspaceRunLeases.SourceGroup acquireSourcePreparation(WorkspaceResourcePlan plan) {
        if (!activeStore.storeId().equals(plan.storeId()))
            throw new IllegalArgumentException("Original resource store is required");
        plan.requireLayout(directory);
        return WorkspaceRunLeases.acquireSourceGroup(List.of(plan.sourceRepositoryRoot(), plan.sourceGitCommonDirectory(),
                plan.sourceRepositoryRoot().resolve(plan.sourceWorkspaceRelative()).normalize()));
    }

    WorkspaceRunLeases.ResourceGroupLease acquireResourceGroup(WorkspaceResourcePreparation.CommittedResourcePlan committed,
            WorkspaceResourceAttempt.Action action, Optional<WorkspaceResourceGroup.Identity> originalGroup) {
        if(!activeStore.storeId().equals(committed.plan().storeId()))throw new IllegalArgumentException("Original resource store is required");
        return WorkspaceRunLeases.acquireResourceGroup(committed,action,originalGroup);
    }

    /** Native source-commit W only; current delivery permission and READY are checked by the trusted caller. */
    WorkspaceRunLeases.SourceGroup acquireReviewedDeliveryCommit(WorkspaceResourcePreparation.CommittedResourcePlan committed) {
        Objects.requireNonNull(committed, "committed");
        if (!activeStore.storeId().equals(committed.plan().storeId()))
            throw new IllegalArgumentException("Original resource store is required");
        var plan = committed.plan();
        plan.requireLayout(directory);
        return WorkspaceRunLeases.acquireSourceGroup(List.of(plan.targetRepositoryRoot(), plan.targetGitDirectory(),
                plan.executionWorkspace()));
    }

    WorkspaceRunLeases.ManagedGroup acquireManagedOperation(WorkspaceResourcePreparation.CommittedResourcePlan committed,
            WorkspaceOperationIdentity original) {
        if (!activeStore.storeId().equals(committed.plan().storeId())
                || !original.storeId().equals(activeStore.storeId())
                || !original.session().equals(committed.creation().session())
                || !original.resourceOperationId().equals(committed.plan().resourceOperationId())
                || !original.planDigest().equals("sha256:" + committed.digest())
                || !original.catalog().equals(committed.originalPackage()))
            throw new IllegalArgumentException("workspace.original-operation-mismatch");
        var plan = committed.plan();
        plan.requireLayout(directory);
        var required = List.of(plan.targetRepositoryRoot(), plan.targetGitDirectory(), plan.executionWorkspace())
                .stream().distinct().sorted(java.util.Comparator.comparing(Path::toString)).toList();
        if (!original.requiredWorkspaces().equals(required)) throw new IllegalArgumentException("workspace.incomplete-W");
        return WorkspaceRunLeases.acquireManagedGroup(original);
    }

    WorkspaceRunLeases.ResourceGroupLease acquireDeliveryGroup(WorkspaceResourcePreparation.CommittedResourcePlan committed,
            WorkspaceResourceDeliveryAuthority delivery,Optional<WorkspaceResourceGroup.Identity> originalGroup) {
        if(!activeStore.storeId().equals(committed.plan().storeId()))throw new IllegalArgumentException("Original resource store is required");
        delivery.validateAgainst(committed.plan());
        return WorkspaceRunLeases.acquireResourceGroup(committed,WorkspaceResourceAttempt.Action.DELIVERY_IMPORT_AND_FF,
                Optional.of(delivery),originalGroup);
    }

    <T> T withResourceControl(WorkspaceResourcePreparation.CommittedResourcePlan committed,
            OwnerPrivateStateFiles.LockedOperation<T> operation) throws IOException {
        if(!activeStore.storeId().equals(committed.plan().storeId()))throw new IllegalArgumentException("Original resource store is required");
        return OwnerPrivateStateFiles.withExistingLock(directory.resolve("store.lock"),"Product store lock",()->{
            ProductStoreLifecycle.revalidate(activeStore);
            return withPackageLock(lockPath(committed.plan().ownerSessionId()),()->{
                try {
                    requireResourceLifecycle(committed.plan().ownerKey());
                    readCreationSelector(committed.originalPackage());
                    var current=workspaceResourcePreparation().readPublished(committed.plan().ownerSessionId(),committed.creation(),
                            committed.plan().resourceOperationId(),committed.digest());
                    if(!current.plan().equals(committed.plan())||!current.originalPackage().equals(committed.originalPackage()))
                        throw new IllegalStateException("Original resource binding changed");
                    return operation.run();
                } catch(IOException failure){throw failure("session.resource-control-uncertain","Original resource control requires reconciliation",failure);}
            });
        });
    }

    WorkspaceResourcePreparation.CreationLookup readResourceCreation(SessionId originalOwner) {
        return readOriginalResource(originalOwner, () -> workspaceResourcePreparation().readCreationLookup(originalOwner));
    }

    WorkspaceResourcePreparation.CommittedResourcePlan readCommittedResourcePlan(SessionId originalOwner,
            WorkspaceResourceCreation.Verified originalCreation) {
        Objects.requireNonNull(originalCreation, "originalCreation");
        return readOriginalResource(originalOwner, () -> {
            byte[] metadata = ProductStoreLifecycle.read(packagePath(originalOwner).resolve(METADATA_FILE), WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
            var relation = WorkspaceResourceDocuments.object(WorkspaceResourceDocuments.read(metadata, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES), "resourceRelation");
            UUID operation = UUID.fromString(WorkspaceResourceDocuments.string(relation, "resourceOperationId"));
            String digest = WorkspaceResourceDocuments.string(relation, "planDigest");
            return workspaceResourcePreparation().readPublished(originalOwner, originalCreation, operation, digest);
        });
    }

    private <T> T readOriginalResource(SessionId originalOwner, OwnerPrivateStateFiles.LockedOperation<T> read) {
        Objects.requireNonNull(originalOwner, "originalOwner");
        try {
            return OwnerPrivateStateFiles.withExistingLock(directory.resolve("store.lock"), "Product store lock", () -> {
                ProductStoreLifecycle.revalidate(activeStore);
                return withPackageLock(lockPath(originalOwner), () -> {
                    requireResourceLifecycle(SessionStorageKey.of(originalOwner));
                    try {
                        T original = read.run();
                        readCreationSelector(packagePath(originalOwner));
                        return original;
                    }
                    catch (IOException unavailable) { throw failure("session.original-resource-unavailable", "Original resource binding could not be read", unavailable); }
                });
            });
        } catch (IOException unavailable) {
            throw failure("session.original-resource-unavailable", "Original resource binding could not be read", unavailable);
        }
    }

    /** Product client outbox/navigation only; this does not admit Session or workspace work. */
    <T> T withProductControl(OwnerPrivateStateFiles.LockedOperation<T> operation) {
        Objects.requireNonNull(operation, "operation");
        try {
            return OwnerPrivateStateFiles.withExistingLock(directory.resolve("store.lock"), "Product store lock", () -> {
                ProductStoreLifecycle.revalidate(activeStore);
                return operation.run();
            });
        } catch (IOException unavailable) {
            throw failure("product.client-projection-unavailable", "Product client projection could not be accessed", unavailable);
        }
    }

    Path resourceDataDirectory() {
        return directory;
    }

    /** Called only while the exact resource W group is held and its fixed worker attempt is settled. */
    void publishResourceOutcome(WorkspaceResourcePreparation.CommittedResourcePlan committed,
            WorkspaceResourceAttempt.State attempt, boolean ready) throws IOException {
        if(attempt.phase()!=WorkspaceResourceAttempt.Phase.SETTLED||attempt.observedResult().isEmpty()
                ||!attempt.binding().resourceOperationId().equals(committed.plan().resourceOperationId())
                ||!attempt.binding().planDigest().equals(committed.digest()))throw new IllegalArgumentException("Original settled resource attempt required");
        if(ready&&(attempt.binding().action()!=WorkspaceResourceAttempt.Action.TARGET_MATERIALIZE
                ||!attempt.observedResult().orElseThrow().outcome().equals("SUCCESS")))throw new IllegalArgumentException("Successful target materialization required");
        withResourceControl(committed,()->{
            Path path=committed.originalPackage().resolve(METADATA_FILE);
            var root=WorkspaceResourceDocuments.read(ProductStoreLifecycle.read(path,WorkspaceResourcePlan.MAX_DOCUMENT_BYTES),WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
            var relation=WorkspaceResourceDocuments.object(root,"resourceRelation");
            String before=WorkspaceResourceDocuments.string(relation,"workspacePreparation");
            String next=ready?"READY":"FAILED";
            if(before.equals(next))return null;
            if(!before.equals("PREPARING")&&!before.equals("FAILED"))throw new IllegalStateException("Resource preparation cannot move backwards");
            var mutable=(tools.jackson.databind.node.ObjectNode)root;
            mutable.put("bindingRevision", Math.incrementExact(WorkspaceResourceDocuments.number(root,"bindingRevision")));
            ((tools.jackson.databind.node.ObjectNode)relation).put("workspacePreparation",next);
            byte[] bytes=WorkspaceResourceDocuments.encode(mutable,WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
            OwnerPrivateStateFiles.atomicReplace(path,"Original resource preparation outcome",out->out.write(bytes));
            return null;
        });
    }

    UUID storeId() {
        return activeStore.storeId();
    }

    /**
     * The original store's PREPARING publication. The trusted caller retains source W admission and
     * current resource authorization across this call; the historical creation receipt grants neither.
     * No managed target, worker or provider is opened. Publication never allocates another Session.
     */
    WorkspaceResourcePreparation.CommittedResourcePlan publishPreparing(WorkspaceResourceCreation.Verified creation,
            WorkspaceResourcePlan plan, String requestedModelSelector) {
        Objects.requireNonNull(creation, "creation"); Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(requestedModelSelector, "requestedModelSelector");
        if (creation.kind() != io.github.ohyusu.longo.api.session.CommandReceipt.Kind.CREATE_SESSION)
            throw new IllegalArgumentException("Fork creation must borrow its original resource");
        if (!activeStore.storeId().equals(plan.storeId()))
            throw new IllegalArgumentException("Original ACTIVE store identity is required");
        plan.requireLayout(directory);
        if (!plan.sourceRepositoryRoot().resolve(plan.sourceWorkspaceRelative()).normalize().equals(Path.of(workspace)))
            throw new IllegalArgumentException("Resource source differs from the original Product workspace");
        if (requestedModelSelector.length() > 256) throw new IllegalArgumentException("Model selector exceeds budget");
        try {
            return OwnerPrivateStateFiles.withExistingLock(directory.resolve("store.lock"), "Product store lock", () -> {
                ProductStoreLifecycle.revalidate(activeStore);
                return withPackageLock(lockPath(plan.ownerSessionId()), () -> {
                    try {
                        requireResourceLifecycle(plan.ownerKey());
                        var participant = workspaceResourcePreparation();
                        String digest = WorkspaceResourceDocuments.digest(WorkspaceResourceDocuments.plan(plan));
                        Path target = packagePath(plan.ownerSessionId());
                        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                            requireCreationSpec(target, requestedModelSelector);
                            var committed = participant.readPublished(plan.ownerSessionId(), creation, plan.resourceOperationId(), digest);
                            confirmResourcePublication(target);
                            return committed;
                        }
                        Path staged = stagingDirectory.resolve(plan.ownerKey() + "-" + plan.resourceOperationId());
                        if (!hasPreparationSlot(staged)) {
                            WorkspacePreparationQueue.record(this, creation.session(), creation.receiptDigest());
                            throw new WorkspacePreparationQueue.Full();
                        }
                        requireOriginalStage(plan.ownerKey(), staged);
                        if (!Files.exists(staged, LinkOption.NOFOLLOW_LINKS)) {
                            Files.createDirectory(staged, ProductStoreLifecycle.privateAttributes(stagingDirectory, true));
                            forceDirectory(stagingDirectory);
                        }
                        if (!staged.toRealPath().equals(staged) || !Files.isDirectory(staged, LinkOption.NOFOLLOW_LINKS))
                            throw new IllegalStateException("Original staging package changed");
                        OwnerPrivateStateFiles.requirePrivate(staged, "Original staging package");
                        try (var paths = Files.newDirectoryStream(staged)) {
                            for (Path child : paths) if (!Set.of("metadata.json", "metadata.json.preparing", "resource-plan.json",
                                    "resource-plan.json.preparing", "resource-binding.json", "resource-binding.json.preparing")
                                    .contains(child.getFileName().toString())) throw new IllegalStateException("Foreign staging package entry");
                        }
                        byte[] metadata = preparingMetadata(plan, digest, requestedModelSelector);
                        Path existingMetadata = Files.exists(staged.resolve(METADATA_FILE), LinkOption.NOFOLLOW_LINKS)
                                ? staged.resolve(METADATA_FILE) : staged.resolve(METADATA_FILE + ".preparing");
                        if (Files.exists(existingMetadata, LinkOption.NOFOLLOW_LINKS)) {
                            metadata = ProductStoreLifecycle.read(existingMetadata, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
                            requireCreationSpec(metadata, requestedModelSelector);
                            WorkspaceResourcePreparation.requireMetadataBinding(metadata, plan, digest);
                        }
                        // Check immutable spec before any new participant write on retry.
                        WorkspaceResourcePreparation.exactIfPresent(staged.resolve(METADATA_FILE), metadata);
                        WorkspaceResourcePreparation.exactIfPresent(staged.resolve(METADATA_FILE + ".preparing"), metadata);
                        participant.stage(staged, creation, plan);
                        WorkspaceResourcePreparation.writeExact(staged.resolve(METADATA_FILE), metadata);
                        forceDirectory(staged);
                        publish(staged, target, sessionsDirectory, stagingDirectory);
                        // A failed move/force deliberately retains the same original stage and operation.
                        return participant.readPublished(plan.ownerSessionId(), creation, plan.resourceOperationId(), digest);
                    } catch (IOException failure) {
                        throw failure("session.resource-publication-uncertain", "Original resource publication requires reconciliation", failure);
                    }
                });
            });
        } catch (IOException failure) {
            throw failure("session.resource-publication-uncertain", "Original resource publication requires reconciliation", failure);
        }
    }

    private void requireResourceLifecycle(String key) {
        String digest = key.startsWith("u16-") ? key.substring(4) : key;
        for (String kind : List.of("retirement-claims", "retired-identities")) {
            if (Files.exists(catalogDirectory.resolve(kind).resolve(digest.substring(0, 2)).resolve(key + ".json"),
                    LinkOption.NOFOLLOW_LINKS)) throw new IllegalStateException("session.lifecycle-fenced");
        }
    }

    /** Called under product control. A retry of its own stage does not reserve a second slot. */
    boolean hasPreparationSlot(Path exactStage) throws IOException {
        // The preparation quota bounds outstanding work. Terminal packages are history.
        long packages = 0;
        try (var paths = Files.newDirectoryStream(sessionsDirectory)) {
            for (Path path : paths) {
                if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) continue;
                var root = WorkspaceResourceDocuments.read(ProductStoreLifecycle.read(path.resolve(METADATA_FILE),
                        WorkspaceResourcePlan.MAX_DOCUMENT_BYTES), WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
                if ("PREPARING".equals(root.path("resourceRelation").path("workspacePreparation").asString(""))
                        && ++packages >= 32) break;
            }
        }
        long stages;
        try (var paths = Files.list(stagingDirectory)) {
            stages = paths.filter(path -> !path.getFileName().toString().equals("deletions") && !path.equals(exactStage))
                    .limit(33).count();
        }
        return packages + stages < 32;
    }

    private void requireOriginalStage(String key, Path exactStage) throws IOException {
        try (var paths = Files.newDirectoryStream(stagingDirectory, key + "-*")) {
            for (Path path : paths) if (!path.equals(exactStage)) throw new IllegalStateException("session.resource-operation-conflict");
        }
    }

    private byte[] preparingMetadata(WorkspaceResourcePlan plan, String digest, String selector) {
        var relation = new LinkedHashMap<String, Object>();
        relation.put("kind", "OWNED"); relation.put("ownerSessionId", WorkspaceResourceDocuments.text(plan.ownerSessionId().value()));
        relation.put("ownerKey", plan.ownerKey()); relation.put("resourceOperationId", plan.resourceOperationId().toString());
        relation.put("planDigest", digest); relation.put("executionWorkspace", plan.executionWorkspace().toString());
        relation.put("workspacePreparation", "PREPARING");
        var fields = new LinkedHashMap<String, Object>();
        fields.put("formatVersion", 10); fields.put("storeId", activeStore.storeId().toString());
        fields.put("sessionId", WorkspaceResourceDocuments.text(plan.ownerSessionId().value())); fields.put("storageKey", plan.ownerKey());
        fields.put("workspace", workspace); fields.put("createdAt", plan.createdAt().toString()); fields.put("bindingRevision", 1);
        fields.put("creationOrigin", Map.of("kind", "ADMIT", "initialCreationSpec", Map.of("workspaceKind", "MANAGED",
                "requestedModelProfileSelector", selector, "resolvedInitialModelProfile", Map.of(
                    "provider", defaultModelProfile.providerId(), "model", defaultModelProfile.model(),
                    "reasoningEffort", defaultModelProfile.reasoningEffort(), "maxOutputTokens", defaultModelProfile.maxOutputTokens(),
                    "outputBudgetMode", defaultModelProfile.outputBudgetMode().name()))));
        fields.put("resourceRelation", relation);
        return WorkspaceResourceDocuments.encode(fields, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
    }

    private void confirmResourcePublication(Path originalPackage) throws IOException {
        for (String name : List.of(METADATA_FILE, "resource-plan.json", "resource-binding.json")) {
            try (var channel = FileChannel.open(originalPackage.resolve(name), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            }
        }
        forceDirectory(originalPackage); forceDirectory(sessionsDirectory); forceDirectory(stagingDirectory);
    }

    private void requireCreationSpec(Path originalPackage, String selector) throws IOException {
        if (!readCreationSelector(originalPackage).equals(selector)) {
            throw new IllegalStateException("session.creation-conflict");
        }
    }

    private String readCreationSelector(Path originalPackage) throws IOException {
        return readCreationSelector(ProductStoreLifecycle.read(originalPackage.resolve(METADATA_FILE),
                WorkspaceResourcePlan.MAX_DOCUMENT_BYTES));
    }

    private void requireCreationSpec(byte[] bytes, String selector) {
        if (!readCreationSelector(bytes).equals(selector)) {
            throw new IllegalStateException("session.creation-conflict");
        }
    }

    private String readCreationSelector(byte[] bytes) {
        var n = WorkspaceResourceDocuments.read(bytes, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
        var origin = WorkspaceResourceDocuments.object(n, "creationOrigin");
        var spec = WorkspaceResourceDocuments.object(origin, "initialCreationSpec");
        var profile = WorkspaceResourceDocuments.object(spec, "resolvedInitialModelProfile");
        var relation = WorkspaceResourceDocuments.object(n, "resourceRelation");
        if (!propertyNames(n).equals(Set.of("formatVersion", "storeId", "sessionId", "storageKey", "workspace",
                    "createdAt", "bindingRevision", "creationOrigin", "resourceRelation"))
                || !propertyNames(origin).equals(Set.of("kind", "initialCreationSpec"))
                || !propertyNames(spec).equals(Set.of("workspaceKind", "requestedModelProfileSelector", "resolvedInitialModelProfile"))
                || !propertyNames(profile).equals(Set.of("provider", "model", "reasoningEffort", "maxOutputTokens", "outputBudgetMode"))
                || !propertyNames(relation).equals(Set.of("kind", "ownerSessionId", "ownerKey", "resourceOperationId",
                    "planDigest", "executionWorkspace", "workspacePreparation"))
                || WorkspaceResourceDocuments.number(n, "bindingRevision") < 1
                || !WorkspaceResourceDocuments.string(n, "workspace").equals(workspace)
                || !WorkspaceResourceDocuments.string(origin, "kind").equals("ADMIT")
                || !WorkspaceResourceDocuments.string(spec, "workspaceKind").equals("MANAGED")
                || WorkspaceResourceDocuments.string(spec, "requestedModelProfileSelector").length() > 256)
            throw new IllegalStateException("session.creation-conflict");
        Instant.parse(WorkspaceResourceDocuments.string(n, "createdAt"));
        ProductModelProfile.parse(WorkspaceResourceDocuments.string(profile, "provider"),
                WorkspaceResourceDocuments.string(profile, "model"), WorkspaceResourceDocuments.string(profile, "reasoningEffort"),
                WorkspaceResourceDocuments.integer(profile, "maxOutputTokens"),
                WorkspaceResourceDocuments.string(profile, "outputBudgetMode"));
        return WorkspaceResourceDocuments.string(spec, "requestedModelProfileSelector");
    }

    /**
     * Original package-publication participant for this fixed-layout resource store.
     * The Product resource coordinator publishes catalog metadata and the staged plan together;
     * this method neither creates a Session nor enables Git/resource execution.
     */
    WorkspaceResourcePreparation workspaceResourcePreparation() {
        try {
            return new WorkspaceResourcePreparation(directory, stagingDirectory, sessionsDirectory);
        } catch (IOException failure) {
            throw failure("session.resource-store-unavailable", "Original resource publication is unavailable", failure);
        }
    }

    private Path packagePath(SessionId sessionId) {
        return sessionsDirectory.resolve(SessionStorageKey.of(sessionId));
    }

    private Path lockPath(SessionId sessionId) {
        return locksDirectory.resolve(SessionStorageKey.of(sessionId) + ".lock");
    }
}
