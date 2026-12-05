package io.github.ohyusu.longo.durable.postgres;

import static io.github.ohyusu.longo.durable.postgres.PostgresManagedRuntime.*;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.session.SessionBindingResolver;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Common bounded immutable material closure; no target write, scheduling or approval authority. */
final class ManagedMaterialBundle {
    private static final String RAW = "opaque-bytes/v1";
    static void schemaContent(ReleaseManifest release, SchemaContent content) {
        CodecDescriptor codec = release.codecs().get(content.codecId());
        if (codec == null || !codec.schemaId().equals(content.schemaId())
                || codec.schemaRevision() != content.schemaRevision()) {
            throw unavailable("Content is not bound to its pinned Release codec");
        }
    }

    static SchemaContent content(Bundle bundle, ReleaseManifest release, String schema, byte[] bytes) {
        var codec = release
            .codecs()
            .entrySet()
            .stream()
            .filter(entry -> entry.getValue().schemaId().equals(schema) && entry.getValue().schemaRevision() == 1
                    && entry.getValue().encoding() == CodecDescriptor.Encoding.EXACT_BYTES)
            .reduce((x, y) -> {
                throw unavailable("Ambiguous exact content codec");
            })
            .orElseThrow(() -> unavailable("Pinned Release lacks required exact content codec: " + schema));
        MaterialBlock block = new MaterialBlock(RAW, bytes);
        bundle.add(block);
        return new SchemaContent(schema, 1, codec.getKey(), new Blob(block.digest(), bytes.length, "application/json"));
    }

    static final class MaterialBlock {
        final String schema;
        final byte[] bytes;
        MaterialBlock(String schema, byte[] bytes) {
            this.schema = Objects.requireNonNull(schema);
            this.bytes = Objects.requireNonNull(bytes).clone();
            if ((bytes.length == 0 && !RAW.equals(schema)) || bytes.length > 16 * 1024 * 1024)
                throw unavailable("Material block exceeds storage bound");
        }
        String digest() { return PostgresManagedRuntime.digest(bytes); }
    }

    static final class Bundle {
        final LinkedHashMap<String, MaterialBlock> blocks = new LinkedHashMap<>();
        final LinkedHashMap<String, Material> materials = new LinkedHashMap<>();
        long bytes;

        void add(Material material) {
            add(new MaterialBlock(material.schema(), material.bytes()));
            materials.putIfAbsent(material.digest(), material);
        }

        void add(MaterialBlock block) {
            MaterialBlock old = blocks.get(block.digest());
            if (old != null) {
                same(old.schema, block.schema, "same digest storage schema");
                same(old.bytes, block.bytes, "same digest bytes");
                return;
            }
            if (blocks.size() >= 2048 || block.bytes.length > 64L * 1024 * 1024 - bytes) {
                throw unavailable("Material closure exceeds storage bound");
            }
            blocks.put(block.digest(), block);
            bytes += block.bytes.length;
        }
    }

    /**
     * Resolves the closed typed graph and pins exact external artifacts before holding Session locks.
     */
    static void closeBundle(Bundle bundle, ReleaseManifest release, RuntimeDescriptor runtime, TurnRef owner,
            ManagedMaterialHost host) {
        Map<String, Long> artifacts = new LinkedHashMap<>();
        for (ArtifactReference artifact : release.executionArtifacts().classpath()) {
            artifact(artifacts, artifact.content());
        }
        for (ArtifactReference artifact : release.executionArtifacts().platform().nativeLibraries()) {
            artifact(artifacts, artifact.content());
        }
        for (ArtifactReference artifact : runtime.nativeLibraries()) {
            artifact(artifacts, artifact.content());
        }
        ArrayDeque<Material> pending = new ArrayDeque<>(bundle.materials.values());
        Set<String> visited = new HashSet<>();
        Set<String> requiredCasBlobs = new HashSet<>();
        Set<String> verifiedWorkspaceSources = new HashSet<>();
        while (!pending.isEmpty()) {
            Material material = pending.removeFirst();
            if (!visited.add(material.digest())) {
                continue;
            }
            List<Blob> ordinary = material instanceof ReleaseManifest releaseMaterial
                    ? SessionBindingResolver.Prepared.requiredBlobs(releaseMaterial)
                    : material instanceof RuntimeDescriptor runtimeMaterial
                    ? List.of(runtimeMaterial.environment().content())
                    : MaterialClosure.blobs(material);
            ordinary.forEach(blob -> requiredCasBlobs.add(blob.digest()));
            for (MaterialReference reference : MaterialClosure.directReferences(material, release)) {
                if (reference.kind() == MaterialReference.Kind.RUNTIME_DISTRIBUTION) {
                    same(reference.digest(), runtime.distributionDigest(), "actual runtime distribution");
                    continue;
                }
                MaterialBlock block = bundle.blocks.get(reference.digest());
                if (reference.kind() == MaterialReference.Kind.SOURCE_EVIDENCE) {
                    requireSourceEvidence(material, reference, block, owner, host, verifiedWorkspaceSources);
                    continue;
                }
                if (artifacts.containsKey(reference.digest()) && !requiredCasBlobs.contains(reference.digest())) {
                    continue;
                }
                String schema = reference.expectedSchema().orElseThrow();
                if (block == null) {
                    block = new MaterialBlock(schema, host.content(reference.digest(), schema));
                    same(block.digest(), reference.digest(), "resolved dependency digest");
                    bundle.add(block);
                }
                same(block.schema, schema, "resolved dependency schema");
                if (reference.kind() == MaterialReference.Kind.TYPED_MATERIAL) {
                    Material typed = readMaterial(schema, block.bytes, reference.digest());
                    bundle.materials.putIfAbsent(typed.digest(), typed);
                    pending.addLast(typed);
                }
            }
            for (Blob blob : MaterialClosure.blobs(material)) {
                if (artifacts.containsKey(blob.digest())) {
                    same(artifacts.get(blob.digest()), blob.byteLength(), "artifact byte length");
                }
                if (!artifacts.containsKey(blob.digest()) || requiredCasBlobs.contains(blob.digest())) {
                    MaterialBlock block = bundle.blocks.get(blob.digest());
                    if (block == null) {
                        throw unavailable("Referenced blob unavailable");
                    }
                    same((long) block.bytes.length, blob.byteLength(), "referenced blob byte length");
                }
            }
        }
        for (var entry : artifacts.entrySet()) {
            verifyArtifact(entry.getKey(), OptionalLong.of(entry.getValue()), owner, host);
        }
        verifyArtifact(runtime.distributionDigest(), OptionalLong.empty(), owner, host);
    }

    /** Checks external Workspace identity through its retained owner before Session locks are acquired. */
    static void requireSourceEvidence(Material material, MaterialReference reference, MaterialBlock block,
            TurnRef owner, ManagedMaterialHost host, Set<String> verifiedWorkspaceSources) {
        if (reference.kind() != MaterialReference.Kind.SOURCE_EVIDENCE)
            throw unavailable("Source authority reference required");
        String schema = switch (reference.role()) {
            case "command-intent" -> CommandIntentCodec.INTENT_VERSION;
            case "effective-profile" -> "cfa.effective-profile/1";
            case "workspace-plan", "workspace-execution-domain" -> null;
            default -> throw unavailable("Unsupported original source authority role");
        };
        if (schema != null) {
            if (block == null || !schema.equals(block.schema) || !reference.digest().equals(block.digest()))
                throw unavailable("Original source authority material unavailable");
            return;
        }
        WorkspaceTarget target;
        if (material instanceof PreparedWorkspaceMutation mutation) target = mutation.target();
        else if (material instanceof PreparedWorkspaceCommand command) target = command.target();
        else throw unavailable("Workspace source requires its original prepared operation");
        PreparedOperation prepared = (PreparedOperation) material;
        same(prepared.source().turnRef(), owner, "Workspace closure owner Turn");
        same(target.sessionRef(), owner.sessionRef(), "Workspace closure owner Session");
        same(reference.digest(), reference.role().equals("workspace-plan") ? target.planDigest()
                : target.executionDomainRef(), "Workspace source reference");
        if (!(host instanceof ManagedWorkspaceHost workspace))
            throw unavailable("Workspace source requires its original Workspace Host");
        if (!verifiedWorkspaceSources.contains(prepared.digest())) {
            same(target, Objects.requireNonNull(workspace.originalWorkspaceTarget(prepared.source(),
                    prepared.source().resourceBindingId())), "original retained Workspace target");
            verifiedWorkspaceSources.add(prepared.digest());
        }
    }

    private static void artifact(Map<String, Long> artifacts, Blob blob) {
        Long old = artifacts.putIfAbsent(blob.digest(), blob.byteLength());
        if (old != null) {
            same(old, blob.byteLength(), "immutable artifact length");
        }
    }

    private static void verifyArtifact(String expected, OptionalLong declaredLength, TurnRef owner,
            ManagedMaterialHost host) {
        long total = 0;
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
        try (InputStream stream =
                Objects.requireNonNull(host.openArtifact(expected), "Exact artifact stream unavailable")) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = stream.read(buffer)) != -1) {
                if (read == 0) {
                    continue;
                }
                total += read;
                if (total > 2L * 1024 * 1024 * 1024 || declaredLength.isPresent() && total > declaredLength.getAsLong()) {
                    throw unavailable("Immutable artifact exceeds its declared bound");
                }
                digest.update(buffer, 0, read);
            }
        } catch (IOException failure) {
            throw new IllegalStateException("Immutable artifact is unavailable", failure);
        }
        if (declaredLength.isPresent()) {
            same(total, declaredLength.getAsLong(), "immutable artifact length");
        }
        same("sha256:" + HexFormat.of().formatHex(digest.digest()), expected, "immutable artifact bytes");
        host.retainArtifact(expected, total, owner);
    }

    private static Material readMaterial(String schema, byte[] bytes, String digest) {
        return switch (schema) {
            case ReleaseManifest.SCHEMA -> ReleaseManifest.read(bytes, digest);
            case SessionBinding.SCHEMA -> SessionBinding.read(bytes, digest);
            case CommandTrust.SCHEMA -> CommandTrust.read(bytes, digest);
            case CommandMaterial.SCHEMA -> CommandMaterial.read(bytes, digest);
            case StepMaterial.SCHEMA -> StepMaterial.read(bytes, digest);
            case PreparedCall.SCHEMA -> PreparedCall.read(bytes, digest);
            case PreparedWorkspaceMutation.SCHEMA, PreparedBusinessOperation.SCHEMA -> PreparedOperations.read(bytes, digest);
            case RefundIntent.SCHEMA -> RefundIntent.read(bytes, digest);
            case ApprovalPolicyMaterial.SCHEMA -> ApprovalPolicyMaterial.read(bytes, digest);
            case RuntimeDescriptor.SCHEMA -> RuntimeDescriptor.read(bytes, digest);
            case RuntimeCompatibility.SCHEMA -> RuntimeCompatibility.read(bytes, digest);
            case RuntimeAttestation.SCHEMA -> RuntimeAttestation.read(bytes, digest);
            case InvocationAuthority.SCHEMA -> InvocationAuthority.read(bytes, digest);
            default -> throw unavailable("Unexpected material in preparation closure");
        };
    }
    private ManagedMaterialBundle() {}
}
