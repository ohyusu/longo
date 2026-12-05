package io.github.ohyusu.longo.skill;

import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.util.*;
import static io.github.ohyusu.longo.skill.SkillMaterialValues.*;

/**
 * One strict canonical snapshot codec. Successful decoding establishes bytes, not provenance or permission.
 */
public final class SkillSnapshotCodec {

    /**
     * Encodes the complete snapshot manifest with canonical package, file and active-name ordering.
     *
     * @param value validated complete snapshot
     * @return canonical manifest bytes and their digest
     */
    public static CanonicalMaterial encode(SkillSnapshot value) {
        Objects.requireNonNull(value);
        var origin = value.origin();
        var packages = new ArrayList<Object>();
        for (var revision : value.revisions()) {
            var files = new ArrayList<Object>();
            for (var f : value.files(revision.name())) files.add(Map.of("path", f.path(), "byteLength", Long.toString(f.byteLength()), "digest", f.digest(), "chunks", f.chunks().stream().map(SkillSnapshotCodec::chunk).toList()));
            packages.add(Map.of("name", revision.name(), "version", revision.version(), "packageDigest", revision.packageDigest(), "files", files));
        }
        return SkillMaterialValues.encode(Map.of("schema", SkillSnapshot.SCHEMA, "origin", Map.of("kind", origin.kind().name(), "declaringActor", actor(origin.declaringActor()), "declarationId", origin.declarationId()), "activeNames", value.activeNames().stream().sorted().toList(), "packages", packages));
    }

    /**
     * Reconstructs a complete snapshot and requires its exact manifest and chunk set.
     *
     * @param canonicalManifest complete canonical snapshot manifest bytes
     * @param exactChunks original chunks keyed by digest, with no missing or additional entries
     * @return validated complete snapshot, without establishing origin authority or permission
     */
    public static SkillSnapshot read(byte[] canonicalManifest, Map<String, byte[]> exactChunks) {
        var f = root(canonicalManifest, SkillSnapshot.SCHEMA, "schema", "origin", "activeNames", "packages");
        var o = obj(f.get("origin"), "kind", "declaringActor", "declarationId");
        var origin = new SkillSnapshot.Origin(SkillSnapshot.Origin.Kind.valueOf(str(o.get("kind"))), actor(o.get("declaringActor")), str(o.get("declarationId")));
        SkillSnapshot.requireOrigin(origin);
        var rawPackages = arr(f.get("packages"));
        var rawActive = arr(f.get("activeNames"));
        if (rawPackages.size() > SkillSnapshot.MAX_PACKAGES || rawActive.size() > SkillSnapshot.MAX_PACKAGES)
            throw new IllegalArgumentException("Package count");
        var active = new LinkedHashSet<String>();
        for (var v : rawActive) if (!active.add(str(v)))
            throw new IllegalArgumentException("Duplicate active name");
        var revisions = new ArrayList<SkillSnapshot.Revision>();
        var allFiles = new TreeMap<String, List<SkillSnapshot.File>>();
        int fileCount = 0;
        for (var input : rawPackages) {
            var p = obj(input, "name", "version", "packageDigest", "files");
            var revision = new SkillSnapshot.Revision(str(p.get("name")), str(p.get("version")), str(p.get("packageDigest")));
            revisions.add(revision);
            var files = new ArrayList<SkillSnapshot.File>();
            for (var value : arr(p.get("files"))) {
                if (++fileCount > SkillSnapshot.MAX_FILES)
                    throw new IllegalArgumentException("File count");
                var x = obj(value, "path", "byteLength", "digest", "chunks");
                var chunks = new ArrayList<SkillSnapshot.ChunkRef>();
                var raw = arr(x.get("chunks"));
                if (raw.size() > 4)
                    throw new IllegalArgumentException("File chunk count");
                for (var item : raw) {
                    var c = obj(item, "digest", "byteLength", "mediaType");
                    chunks.add(new SkillSnapshot.ChunkRef(str(c.get("digest")), count(c.get("byteLength")), str(c.get("mediaType"))));
                }
                files.add(new SkillSnapshot.File(str(x.get("path")), count(x.get("byteLength")), str(x.get("digest")), chunks));
            }
            if (allFiles.putIfAbsent(revision.name(), files) != null)
                throw new IllegalArgumentException("Duplicate package");
        }
        var value = new SkillSnapshot(origin, revisions, active, allFiles, exactChunks);
        exact(canonicalManifest, value.manifest());
        return value;
    }

    private static Map<String, Object> chunk(SkillSnapshot.ChunkRef value) {
        return Map.of("digest", value.digest(), "byteLength", Long.toString(value.byteLength()), "mediaType", value.mediaType());
    }

    private SkillSnapshotCodec() {
    }
}
