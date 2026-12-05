package io.github.ohyusu.longo.code.workspace;

import io.github.ohyusu.longo.code.evidence.CodeDigests;
import io.github.ohyusu.longo.code.evidence.CodeJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.*;

/**
 * Exact immutable file payload. Preparation reads only; it opens no journal or CodeWorkspace.
 * A payload is not authority. The owning Host must bind it to the original prepared material,
 * current permission and complete held Workspace writer claim before applying it.
 * @hidden
 */
public final class PreparedFilePatch {
    public static final int MAX_FILE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_CHANGES = 32;
    private final List<Change> changes;
    private final List<String> createdDirectories;
    private final String digest;

    private PreparedFilePatch(List<Change> changes, List<String> directories) {
        if (changes.size() > MAX_CHANGES) throw new IllegalArgumentException("Prepared patch bounds exceeded");
        this.changes = List.copyOf(changes);
        if (changes.isEmpty() || changes.size() > MAX_CHANGES || directories.size() > 128) {
            throw new IllegalArgumentException("Prepared patch bounds exceeded");
        }
        Set<String> names = new HashSet<>();
        Set<String> portableNames = new HashSet<>();
        for (Change change : changes) {
            if (!names.add(change.path())) throw new IllegalArgumentException("Duplicate prepared path");
            String portable = java.text.Normalizer.normalize(change.path(), java.text.Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
            if (!portableNames.add(portable)) throw new IllegalArgumentException("Ambiguous prepared path spelling");
        }
        for (String name : names) {
            if (names.stream().anyMatch(other -> other.startsWith(name + "/")))
                throw new IllegalArgumentException("Prepared file path is an ancestor");
        }
        for (String name : portableNames) {
            if (portableNames.stream().anyMatch(other -> other.startsWith(name + "/")))
                throw new IllegalArgumentException("Ambiguous prepared file ancestry");
        }
        var ordered = directories.stream().map(PreparedFilePatch::path)
                .sorted(Comparator.comparingInt(PreparedFilePatch::depth).thenComparing(String::compareTo)).toList();
        if (new HashSet<>(ordered).size() != ordered.size()) throw new IllegalArgumentException("Duplicate directory");
        if (ordered.stream().map(value -> java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFC)
                .toLowerCase(Locale.ROOT)).distinct().count() != ordered.size())
            throw new IllegalArgumentException("Ambiguous prepared directory spelling");
        for (String dir : ordered) {
            if (names.contains(dir) || names.stream().noneMatch(name -> name.startsWith(dir + "/")))
                throw new IllegalArgumentException("Unrelated prepared directory");
        }
        this.createdDirectories = ordered;
        this.digest = metadataDigest(this.changes.stream().map(Change::identity).toList(), createdDirectories);
    }

    /** Rebuilds exactly retained bytes and directory declarations without consulting or modifying the filesystem. */
    public static PreparedFilePatch retained(List<Change> changes, List<String> createdDirectories) {
        return new PreparedFilePatch(changes, createdDirectories);
    }

    /** Verifies exact original file images and discovers missing parents without creating files or directories. */
    public static PreparedFilePatch prepare(WorkspacePaths paths, List<Change> changes) throws IOException {
        Objects.requireNonNull(paths, "paths");
        if (changes.size() > MAX_CHANGES) throw new IllegalArgumentException("Prepared patch bounds exceeded");
        var snapshot = List.copyOf(changes);
        if (snapshot.isEmpty() || snapshot.size() > MAX_CHANGES) throw new IllegalArgumentException("Prepared patch bounds exceeded");
        var directories = new HashSet<String>();
        var identities = new ArrayList<Path>();
        for (Change change : snapshot) {
            verify(paths, change.path(), change.before());
            Path target = paths.resolve(change.path());
            if (change.before().exists()) {
                for (Path other : identities) {
                    if (Files.isSameFile(other, target)) throw new IOException("Prepared paths alias the same file");
                }
                identities.add(target);
            }
            Path parent = target.getParent();
            while (!parent.equals(paths.root()) && !Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
                directories.add(paths.relative(parent));
                if (directories.size() > 128) throw new IllegalArgumentException("Prepared directory bound exceeded");
                parent = parent.getParent();
            }
            if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Prepared parent is not a directory");
            paths.rejectSymlinks(parent);
        }
        return new PreparedFilePatch(snapshot, List.copyOf(directories));
    }

    public List<Change> changes() { return changes; }
    public List<String> createdDirectories() { return createdDirectories; }
    public String digest() { return digest; }

    /** Reads a bounded exact POSIX image; unsupported modes are rejected rather than represented as mode 000. */
    public static Image readImage(WorkspacePaths paths, String relative) throws IOException {
        Path target = paths.resolve(path(relative));
        paths.rejectSymlinks(target);
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return Image.absent();
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.size(target) > MAX_FILE_BYTES)
            throw new IOException("Prepared file is not a bounded regular file");
        byte[] bytes;
        try (var input = Files.newInputStream(target, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes(MAX_FILE_BYTES + 1);
        }
        if (bytes.length > MAX_FILE_BYTES) throw new IOException("Prepared file exceeds bound");
        try {
            return Image.regular(bytes, Files.getPosixFilePermissions(target, LinkOption.NOFOLLOW_LINKS));
        } catch (UnsupportedOperationException unsupported) {
            throw new IOException("Exact POSIX file modes are required by this adapter", unsupported);
        }
    }

    static void verify(WorkspacePaths paths, String relative, Image expected) throws IOException {
        if (!readImage(paths, relative).equals(expected)) throw new IOException("Prepared file changed: " + relative);
    }

    static String path(String value) {
        Objects.requireNonNull(value, "path");
        if (value.isBlank() || value.length() > 4096 || value.startsWith("/") || value.indexOf('\\') >= 0
                || value.indexOf(':') >= 0 || value.indexOf('\0') >= 0
                || value.codePoints().anyMatch(cp -> cp >= 0xd800 && cp <= 0xdfff)) throw new IllegalArgumentException("Invalid prepared path");
        for (String segment : value.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..") || segment.equalsIgnoreCase(".git")
                    || WorkspacePaths.isPrivateComponent(segment)) throw new IllegalArgumentException("Reserved prepared path");
        }
        return value;
    }

    private static int depth(String path) { return path.split("/").length; }

    static String metadataDigest(List<Map<String, Object>> changes, List<String> directories) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("schema", "compileflow-agent.prepared-file-patch/v1");
        fields.put("changes", changes); fields.put("createdDirectories", directories);
        return "sha256:" + CodeDigests.sha256(CodeJson.write(fields).getBytes(StandardCharsets.UTF_8));
    }

    static Map<String, Object> imageIdentity(String sha256, List<String> permissions) {
        var fields = new LinkedHashMap<String, Object>();
        fields.put("sha256", sha256); fields.put("permissions", permissions.stream().sorted().toList());
        return fields;
    }

    public record Change(String path, Image before, Image after) {
        public Change {
            path = PreparedFilePatch.path(path);
            Objects.requireNonNull(before, "before"); Objects.requireNonNull(after, "after");
            if (before.equals(after)) throw new IllegalArgumentException("Prepared file has no change");
        }
        private Map<String, Object> identity() {
            var fields = new LinkedHashMap<String, Object>();
            fields.put("path", path); fields.put("before", before.identity()); fields.put("after", after.identity());
            return fields;
        }
        @Override public String toString() { return "PreparedFileChange[redacted]"; }
    }

    public static final class Image {
        private final boolean exists;
        private final byte[] bytes;
        private final Set<PosixFilePermission> permissions;
        private Image(boolean exists, byte[] bytes, Set<PosixFilePermission> permissions) {
            if (bytes.length > MAX_FILE_BYTES || !exists && (bytes.length != 0 || !permissions.isEmpty()))
                throw new IllegalArgumentException("Invalid prepared image");
            this.exists = exists; this.bytes = bytes.clone(); this.permissions = Set.copyOf(permissions);
        }
        public static Image absent() { return new Image(false, new byte[0], Set.of()); }
        public static Image regular(byte[] bytes, Set<PosixFilePermission> permissions) { return new Image(true, bytes, permissions); }
        public boolean exists() { return exists; }
        public byte[] bytes() { return bytes.clone(); }
        public Set<PosixFilePermission> permissions() { return permissions; }
        public String sha256() { return exists ? CodeDigests.sha256(bytes) : "absent"; }
        private Map<String, Object> identity() {
            return imageIdentity(sha256(), permissions.stream().map(Enum::name).sorted().toList());
        }
        @Override public boolean equals(Object other) {
            return other instanceof Image image && exists == image.exists && Arrays.equals(bytes, image.bytes)
                    && permissions.equals(image.permissions);
        }
        @Override public int hashCode() { return Objects.hash(exists, Arrays.hashCode(bytes), permissions); }
        @Override public String toString() { return "PreparedFileImage[redacted]"; }
    }

    @Override public String toString() { return "PreparedFilePatch[redacted]"; }
}
