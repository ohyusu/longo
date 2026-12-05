package io.github.ohyusu.longo.service.application.release;

import io.github.ohyusu.longo.durable.material.Blob;
import io.github.ohyusu.longo.durable.material.MaterialClosure;
import io.github.ohyusu.longo.durable.material.MaterialJoins;
import io.github.ohyusu.longo.durable.material.ReleaseManifest;
import io.github.ohyusu.longo.service.application.storage.ManagedFiles;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/**
 * Immutable local preparation of an exact Release and its referenced bytes. This is not publication,
 * runtime qualification or execution authorization. Actual installed handles are checked by service assembly.
 * @hidden
 */
public final class PreparedRelease {
    public static final int MAX_MANIFEST_BYTES = 262_144;
    public static final int MAX_ENTRIES = 4_096;
    public static final long MAX_CLOSURE_BYTES = 1_073_741_824L;
    private final ReleaseManifest manifest;
    private final Map<String, byte[]> closure;

    private PreparedRelease(ReleaseManifest manifest, Map<String, byte[]> closure) {
        this.manifest = Objects.requireNonNull(manifest);
        if (manifest.bytes().length > MAX_MANIFEST_BYTES) {
            throw new IllegalArgumentException("Release size bound");
        }
        MaterialJoins.release(manifest);
        var expected = referenced(manifest);
        if (!expected.keySet().equals(Objects.requireNonNull(closure).keySet())) {
            throw new IllegalArgumentException("Release closure must contain exactly its referenced content");
        }
        var retained = new TreeMap<String, byte[]>();
        long total = 0;
        for (var entry : expected.entrySet()) {
            byte[] bytes = Objects.requireNonNull(closure.get(entry.getKey())).clone();
            total = Math.addExact(total, bytes.length);
            if (total > MAX_CLOSURE_BYTES) {
                throw new IllegalArgumentException("Release closure size bound");
            }
            for (Blob blob : entry.getValue()) {
                MaterialJoins.verifyBlob(blob, bytes);
            }
            retained.put(entry.getKey(), bytes);
        }
        this.closure = Collections.unmodifiableMap(retained);
    }

    public static PreparedRelease of(ReleaseManifest manifest, Map<String, byte[]> closure) {
        return new PreparedRelease(manifest, closure);
    }

    /**
     * Reads only the existing bundle; never imports, repairs, pins or qualifies content.
     */
    public static PreparedRelease load(Path bundle) throws IOException {
        Path root = ManagedFiles.directory(bundle);
        requireNames(root, Set.of("release.json", "content"));
        ReleaseManifest manifest =
                ReleaseManifest.read(ManagedFiles.read(root.resolve("release.json"), MAX_MANIFEST_BYTES));
        var expected = referenced(manifest);
        Path content = ManagedFiles.directory(root.resolve("content"));
        Set<String> names = new HashSet<>();
        expected
            .keySet()
            .forEach(ref -> names.add(ref.substring(7)));
        requireNames(content, names);
        var retained = new LinkedHashMap<String, byte[]>();
        long total = 0;
        for (var entry : expected.entrySet()) {
            long length = entry.getValue().get(0).byteLength();
            total = Math.addExact(total, length);
            if (length < 0 || total > MAX_CLOSURE_BYTES) {
                throw new IOException("Release closure size bound");
            }
            retained.put(entry.getKey(), ManagedFiles.read(content.resolve(entry.getKey().substring(7)), length));
        }
        return of(manifest, retained);
    }

    /**
     * Writes a new directory only. release.json is the final completion marker; partial failure never overwrites an
     * existing bundle and is left for inspection. All source bytes were validated before any destination mutation.
     */
    public void write(Path newBundleDirectory) throws IOException {
        Path destination = newBundleDirectory.toAbsolutePath().normalize();
        Path parent = ManagedFiles.directory(Objects.requireNonNull(destination.getParent()));
        destination = parent.resolve(destination.getFileName());
        Files.createDirectory(destination);
        Path content = Files.createDirectory(destination.resolve("content"));
        for (var entry : closure.entrySet()) {
            ManagedFiles.writeNew(content.resolve(entry.getKey().substring(7)), entry.getValue());
        }
        ManagedFiles.forceDirectory(content);
        ManagedFiles.writeNew(destination.resolve("release.json"), manifest.bytes());
        ManagedFiles.forceDirectory(destination);
        ManagedFiles.forceDirectory(parent);
    }

    public ReleaseManifest manifest() {
        return manifest;
    }

    /**
     * Original definition bytes; the application selected by the caller decodes its own fixed schema.
     */
    public byte[] definitionBytes() {
        return closure.get(manifest.definition().content().digest()).clone();
    }

    /** Returns a private copy of one referenced material. */
    public byte[] contentBytes(String digest) {
        byte[] bytes = closure.get(digest);
        if (bytes == null) {
            throw new IllegalArgumentException("Unknown release content");
        }
        return bytes.clone();
    }

    public Map<String, byte[]> closure() {
        var copy = new TreeMap<String, byte[]>();
        closure.forEach((key, bytes) -> copy.put(key, bytes.clone()));
        return Collections.unmodifiableMap(copy);
    }

    private static Map<String, List<Blob>> referenced(ReleaseManifest manifest) {
        var result = new TreeMap<String, List<Blob>>();
        for (Blob blob : MaterialClosure.blobs(manifest)) {
            var declarations = result.computeIfAbsent(blob.digest(), ignored -> new ArrayList<>());
            if (!declarations.isEmpty() && declarations.get(0).byteLength() != blob.byteLength()) {
                throw new IllegalArgumentException("Conflicting lengths for the same content digest");
            }
            declarations.add(blob);
            if (result.size() > MAX_ENTRIES) {
                throw new IllegalArgumentException("Release closure entry bound");
            }
        }
        return result;
    }

    private static void requireNames(Path directory, Set<String> expected) throws IOException {
        var names = new HashSet<String>();
        try (var files = Files.newDirectoryStream(directory)) {
            for (Path file : files) {
                if (names.size() >= MAX_ENTRIES || !names.add(file.getFileName().toString())) {
                    throw new IOException("Unexpected bundle entries");
                }
            }
        }
        if (!names.equals(expected)) {
            throw new IOException("Bundle entries do not match the original closure");
        }
    }

    @Override
    public String toString() {
        return "PreparedRelease[redacted]";
    }
}
