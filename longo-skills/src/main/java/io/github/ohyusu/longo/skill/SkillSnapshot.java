package io.github.ohyusu.longo.skill;

import io.github.ohyusu.longo.api.wire.*;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;

/**
 * Immutable complete package bytes. Origin is a Host declaration, never inferred from text or an authorization.
 */
public final class SkillSnapshot {

    /**
     * Canonical schema identifier for a complete Skill snapshot.
     */
    public static final String SCHEMA = "cfa.skill-snapshot/1";

    /**
     * Maximum number of original bytes in one retained file.
     */
    public static final long MAX_FILE_BYTES = 64L * 1024 * 1024;

    /**
     * Bounds on ordinary chunk bytes, total snapshot files and total snapshot packages, respectively.
     */
    public static final int MAX_CHUNK_BYTES = 16 * 1024 * 1024, MAX_FILES = 512, MAX_PACKAGES = 256;

    /**
     * Known derived origins are deliberately unsupported until a current source authority bridge exists.
     *
     * @param kind declared origin category
     * @param declaringActor Host-declared actor identity
     * @param declarationId original bounded declaration identity
     */
    public record Origin(Kind kind, CommandIntentInput.IntentActor declaringActor, String declarationId) {

        /**
         * Declared origin categories; snapshot capture currently accepts only independently authored packages.
         */
        public enum Kind {

            /** Package declared independently authored by its Host. */
            INDEPENDENT_AUTHORED,
            /** Session-derived package requiring an unsupported current source-authority bridge. */
            SESSION_DERIVED,
            /** Local-memory-derived package requiring an unsupported current source-authority bridge. */
            LOCAL_MEMORY_DERIVED
        }

        /**
         * Validates the origin declaration containers and identity without authenticating the actor.
         *
         * @param kind declared origin category
         * @param declaringActor Host-declared actor identity
         * @param declarationId original bounded declaration identity
         */
        public Origin {
            Objects.requireNonNull(kind);
            Objects.requireNonNull(declaringActor);
            declarationId = WireScalars.opaqueRef(declarationId, "declarationId");
        }

        @Override
        public String toString() {
            return "SkillOrigin[kind=" + kind + "]";
        }
    }

    /**
     * Exact package revision bound into the snapshot manifest.
     *
     * @param name canonical package name
     * @param version bounded package version
     * @param packageDigest lowercase hexadecimal package digest
     */
    public record Revision(String name, String version, String packageDigest) {

        /**
         * Validates the package name, version bound and hexadecimal digest.
         *
         * @param name canonical package name
         * @param version bounded package version
         * @param packageDigest lowercase hexadecimal package digest
         */
        public Revision {
            name = SkillMaterialValues.text(name, "name", 64);
            if (!name.matches("[a-z0-9]+(?:-[a-z0-9]+)*"))
                throw new IllegalArgumentException("Skill name");
            version = SkillMaterialValues.text(version, "version", 128);
            if (!Objects.requireNonNull(packageDigest).matches("[0-9a-f]{64}"))
                throw new IllegalArgumentException("Package digest");
        }
    }

    /**
     * Exact ordinary-byte chunk; no compression, code loading, or executable permission is implied.
     *
     * @param digest digest reference to the original chunk bytes
     * @param byteLength positive byte length within the chunk bound
     * @param mediaType application/octet-stream for ordinary uncompressed bytes
     */
    public record ChunkRef(String digest, long byteLength, String mediaType) {

        /**
         * Validates the chunk digest, positive byte bound and ordinary-byte media type.
         *
         * @param digest digest reference to the original chunk bytes
         * @param byteLength positive byte length within the chunk bound
         * @param mediaType application/octet-stream for ordinary uncompressed bytes
         */
        public ChunkRef {
            digest = SkillMaterialValues.ref(digest);
            if (byteLength < 1 || byteLength > MAX_CHUNK_BYTES)
                throw new IllegalArgumentException("Chunk byte limit");
            if (!"application/octet-stream".equals(mediaType))
                throw new IllegalArgumentException("Chunk media type");
        }
    }

    /**
     * One complete file and the ordered original chunks that cover it.
     *
     * @param path validated relative package path
     * @param byteLength complete file length within the file bound
     * @param digest digest reference to the complete original file
     * @param chunks ordered chunks covering the exact file length
     */
    public record File(String path, long byteLength, String digest, List<ChunkRef> chunks) {

        /**
         * Copies chunks and validates the path, digest, canonical chunk boundaries and exact coverage.
         *
         * @param path validated relative package path
         * @param byteLength complete file length within the file bound
         * @param digest digest reference to the complete original file
         * @param chunks ordered chunks covering the exact file length
         */
        public File {
            path = SkillSnapshot.path(path);
            digest = SkillMaterialValues.ref(digest);
            chunks = List.copyOf(chunks);
            if (byteLength < 0 || byteLength > MAX_FILE_BYTES || chunks.size() > 4)
                throw new IllegalArgumentException("File byte limit");
            long total = 0;
            for (int i = 0; i < chunks.size(); i++) {
                var c = chunks.get(i);
                if (i + 1 < chunks.size() && c.byteLength() != MAX_CHUNK_BYTES)
                    throw new IllegalArgumentException("Noncanonical chunk boundary");
                total = Math.addExact(total, c.byteLength());
            }
            if (total != byteLength)
                throw new IllegalArgumentException("Chunk coverage");
        }
    }

    private final Origin origin;

    private final List<Revision> revisions;

    private final Set<String> active;

    private final Map<String, List<File>> files;

    private final Map<String, byte[]> content;

    private final CanonicalMaterial manifest;

    SkillSnapshot(Origin origin, List<Revision> revisions, Set<String> active, Map<String, List<File>> files, Map<String, byte[]> content) {
        requireOrigin(origin);
        this.origin = origin;
        if (revisions.isEmpty() || revisions.size() > MAX_PACKAGES)
            throw new IllegalArgumentException("Package count");
        this.revisions = revisions.stream().sorted(Comparator.comparing(Revision::name)).toList();
        this.active = Set.copyOf(active);
        var names = new HashSet<String>();
        for (var r : this.revisions) if (!names.add(r.name()))
            throw new IllegalArgumentException("Duplicate package");
        if (!names.containsAll(this.active) || !files.keySet().equals(names))
            throw new IllegalArgumentException("Package selection");
        if (content.size() > MAX_FILES + 3)
            throw new IllegalArgumentException("Chunk count");
        var copied = new TreeMap<String, byte[]>();
        long retained = 0;
        for (var e : content.entrySet()) {
            SkillMaterialValues.ref(e.getKey());
            byte[] supplied = Objects.requireNonNull(e.getValue());
            retained = Math.addExact(retained, supplied.length);
            if (supplied.length < 1 || supplied.length > MAX_CHUNK_BYTES || retained > MAX_FILE_BYTES)
                throw new IllegalArgumentException("Chunk byte limit");
            // Hash only the owned copy: a caller may mutate its supplied byte array concurrently.
            byte[] ownedBytes = supplied.clone();
            if (!SkillMaterialValues.digest(ownedBytes).equals(e.getKey()))
                throw new IllegalArgumentException("Chunk content mismatch");
            copied.put(e.getKey(), ownedBytes);
        }
        var owned = new TreeMap<String, List<File>>();
        var used = new HashSet<String>();
        int count = 0;
        long logical = 0;
        for (var revision : this.revisions) {
            var entries = files.get(revision.name()).stream().sorted(Comparator.comparing(File::path)).toList();
            var seen = new HashSet<String>();
            var foldedPaths = new TreeSet<String>();
            for (var f : entries) foldedPaths.add(f.path().toLowerCase(Locale.ROOT));
            for (String p : foldedPaths) {
                int slash = p.indexOf('/');
                while (slash >= 0) {
                    if (foldedPaths.contains(p.substring(0, slash)))
                        throw new IllegalArgumentException("File and directory path collision");
                    slash = p.indexOf('/', slash + 1);
                }
            }
            MessageDigest packageHash = SkillMaterialValues.sha();
            File skill = null;
            for (var f : entries) {
                if (++count > MAX_FILES || !seen.add(f.path().toLowerCase(Locale.ROOT)))
                    throw new IllegalArgumentException("File count or path collision");
                logical = Math.addExact(logical, f.byteLength());
                if (logical > MAX_FILE_BYTES)
                    throw new IllegalArgumentException("Snapshot byte limit");
                byte[] p = f.path().getBytes(StandardCharsets.UTF_8);
                length(packageHash, p.length);
                packageHash.update(p);
                length(packageHash, f.byteLength());
                MessageDigest fileHash = SkillMaterialValues.sha();
                for (var chunk : f.chunks()) {
                    byte[] b = copied.get(chunk.digest());
                    if (b == null || b.length != chunk.byteLength())
                        throw new IllegalArgumentException("Missing chunk");
                    fileHash.update(b);
                    packageHash.update(b);
                    used.add(chunk.digest());
                }
                if (!("sha256:" + HexFormat.of().formatHex(fileHash.digest())).equals(f.digest()))
                    throw new IllegalArgumentException("File digest mismatch");
                if (f.path().equals("SKILL.md"))
                    skill = f;
            }
            if (skill == null || skill.byteLength() > 1_048_576 || !HexFormat.of().formatHex(packageHash.digest()).equals(revision.packageDigest()))
                throw new IllegalArgumentException("Package digest or SKILL.md mismatch");
            byte[] skillBytes = bytes(skill, copied);
            if (!new SkillLoader().snapshotRevision(skillBytes, revision.packageDigest()).equals(revision))
                throw new IllegalArgumentException("Skill declaration mismatch");
            owned.put(revision.name(), entries);
        }
        if (!used.equals(copied.keySet()))
            throw new IllegalArgumentException("Unexpected chunks");
        this.files = Collections.unmodifiableMap(owned);
        this.content = Collections.unmodifiableMap(copied);
        manifest = SkillSnapshotCodec.encode(this);
    }

    /**
     * Captures all originals before returning. A derived origin fails before any package filesystem read.
     *
     * @param roots package roots to load and capture within the snapshot bounds
     * @param activeNames names of captured packages selected as active
     * @param origin Host declaration of independently authored package origin
     * @return complete immutable snapshot of the captured original package bytes
     */
    public static SkillSnapshot capture(List<Path> roots, Set<String> activeNames, Origin origin) {
        requireOrigin(origin);
        roots = List.copyOf(roots);
        if (roots.isEmpty() || roots.size() > MAX_PACKAGES)
            throw new IllegalArgumentException("Package count");
        var revisions = new ArrayList<Revision>();
        var files = new TreeMap<String, List<File>>();
        var blocks = new TreeMap<String, byte[]>();
        long total = 0;
        int count = 0;
        try {
            for (Path supplied : roots) {
                var loaded = new SkillLoader().load(supplied);
                Path root = loaded.root();
                var paths = new ArrayList<Path>();
                try (var walk = Files.walk(root)) {
                    walk.filter(p -> !p.equals(root)).limit(MAX_FILES + MAX_FILES + 1L).forEach(paths::add);
                }
                if (paths.size() > MAX_FILES * 2)
                    throw new IllegalArgumentException("Package entry count");
                paths.sort(Comparator.comparing(p -> relative(root, p)));
                var entries = new ArrayList<File>();
                for (Path p : paths) {
                    var attrs = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (attrs.isSymbolicLink())
                        throw new IllegalArgumentException("Snapshot symlink");
                    if (attrs.isDirectory())
                        continue;
                    if (!attrs.isRegularFile() || ++count > MAX_FILES)
                        throw new IllegalArgumentException("Snapshot regular files");
                    String path = path(relative(root, p));
                    long size = attrs.size();
                    total = Math.addExact(total, size);
                    if (size < 0 || total > MAX_FILE_BYTES)
                        throw new IllegalArgumentException("Snapshot byte limit");
                    var chunks = new ArrayList<ChunkRef>();
                    MessageDigest fileHash = SkillMaterialValues.sha();
                    long read = 0;
                    try (var input = Files.newInputStream(p, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                        while (read < size) {
                            int n = (int) Math.min(MAX_CHUNK_BYTES, size - read);
                            byte[] bytes = input.readNBytes(n);
                            if (bytes.length != n)
                                throw new IllegalArgumentException("Snapshot file changed");
                            fileHash.update(bytes);
                            String digest = SkillMaterialValues.digest(bytes);
                            byte[] previous = blocks.putIfAbsent(digest, bytes);
                            if (previous != null && !Arrays.equals(previous, bytes))
                                throw new IllegalArgumentException("Chunk collision");
                            chunks.add(new ChunkRef(digest, n, "application/octet-stream"));
                            read += n;
                        }
                        if (input.read() != -1)
                            throw new IllegalArgumentException("Snapshot file changed");
                    }
                    var after = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    if (!after.isRegularFile() || after.size() != size || !attrs.lastModifiedTime().equals(after.lastModifiedTime()) || !Objects.equals(attrs.fileKey(), after.fileKey()))
                        throw new IllegalArgumentException("Snapshot file changed");
                    entries.add(new File(path, size, "sha256:" + HexFormat.of().formatHex(fileHash.digest()), chunks));
                }
                var confirmed = new SkillLoader().load(root);
                if (!loaded.equals(confirmed))
                    throw new IllegalArgumentException("Snapshot package changed");
                if (files.putIfAbsent(loaded.name(), entries) != null)
                    throw new IllegalArgumentException("Duplicate skill");
                revisions.add(new Revision(loaded.name(), loaded.version(), loaded.packageDigest()));
            }
            return new SkillSnapshot(origin, revisions, activeNames, files, blocks);
        } catch (IOException failure) {
            throw new SkillLoadException("skill.snapshot-read-failed", "Could not capture original Skill bytes", failure);
        }
    }

    /**
     * Returns the immutable package revisions in canonical name order.
     *
     * @return retained package revisions
     */
    public List<Revision> revisions() {
        return revisions;
    }

    /**
     * Returns the immutable set of captured package names selected as active.
     *
     * @return active captured package names
     */
    public Set<String> activeNames() {
        return active;
    }

    /**
     * Returns the retained Host origin declaration.
     *
     * @return original origin declaration
     */
    public Origin origin() {
        return origin;
    }

    /**
     * Returns the retained file entries for one captured package.
     *
     * @param name name of a package in this snapshot
     * @return immutable file entries for the named package
     */
    public List<File> files(String name) {
        return Objects.requireNonNull(files.get(name), "Unknown package");
    }

    /**
     * Returns the canonical manifest binding the original package and chunk identities.
     *
     * @return canonical snapshot manifest bytes and digest
     */
    public CanonicalMaterial manifest() {
        return manifest;
    }

    /**
     * Detached original chunks; missing or additional chunks are rejected by the codec.
     *
     * @return immutable map of chunk digests to fresh copies of their original bytes
     */
    public Map<String, byte[]> content() {
        var copy = new TreeMap<String, byte[]>();
        content.forEach((k, v) -> copy.put(k, v.clone()));
        return Collections.unmodifiableMap(copy);
    }

    static void requireOrigin(Origin origin) {
        if (Objects.requireNonNull(origin).kind() != Origin.Kind.INDEPENDENT_AUTHORED)
            throw new IllegalArgumentException("Derived Skill origin has no supported current authority bridge");
    }

    private static String relative(Path root, Path p) {
        return root.relativize(p).toString().replace(p.getFileSystem().getSeparator(), "/");
    }

    private static String path(String p) {
        SkillMaterialValues.text(p, "path", 256);
        if (p.getBytes(StandardCharsets.UTF_8).length > 256 || p.startsWith("/") || p.contains("\\") || p.contains(":"))
            throw new IllegalArgumentException("Skill path");
        for (String part : p.split("/", -1)) if (part.isEmpty() || part.equals(".") || part.equals(".."))
            throw new IllegalArgumentException("Skill path");
        return p;
    }

    private static void length(MessageDigest md, long n) {
        md.update(ByteBuffer.allocate(Long.BYTES).putLong(n).array());
    }

    private static byte[] bytes(File f, Map<String, byte[]> blocks) {
        var out = new ByteArrayOutputStream(Math.toIntExact(f.byteLength()));
        for (var chunk : f.chunks()) out.writeBytes(blocks.get(chunk.digest()));
        return out.toByteArray();
    }

    @Override
    public String toString() {
        return "SkillSnapshot[packages=" + revisions.size() + ", chunks=" + content.size() + "]";
    }
}
