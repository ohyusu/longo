package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.nio.file.attribute.PosixFilePermission;
import java.util.*;

/** Exact file changes proposed for one original occurrence; no filesystem is touched by this value. @hidden */
public record PreparedWorkspaceMutation(PreparedOperationSource source, WorkspaceTarget target,
        String expectedWorkspaceDigest, List<FileChange> changes, List<String> createdDirectories)
        implements PreparedOperation {
    public static final String SCHEMA = WorkspacePreparedValues.SCHEMA;
    private static final Set<String> FIELDS = Set.of("schema", "kind", "source", "target", "expectedWorkspaceDigest",
            "changes", "createdDirectories", "effectKind", "recoveryKind");

    public PreparedWorkspaceMutation {
        WorkspacePreparedValues.source(source, target);
        expectedWorkspaceDigest = WireScalars.digest(expectedWorkspaceDigest, "expectedWorkspaceDigest");
        changes = MaterialValues.list(changes, 1, 32, false, value -> value);
        createdDirectories = MaterialValues.list(createdDirectories, 0, 128, true,
                value -> WorkspacePreparedValues.path(value, false));
        var paths = new HashSet<String>();
        for (FileChange change : changes) {
            if (!paths.add(change.path())) throw MaterialValues.invalid("duplicate file path");
        }
        for (String path : paths) {
            for (String other : paths) {
                if (!path.equals(other) && other.startsWith(path + "/")) throw MaterialValues.invalid("file path ancestry");
            }
        }
        for (String directory : createdDirectories) {
            if (paths.contains(directory) || paths.stream().noneMatch(path -> path.startsWith(directory + "/")))
                throw MaterialValues.invalid("unrelated created directory");
        }
    }

    public enum FileKind { ABSENT, REGULAR }

    /** Empty permissions on a regular file means exact mode 000, never unknown/default permissions. */
    public record FileState(FileKind kind, Optional<Blob> content, Set<PosixFilePermission> permissions) {
        public FileState {
            Objects.requireNonNull(kind, "kind"); Objects.requireNonNull(content, "content");
            permissions = Set.copyOf(permissions);
            if ((kind == FileKind.REGULAR) != content.isPresent() || kind == FileKind.ABSENT && !permissions.isEmpty())
                throw MaterialValues.invalid("file state");
            if (content.isPresent() && content.orElseThrow().byteLength() > 64L * 1024 * 1024)
                throw MaterialValues.invalid("file material size");
        }
        static FileState from(RawJsonValue input) {
            var f = MaterialValues.object(input, Set.of("kind", "content", "permissions"), Set.of("kind", "permissions"));
            return new FileState(MaterialValues.enumeration(f.get("kind"), FileKind.class),
                    f.has("content") ? Optional.of(Blob.from(f.get("content"))) : Optional.empty(),
                    Set.copyOf(MaterialValues.array(f.get("permissions"), true,
                            value -> MaterialValues.enumeration(value, PosixFilePermission.class))));
        }
        Map<String, Object> fields() {
            return MaterialValues.fields("kind", kind, "content", content,
                    "permissions", permissions.stream().map(Enum::name).sorted().toList());
        }
        @Override public String toString() { return "FileState[redacted]"; }
    }

    public record FileChange(String path, FileState before, FileState after) {
        public FileChange {
            path = WorkspacePreparedValues.path(path, false);
            Objects.requireNonNull(before, "before"); Objects.requireNonNull(after, "after");
            if (before.equals(after)) throw MaterialValues.invalid("empty file change");
        }
        static FileChange from(RawJsonValue input) {
            var f = MaterialValues.object(input, Set.of("path", "before", "after"));
            return new FileChange(MaterialValues.string(f.get("path")), FileState.from(f.get("before")), FileState.from(f.get("after")));
        }
        Map<String, Object> fields() { return MaterialValues.fields("path", path, "before", before.fields(), "after", after.fields()); }
        @Override public String toString() { return "FileChange[redacted]"; }
    }

    public String schema() { return SCHEMA; }
    public String kind() { return "WORKSPACE_MUTATION"; }
    public String effectKind() { return "WRITE"; }
    public String recoveryKind() { return WorkspacePreparedValues.RECOVERY; }
    public CanonicalMaterial value() { return MaterialValues.encode(fields()); }
    public static PreparedWorkspaceMutation read(byte[] bytes, String digest) { return MaterialValues.read(bytes, digest, PreparedWorkspaceMutation::from); }
    static PreparedWorkspaceMutation from(RawJsonValue input) {
        var f = MaterialValues.object(input, FIELDS);
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        MaterialValues.same("WORKSPACE_MUTATION", MaterialValues.string(f.get("kind")), "kind");
        MaterialValues.same("WRITE", MaterialValues.string(f.get("effectKind")), "effectKind");
        MaterialValues.same(WorkspacePreparedValues.RECOVERY, MaterialValues.string(f.get("recoveryKind")), "recoveryKind");
        return new PreparedWorkspaceMutation(PreparedOperationSource.from(f.get("source")), WorkspaceTarget.from(f.get("target")),
                MaterialValues.string(f.get("expectedWorkspaceDigest")), MaterialValues.array(f.get("changes"), false, FileChange::from),
                MaterialValues.array(f.get("createdDirectories"), true, MaterialValues::string));
    }
    Map<String, Object> fields() {
        return MaterialValues.fields("schema", schema(), "kind", kind(), "source", source.fields(), "target", target.fields(),
                "expectedWorkspaceDigest", expectedWorkspaceDigest, "changes", changes.stream().map(FileChange::fields).toList(),
                "createdDirectories", createdDirectories, "effectKind", effectKind(), "recoveryKind", recoveryKind());
    }
    @Override public String toString() { return "PreparedWorkspaceMutation[redacted]"; }
}
