package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandLookupRef;
import io.github.ohyusu.longo.api.session.CommandKey;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import io.github.ohyusu.longo.session.file.SessionStorageKey;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * The original Product package publication's resource participant. It owns no locks, root, Session allocator or worker.
 * The store calls stage under its original W/T/P admission, then publishes the complete package once.
 * Reads occur only after that store has validated the original metadata and current resource authorization.
 */
final class WorkspaceResourcePreparation {
    private static final String PLAN = "resource-plan.json";
    private static final String BINDING = "resource-binding.json";
    private final Path data;
    private final Path staging;
    private final Path packages;

    WorkspaceResourcePreparation(Path originalDataRoot, Path originalStaging, Path originalPackages) throws IOException {
        data = existingPrivateDirectory(originalDataRoot);
        staging = existingPrivateDirectory(originalStaging);
        packages = existingPrivateDirectory(originalPackages);
        if (!staging.equals(data.resolve("catalog-v10/staging"))
                || !packages.equals(data.resolve("catalog-v10/sessions")))
            throw new IllegalArgumentException("Resources require the original catalog-v10 publication");
    }

    /** Writes only into an already allocated private staging package. No managed target path is touched. */
    void stage(Path originalStagedPackage, WorkspaceResourceCreation.Verified creation,
            WorkspaceResourcePlan plan) throws IOException {
        Objects.requireNonNull(creation, "creation");
        Objects.requireNonNull(plan, "plan");
        if (creation.kind() != CommandReceipt.Kind.CREATE_SESSION)
            throw new IllegalArgumentException("Fork creation borrows the original resource; it cannot allocate an owned plan");
        Path target = childDirectory(originalStagedPackage, staging);
        plan.requireLayout(data);
        byte[] planBytes = WorkspaceResourceDocuments.plan(plan);
        byte[] bindingBytes = binding(creation, plan, WorkspaceResourceDocuments.digest(planBytes));
        // Encoding and all immutable conflicts are checked before any write.
        exactIfPresent(target.resolve(PLAN), planBytes);
        exactIfPresent(target.resolve(BINDING), bindingBytes);
        if (Files.exists(target.resolve(BINDING), LinkOption.NOFOLLOW_LINKS)
                && !Files.exists(target.resolve(PLAN), LinkOption.NOFOLLOW_LINKS))
            throw new IllegalStateException("Resource binding has no original plan");
        writeExact(target.resolve(PLAN), planBytes);
        writeExact(target.resolve(BINDING), bindingBytes);
    }

    /**
     * Reconciles only the original published package, after the store's metadata validation.
     * The exact op/digest come from original OWNED metadata, never from a new request's defaults.
     */
    CommittedResourcePlan readPublished(SessionId originalOwner, WorkspaceResourceCreation.Verified creation,
            UUID originalOperation, String originalPlanDigest) throws IOException {
        Objects.requireNonNull(creation, "creation");
        Path target = childDirectory(packages.resolve(SessionStorageKey.of(originalOwner)), packages);
        OwnerPrivateStateFiles.requirePrivateRegularFile(target.resolve("metadata.json"), "Original Session metadata");
        byte[] planBytes = read(target.resolve(PLAN));
        WorkspaceResourcePlan plan = WorkspaceResourceDocuments.readPlan(planBytes);
        plan.requireLayout(data);
        if (!plan.ownerSessionId().equals(originalOwner) || !plan.resourceOperationId().equals(originalOperation)
                || !WorkspaceResourceDocuments.digest(planBytes).equals(originalPlanDigest))
            throw new IllegalStateException("Original resource plan identity changed");
        requireMetadataBinding(read(target.resolve("metadata.json")), plan, originalPlanDigest);
        if (creation.kind() != CommandReceipt.Kind.CREATE_SESSION
                || !Arrays.equals(read(target.resolve(BINDING)), binding(creation, plan, originalPlanDigest)))
            throw new IllegalStateException("Original Session creation binding changed");
        return new CommittedResourcePlan(plan, originalPlanDigest, target, creation);
    }

    /** Retained recovery hints only; the Session authority must re-observe this exact lookup. */
    record CreationLookup(CommandLookupRef lookup, SessionRef session) {}

    CreationLookup readCreationLookup(SessionId originalOwner) throws IOException {
        Path target = childDirectory(packages.resolve(SessionStorageKey.of(originalOwner)), packages);
        byte[] planBytes = read(target.resolve(PLAN));
        WorkspaceResourcePlan plan = WorkspaceResourceDocuments.readPlan(planBytes);
        plan.requireLayout(data);
        String digest = WorkspaceResourceDocuments.digest(planBytes);
        if (!plan.ownerSessionId().equals(originalOwner)) throw new IllegalStateException("Original resource owner changed");
        requireMetadataBinding(read(target.resolve("metadata.json")), plan, digest);
        var binding = WorkspaceResourceDocuments.read(read(target.resolve(BINDING)), WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
        if (WorkspaceResourceDocuments.number(binding, "formatVersion") != 2)
            throw new IllegalStateException("session.original-creation-lookup-unavailable");
        var lookup = WorkspaceResourceDocuments.object(binding, "creationLookup");
        var session = WorkspaceResourceDocuments.object(binding, "sessionRef");
        return new CreationLookup(CommandLookupRef.of(WorkspaceResourceDocuments.string(lookup, "scope"),
                CommandKey.of(WorkspaceResourceDocuments.string(lookup, "key"))),
                SessionRef.of(WorkspaceResourceDocuments.string(session, "scope"), WorkspaceResourceDocuments.string(session, "sessionId")));
    }

    static void requireMetadataBinding(byte[] bytes, WorkspaceResourcePlan p, String digest) {
        var n = WorkspaceResourceDocuments.read(bytes, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
        var relation = WorkspaceResourceDocuments.object(n, "resourceRelation");
        String state = WorkspaceResourceDocuments.string(relation, "workspacePreparation");
        if (WorkspaceResourceDocuments.number(n, "formatVersion") != 10
                || !WorkspaceResourceDocuments.string(n, "storeId").equals(p.storeId().toString())
                || !WorkspaceResourceDocuments.exact(n.get("sessionId")).equals(p.ownerSessionId().value())
                || !WorkspaceResourceDocuments.string(n, "storageKey").equals(p.ownerKey())
                || !WorkspaceResourceDocuments.string(relation, "kind").equals("OWNED")
                || !WorkspaceResourceDocuments.exact(relation.get("ownerSessionId")).equals(p.ownerSessionId().value())
                || !WorkspaceResourceDocuments.string(relation, "ownerKey").equals(p.ownerKey())
                || !WorkspaceResourceDocuments.string(relation, "resourceOperationId").equals(p.resourceOperationId().toString())
                || !WorkspaceResourceDocuments.string(relation, "planDigest").equals(digest)
                || !WorkspaceResourceDocuments.string(relation, "executionWorkspace").equals(p.executionWorkspace().toString())
                || !java.util.Set.of("PREPARING", "READY", "FAILED").contains(state))
            throw new IllegalStateException("Original OWNED metadata and resource plan disagree");
    }

    private static byte[] binding(WorkspaceResourceCreation.Verified c, WorkspaceResourcePlan p, String digest) {
        Map<String,Object> value = new LinkedHashMap<>();
        value.put("formatVersion", 2);
        value.put("component", "catalog");
        value.put("storeId", p.storeId().toString());
        value.put("sessionId", WorkspaceResourceDocuments.text(p.ownerSessionId().value()));
        value.put("storageKey", p.ownerKey());
        value.put("sessionRef", Map.of("scope", c.session().scope(), "sessionId", c.session().sessionId()));
        value.put("creationLookup", Map.of("scope", c.lookup().scope(), "key", c.lookup().key().value()));
        value.put("creationCommand", Map.of("scope", c.command().scope(), "commandId", c.command().commandId()));
        value.put("creationReceiptDigest", c.receiptDigest());
        value.put("resourceOperationId", p.resourceOperationId().toString());
        value.put("planDigest", digest);
        value.put("initialWorkspacePreparation", "PREPARING");
        return WorkspaceResourceDocuments.encode(value, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
    }

    private static Path existingPrivateDirectory(Path supplied) throws IOException {
        Path path = WorkspaceResourcePlan.absolute(supplied);
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                || !path.toRealPath().equals(path)) throw new IllegalArgumentException("Invalid original Product directory");
        OwnerPrivateStateFiles.requirePrivate(path, "Original Product directory");
        return path;
    }
    private static Path childDirectory(Path supplied, Path parent) throws IOException {
        Path child = existingPrivateDirectory(supplied);
        if (!Objects.equals(child.getParent(), parent)) throw new IllegalArgumentException("Resource package escaped original catalog");
        return child;
    }
    private static byte[] read(Path path) throws IOException {
        return read(path, WorkspaceResourcePlan.MAX_DOCUMENT_BYTES);
    }
    private static byte[] read(Path path, int maximumBytes) throws IOException {
        OwnerPrivateStateFiles.requirePrivateRegularFile(path, "Resource document");
        try (InputStream input = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(maximumBytes + 1);
            if (bytes.length > maximumBytes)
                throw new IllegalStateException("Resource document exceeds its byte budget");
            return bytes;
        }
    }
    static void exactIfPresent(Path target, byte[] expected) throws IOException {
        // Typed callers bound their encoded material; exact replay is not limited to a plan document.
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !Arrays.equals(read(target, expected.length), expected))
            throw new IllegalStateException("Original resource document conflicts");
    }
    static void writeExact(Path target, byte[] bytes) throws IOException {
        Path temporary = target.resolveSibling(target.getFileName() + ".preparing");
        exactIfPresent(target, bytes);
        exactIfPresent(temporary, bytes);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            // Confirmation may have been lost. Force the original bytes; never replace or clean unknown evidence.
            try (FileChannel channel = FileChannel.open(target, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            }
            OwnerPrivateStateFiles.forceDirectory(target.getParent());
            return;
        }
        if (!Files.exists(temporary, LinkOption.NOFOLLOW_LINKS)) {
            var attributes = Files.getFileStore(temporary.getParent()).supportsFileAttributeView("posix")
                    ? new java.nio.file.attribute.FileAttribute<?>[] { java.nio.file.attribute.PosixFilePermissions
                            .asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")) }
                    : new java.nio.file.attribute.FileAttribute<?>[0];
            try (FileChannel channel = FileChannel.open(temporary, java.util.Set.of(StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS), attributes)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
        } else {
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                channel.force(true);
            }
        }
        OwnerPrivateStateFiles.forceDirectory(target.getParent());
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
        OwnerPrivateStateFiles.forceDirectory(target.getParent());
    }

    /** Not a worker permit: only a validated relation to the original published plan. */
    static final class CommittedResourcePlan {
        private final WorkspaceResourcePlan plan;
        private final String digest;
        private final Path originalPackage;
        private final WorkspaceResourceCreation.Verified creation;
        private CommittedResourcePlan(WorkspaceResourcePlan plan, String digest, Path originalPackage,
                WorkspaceResourceCreation.Verified creation) {
            this.plan = plan; this.digest = digest; this.originalPackage = originalPackage; this.creation = creation;
        }
        WorkspaceResourcePlan plan() { return plan; }
        String digest() { return digest; }
        Path originalPackage() { return originalPackage; }
        WorkspaceResourceCreation.Verified creation() { return creation; }
    }
}
