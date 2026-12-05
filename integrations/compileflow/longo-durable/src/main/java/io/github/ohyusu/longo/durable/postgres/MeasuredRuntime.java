package io.github.ohyusu.longo.durable.postgres;

import java.nio.file.attribute.FileTime;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.material.*;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import static java.nio.file.StandardOpenOption.*;

/**
 * Captures complete bytes of the running java.home tree as a normalized retained ZIP plus actual environment.
 * Links inside java.home are represented by their resolved content and a manifest; escapes and cycles fail.
 * This measures a trusted running process, not a vendor signature, loaded-class proof or OS attestation.
 * @hidden
 */
public final class MeasuredRuntime {
    private static final String TREE_MANIFEST = "META-INF/compileflow-runtime-tree.json";
    private static final long MAX_BYTES = 16L * 1024 * 1024 * 1024;
    private static final int MAX_ENTRIES = 100_000;
    private final RuntimeDescriptor descriptor;
    private final byte[] environment;
    private MeasuredRuntime(RuntimeDescriptor descriptor, byte[] environment) {
        this.descriptor = descriptor; this.environment = environment.clone();
    }
    /**
     * Returns the measured runtime identity captured with its retained distribution.
     * @return the immutable runtime descriptor
     */
    public RuntimeDescriptor descriptor() { return descriptor; }
    /**
     * Returns the exact environment document used by the captured descriptor.
     * @return an isolated copy of the canonical environment bytes
     */
    public byte[] environmentBytes() { return environment.clone(); }
    /**
     * Pairs a declared immutable native artifact with the actual local file to measure.
     * @param artifact published digest and exact length of the native library
     * @param actualFile local library file whose original bytes must match the artifact
     */
    public record NativeLibrary(ArtifactReference artifact, Path actualFile) {
        /**
         * Requires both the artifact declaration and its actual file.
         * @param artifact published digest and exact length of the native library
         * @param actualFile local library file whose original bytes must match the artifact
         */
        public NativeLibrary { Objects.requireNonNull(artifact); Objects.requireNonNull(actualFile); }
    }
    /**
     * Measures the current JVM distribution, environment, and declared native libraries.
     * Verified content is retained before the resulting descriptor is returned.
     * @param contentDirectory trusted retention directory outside the measured java.home tree
     * @param environmentSchemaId schema identity recorded in the environment document
     * @param environmentCodecId codec identity used by the environment SchemaContent
     * @param libraries native artifacts and files whose digests and lengths must match
     * @return the captured runtime descriptor and original environment bytes
     * @throws IllegalStateException if measurement or durable retention fails
     */
    public static MeasuredRuntime capture(Path contentDirectory, String environmentSchemaId,
            String environmentCodecId, List<NativeLibrary> libraries) {
        try {
            Path content = FileContentSupport.directory(contentDirectory);
            Path home = Path.of(System.getProperty("java.home")).toRealPath();
            if (content.startsWith(home)) throw new IOException("Runtime output must be outside java.home");
            List<NativeLibrary> actualLibraries = List.copyOf(libraries);
            if (actualLibraries.size() > 64) throw new IOException("Too many native libraries");
            for (NativeLibrary library : actualLibraries) {
                ArtifactReference expected = library.artifact();
                Path actual = library.actualFile().toRealPath();
                persistFile(content, actual, expected.content().digest(), expected.content().byteLength());
            }
            Distribution distribution = captureDistribution(home, content);
            Runtime.Version version = Runtime.version();
            byte[] environment = InternalMaterialCodec.encode(Map.of(
                    "schema", environmentSchemaId, "javaHome", home.toString(), "javaVendor", System.getProperty("java.vendor"),
                    "javaRuntimeVersion", System.getProperty("java.runtime.version"), "osName", System.getProperty("os.name"),
                    "osVersion", System.getProperty("os.version"), "osArch", System.getProperty("os.arch"),
                    "distributionFormat", "NORMALIZED_COMPLETE_JAVA_HOME_ZIP_V1"), 16384).bytes();
            String environmentRef = FileContentSupport.digest(environment);
            SchemaContent environmentContent = new SchemaContent(environmentSchemaId, 1, environmentCodecId,
                    new Blob(environmentRef, environment.length, "application/json"));
            RuntimeDescriptor descriptor = new RuntimeDescriptor(version.feature(), System.getProperty("java.vendor"),
                    version.toString(), System.getProperty("java.runtime.version"), distribution.digest(),
                    osFamily(), architecture(), actualLibraries.stream().map(NativeLibrary::artifact).toList(), environmentContent);
            FileContentSupport.persist(content, environmentRef.substring(7), environment);
            FileContentSupport.persist(content, descriptor.digest().substring(7), descriptor.bytes());
            return new MeasuredRuntime(descriptor, environment);
        } catch (IOException failure) { throw new IllegalStateException("Actual runtime measurement failed", failure); }
    }
    record Distribution(String digest, long byteLength) {}
    private record Entry(Path real, boolean directory, String link, long size, Object key,
            FileTime modified, boolean executable) {}

    // A cold capture needs one exact archive plus room for small retained descriptor/environment files.
    private static final long RETENTION_RESERVE_BYTES = 64L * 1024 * 1024;

    static Distribution captureDistribution(Path home, Path contentDirectory) throws IOException {
        Path root = home.toRealPath(), content = FileContentSupport.directory(contentDirectory);
        if (!Files.isDirectory(root) || content.startsWith(root)) throw new IOException("Invalid runtime tree");
        return retainDistribution(measureDistribution(root), content);
    }

    /** Internal two-stage measurement; it carries the original tree anchor, never a cached authority. */
    static final class Measurement {
        private final Path root;
        private final SortedMap<String, Entry> before;
        private final Distribution distribution;
        private final Map<String, String> hashes;
        private Measurement(Path root, SortedMap<String, Entry> before, Distribution distribution,
                Map<String, String> hashes) {
            this.root = root; this.before = before; this.distribution = distribution;
            this.hashes = Map.copyOf(hashes);
        }
        Distribution distribution() { return distribution; }
    }

    static Measurement measureDistribution(Path home) throws IOException {
        Path root = home.toRealPath();
        if (!Files.isDirectory(root)) throw new IOException("Invalid runtime tree");
        SortedMap<String, Entry> before = entries(root);
        if (before.containsKey(TREE_MANIFEST)) throw new IOException("Runtime tree contains reserved manifest");
        Map<String, String> hashes = new TreeMap<>();
        Distribution distribution = encodeDistribution(root, before, OutputStream.nullOutputStream(), hashes);
        return new Measurement(root, before, distribution, hashes);
    }

    static Distribution retainDistribution(Measurement measurement, Path contentDirectory) throws IOException {
        Path content = FileContentSupport.directory(contentDirectory);
        if (content.startsWith(measurement.root)) throw new IOException("Invalid runtime tree");
        if (!measurement.before.equals(entries(measurement.root))) throw new IOException("Runtime tree changed before retention");
        Distribution expected = measurement.distribution;
        Path destination = FileContentSupport.file(content, expected.digest());
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            if (!expected.digest().equals(hashFile(destination, expected.byteLength())))
                throw new IOException("Retained distribution differs");
            verifySource(measurement.root, measurement.before, measurement.hashes);
        } else {
            long required = Math.addExact(expected.byteLength(), RETENTION_RESERVE_BYTES);
            if (Files.getFileStore(content).getUsableSpace() < required)
                throw new IOException("Insufficient space for measured runtime archive and retention reserve");
            Path archive = Files.createTempFile(content, ".runtime-image-", ".zip");
            try {
                Distribution retained;
                try (OutputStream output = Files.newOutputStream(archive, WRITE, TRUNCATE_EXISTING)) {
                    retained = encodeDistribution(measurement.root, measurement.before, output, new TreeMap<>());
                }
                if (!expected.equals(retained)) throw new IOException("Runtime archive changed between measurement and retention");
                try (FileChannel channel = FileChannel.open(archive, WRITE)) { channel.force(true); }
                if (!expected.digest().equals(hashFile(archive, expected.byteLength())))
                    throw new IOException("Retained distribution differs");
                if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
                    if (!expected.digest().equals(hashFile(destination, expected.byteLength())))
                        throw new IOException("Retained distribution differs");
                } else {
                    Files.move(archive, destination, StandardCopyOption.ATOMIC_MOVE);
                }
            } finally { Files.deleteIfExists(archive); }
        }
        try (FileChannel channel = FileChannel.open(content, READ)) { channel.force(true); }
        return expected;
    }

    private static Distribution encodeDistribution(Path root, SortedMap<String, Entry> before, OutputStream output,
            Map<String, String> hashes) throws IOException {
        if (!before.equals(entries(root))) throw new IOException("Runtime tree changed before measurement");
        List<Map<String, Object>> manifest = new ArrayList<>();
        long total = 0;
        DigestOutput encoded = new DigestOutput(output);
        try (ZipOutputStream zip = new ZipOutputStream(encoded)) {
            for (var value : before.entrySet()) {
                String name = value.getKey(); Entry entry = value.getValue();
                Map<String, Object> fact = new LinkedHashMap<>();
                fact.put("path", name); fact.put("kind", entry.directory ? "DIRECTORY" : "FILE");
                fact.put("resolvedPath", root.relativize(entry.real).toString().replace('\\', '/'));
                fact.put("linkTarget", entry.link); fact.put("executable", entry.executable);
                ZipEntry item = new ZipEntry(entry.directory ? name + "/" : name); item.setTime(0); zip.putNextEntry(item);
                if (!entry.directory) {
                    MessageDigest hash = FileRetainedContent.sha(); long length = 0; byte[] buffer = new byte[65536]; int count;
                    try (InputStream input = Files.newInputStream(entry.real, READ, LinkOption.NOFOLLOW_LINKS)) {
                        while ((count = input.read(buffer)) != -1) {
                            length = Math.addExact(length, count); total = Math.addExact(total, count);
                            if (length > entry.size || total > MAX_BYTES) throw new IOException("Runtime tree size changed or exceeds bound");
                            hash.update(buffer, 0, count); zip.write(buffer, 0, count);
                        }
                    }
                    if (length != entry.size) throw new IOException("Runtime file size changed");
                    String digest = "sha256:" + HexFormat.of().formatHex(hash.digest()); hashes.put(name, digest);
                    fact.put("digest", digest); fact.put("byteLength", Long.toString(length));
                }
                zip.closeEntry(); manifest.add(fact);
            }
            byte[] bytes = InternalMaterialCodec.encode(Map.of("schema", "cfa.runtime-tree/1", "entries", manifest),
                    FileContentSupport.MATERIAL_LIMIT).bytes();
            ZipEntry item = new ZipEntry(TREE_MANIFEST); item.setTime(0); zip.putNextEntry(item); zip.write(bytes); zip.closeEntry();
        }
        verifySource(root, before, hashes);
        return encoded.distribution();
    }

    private static void verifySource(Path root, SortedMap<String, Entry> before, Map<String, String> hashes)
            throws IOException {
        if (!before.equals(entries(root))) throw new IOException("Runtime tree changed during measurement");
        for (var value : before.entrySet()) {
            if (!value.getValue().directory && !hashes.get(value.getKey()).equals(hashFile(value.getValue().real, value.getValue().size)))
                throw new IOException("Runtime bytes changed during measurement");
        }
        if (!before.equals(entries(root))) throw new IOException("Runtime tree changed during verification");
    }

    private static final class DigestOutput extends FilterOutputStream {
        private final MessageDigest digest = FileRetainedContent.sha();
        private long length;
        private DigestOutput(OutputStream output) { super(output); }
        @Override public void write(int value) throws IOException {
            out.write(value); digest.update((byte) value); length = Math.addExact(length, 1);
        }
        @Override public void write(byte[] bytes, int offset, int count) throws IOException {
            out.write(bytes, offset, count); digest.update(bytes, offset, count); length = Math.addExact(length, count);
        }
        private Distribution distribution() {
            return new Distribution("sha256:" + HexFormat.of().formatHex(digest.digest()), length);
        }
    }
    private static SortedMap<String, Entry> entries(Path root) throws IOException {
        SortedMap<String, Entry> result = new TreeMap<>();
        visit(root, root, new HashSet<>(), result);
        return result;
    }
    private static void visit(Path root, Path path, Set<Path> parents, SortedMap<String, Entry> entries) throws IOException {
        Path real = path.toRealPath();
        if (!real.startsWith(root)) throw new IOException("Runtime link escapes java.home");
        BasicFileAttributes info = Files.readAttributes(real, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!info.isDirectory() && !info.isRegularFile()) throw new IOException("Unsupported runtime file kind");
        if (!path.equals(root)) {
            if (entries.size() == MAX_ENTRIES) throw new IOException("Runtime entry bound exceeded");
            String relative = root.relativize(path).toString().replace('\\', '/');
            String link = Files.isSymbolicLink(path) ? Files.readSymbolicLink(path).toString() : "";
            entries.put(relative, new Entry(real, info.isDirectory(), link, info.size(), info.fileKey(), info.lastModifiedTime(), Files.isExecutable(real)));
        }
        if (info.isDirectory()) {
            if (!parents.add(real)) throw new IOException("Runtime directory link cycle");
            try (var children = Files.list(path)) {
                for (Path child : children.sorted().toList()) visit(root, child, parents, entries);
            } finally { parents.remove(real); }
        }
    }
    private static String hashFile(Path path, long expectedLength) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Regular retained file required");
        MessageDigest digest = FileRetainedContent.sha(); long total = 0; byte[] buffer = new byte[65536]; int count;
        try (InputStream input = Files.newInputStream(path, READ, LinkOption.NOFOLLOW_LINKS)) {
            while ((count = input.read(buffer)) != -1) {
                total = Math.addExact(total, count);
                if (total > expectedLength) throw new IOException("Retained file length differs");
                digest.update(buffer, 0, count);
            }
        }
        if (total != expectedLength) throw new IOException("Retained file length differs");
        return "sha256:" + HexFormat.of().formatHex(digest.digest());
    }
    private static void persistFile(Path content, Path source, String digest, long length) throws IOException {
        if (length < 1 || length > MAX_BYTES || !hashFile(source, length).equals(digest)) throw new IOException("Native library bytes differ");
        Path target = FileContentSupport.file(content, digest);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            if (!hashFile(target, length).equals(digest)) throw new IOException("Retained native library differs");
        } else {
            Path temporary = Files.createTempFile(content, ".native-library-", ".tmp");
            try {
                Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING);
                if (!hashFile(temporary, length).equals(digest)) throw new IOException("Native library changed during retention");
                try (FileChannel channel = FileChannel.open(temporary, WRITE)) { channel.force(true); }
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE);
            } finally { Files.deleteIfExists(temporary); }
        }
        try (FileChannel channel = FileChannel.open(content, READ)) { channel.force(true); }
    }

    private static RuntimeDescriptor.OsFamily osFamily() {
        String name = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        if (name.contains("linux")) return RuntimeDescriptor.OsFamily.LINUX;
        if (name.contains("mac") || name.contains("darwin")) return RuntimeDescriptor.OsFamily.MACOS;
        if (name.contains("windows")) return RuntimeDescriptor.OsFamily.WINDOWS;
        throw new IllegalStateException("Unsupported actual runtime OS");
    }
    private static RuntimeDescriptor.Architecture architecture() {
        return switch (System.getProperty("os.arch").toLowerCase(Locale.ROOT)) {
            case "amd64", "x86_64" -> RuntimeDescriptor.Architecture.X86_64;
            case "aarch64", "arm64" -> RuntimeDescriptor.Architecture.AARCH64;
            default -> throw new IllegalStateException("Unsupported actual runtime architecture");
        };
    }
    @Override public String toString() { return "MeasuredRuntime[redacted]"; }
}
