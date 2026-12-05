package io.github.ohyusu.longo.service.application.release;

import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.ArtifactReference;
import io.github.ohyusu.longo.durable.material.Blob;
import io.github.ohyusu.longo.durable.material.ImplementationDescriptor;
import io.github.ohyusu.longo.durable.material.ReleaseManifest;
import io.github.ohyusu.longo.service.application.storage.ManagedFiles;
import java.io.*;
import java.net.URISyntaxException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.jar.Attributes;
import java.util.jar.Manifest;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;

/**
 * Complete, ordered application JARs from deployment-owned files. This is a byte observation, not
 * runtime qualification or a security boundary against an attacker controlling the host filesystem.
 * @hidden
 */
public final class OrderedRuntimeArtifacts {
    private static final int MAX_JARS = 512;
    private static final int MAX_JAR_ENTRIES = 262_144;
    private static final long MAX_EXPANDED_BYTES = 1_073_741_824L;
    private final List<ArtifactReference> classpath;
    private final Map<Path, ArtifactReference> locations;
    private final Map<String, byte[]> closure;

    private OrderedRuntimeArtifacts(List<Path> paths) throws IOException {
        if (paths.isEmpty() || paths.size() > MAX_JARS) {
            throw new IOException("Classpath entry bound");
        }
        var artifacts = new ArrayList<ArtifactReference>();
        var byLocation = new LinkedHashMap<Path, ArtifactReference>();
        var byDigest = new LinkedHashMap<String, byte[]>();
        var coordinates = new HashSet<String>();
        long total = 0;
        long expanded = 0;
        for (Path path : paths) {
            Path absolute = path.toAbsolutePath().normalize();
            if (!Files.isRegularFile(absolute, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(absolute)
                    || !absolute.getFileName().toString().endsWith(".jar")) {
                throw new IOException("Runtime classpath requires complete regular JARs");
            }
            Path actual = absolute.toRealPath();
            if (byLocation.containsKey(actual)) {
                throw new IOException("Repeated classpath file");
            }
            var before = Files.readAttributes(actual, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            byte[] bytes = ManagedFiles.read(actual, PreparedRelease.MAX_CLOSURE_BYTES - total);
            total = Math.addExact(total, bytes.length);
            String digest = "sha256:" + EvidenceDigests.sha256(bytes);
            if (byDigest.putIfAbsent(digest, bytes) != null) {
                throw new IOException("Repeated classpath binary");
            }
            expanded += inspectJar(actual, bytes, coordinates, MAX_EXPANDED_BYTES - expanded);
            var after = Files.readAttributes(actual, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!after.isRegularFile() || before.size() != after.size()
                    || !before.lastModifiedTime().equals(after.lastModifiedTime())
                    || !Objects.equals(before.fileKey(), after.fileKey())) {
                throw new IOException("Runtime artifact changed while inspecting");
            }
            var artifact = new ArtifactReference(String.format(Locale.ROOT, "classpath-%04d", artifacts.size()),
                    new Blob(digest, bytes.length, "application/java-archive"));
            artifacts.add(artifact);
            byLocation.put(actual, artifact);
        }
        classpath = List.copyOf(artifacts);
        locations = Map.copyOf(byLocation);
        closure = Collections.unmodifiableMap(byDigest);
    }

    /**
     * Captures the actual JVM classpath order. Directory/test execution is deliberately unsupported.
     */
    public static OrderedRuntimeArtifacts capture() throws IOException {
        String actual = System.getProperty("java.class.path");
        if (actual == null || actual.isBlank()) {
            throw new IOException("Actual classpath unavailable");
        }
        String[] entries = actual.split(Pattern.quote(File.pathSeparator), -1);
        var paths = new ArrayList<Path>();
        for (String entry : entries) {
            if (entry.isBlank() || entry.contains("*")) {
                throw new IOException("Explicit runtime classpath required");
            }
            paths.add(Path.of(entry));
        }
        return new OrderedRuntimeArtifacts(paths);
    }

    /**
     * Packaging only. Does not publish a Release, import credentials or issue qualification.
     */
    public static OrderedRuntimeArtifacts inspect(List<Path> exactOrder) throws IOException {
        return new OrderedRuntimeArtifacts(List.copyOf(exactOrder));
    }

    public List<ArtifactReference> classpath() {
        return classpath;
    }

    public Map<String, byte[]> closure() {
        var result = new LinkedHashMap<String, byte[]>();
        closure.forEach((digest, bytes) -> result.put(digest, bytes.clone()));
        return Collections.unmodifiableMap(result);
    }

    public ArtifactReference artifact(Class<?> actualType) {
        Objects.requireNonNull(actualType);
        try {
            var source = actualType.getProtectionDomain().getCodeSource();
            if (source == null || !source.getLocation().getProtocol().equals("file")) {
                throw new IllegalArgumentException("Implementation has no captured JAR source");
            }
            Path location = Path.of(source.getLocation().toURI()).toRealPath();
            ArtifactReference artifact = locations.get(location);
            if (artifact == null) {
                throw new IllegalArgumentException("Implementation is outside captured JARs");
            }
            return artifact;
        } catch (IOException | URISyntaxException failure) {
            throw new IllegalArgumentException("Implementation source unavailable", failure);
        }
    }

    public ImplementationDescriptor implementation(Class<?> actualType, String abi) {
        return new ImplementationDescriptor(artifact(actualType).artifactId(), actualType.getName(), abi);
    }

    /**
     * Exact order and complete bytes, independent of local filenames or author's artifact ID labels.
     */
    public void requireMatches(ReleaseManifest release) {
        Objects.requireNonNull(release);
        if (!release.executionArtifacts().platform().nativeLibraries().isEmpty()
                || release.executionArtifacts().classpath().size() != classpath.size()) {
            throw new IllegalArgumentException("Release differs from the complete reference runtime classpath");
        }
        for (int index = 0; index < classpath.size(); index++) {
            if (!classpath.get(index).content().equals(release.executionArtifacts().classpath().get(index).content())) {
                throw new IllegalArgumentException("Release classpath order or complete bytes differ");
            }
        }
    }

    private static long inspectJar(Path path, byte[] bytes, Set<String> coordinates, long remaining) throws IOException {
        String filename = path.getFileName().toString();
        String lower = filename.toLowerCase(Locale.ROOT);
        for (String groupPrefix : List.of("io.github.ohyusu.longo.", "com.alibaba.compileflow.")) {
            if (lower.startsWith(groupPrefix)) {
                lower = lower.substring(groupPrefix.length());
                break;
            }
        }
        if ((lower.startsWith("longo-") || lower.startsWith("compileflow-"))
                && (lower.contains("conformance") || lower.endsWith("-tests.jar")
                || lower.endsWith("-test-fixtures.jar"))) {
            throw new IOException("Project test artifacts cannot enter the runtime");
        }
        // ZipFile validates the central directory; ZipInputStream validates every captured entry's
        // bytes and CRC. The enclosing stable-file check ties both reads to deployment-owned input.
        var central = new HashMap<String, ZipEntry>();
        try (var archive = new ZipFile(path.toFile())) {
            var enumeration = archive.entries();
            while (enumeration.hasMoreElements()) {
                ZipEntry entry = enumeration.nextElement();
                if (central.size() >= MAX_JAR_ENTRIES || central.putIfAbsent(entry.getName(), entry) != null) {
                    throw new IOException("JAR entry bound or duplicate");
                }
            }
        }
        var observed = new HashSet<String>();
        long expanded = 0;
        byte[] buffer = new byte[65_536];
        try (var archive = new ZipInputStream(new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = archive.getNextEntry()) != null) {
                String name = entry.getName();
                if (observed.size() >= MAX_JAR_ENTRIES || !observed.add(name) || !central.containsKey(name)) {
                    throw new IOException("JAR entry mismatch");
                }
                if (((name.startsWith("io/github/ohyusu/longo/") || name.startsWith("com/alibaba/compileflow/"))
                        && name.contains("/conformance/"))
                        || name.startsWith("test-classes/")) {
                    throw new IOException("Project conformance code cannot enter the runtime");
                }
                boolean manifest = name.equalsIgnoreCase("META-INF/MANIFEST.MF");
                boolean maven = name.startsWith("META-INF/maven/") && name.endsWith("/pom.properties");
                var metadata = manifest || maven ? new ByteArrayOutputStream() : null;
                int count;
                while ((count = archive.read(buffer)) != -1) {
                    expanded += count;
                    if (expanded > remaining) {
                        throw new IOException("Expanded runtime size bound");
                    }
                    if (metadata != null) {
                        if ((long) metadata.size() + count > (manifest ? 1_048_576 : 16_384)) {
                            throw new IOException("JAR metadata size bound");
                        }
                        metadata.write(buffer, 0, count);
                    }
                }
                ZipEntry original = central.get(name);
                if (entry.getSize() != original.getSize() || entry.getCrc() != original.getCrc()
                        || entry.getCompressedSize() != original.getCompressedSize()) {
                    throw new IOException("JAR entry differs from its directory");
                }
                if (manifest) {
                    var declared = new Manifest(new ByteArrayInputStream(metadata.toByteArray()));
                    String implicit = declared.getMainAttributes().getValue(Attributes.Name.CLASS_PATH);
                    if (implicit != null && !implicit.isEmpty()) {
                        throw new IOException("Implicit manifest classpaths cannot escape the exact list");
                    }
                } else if (maven) {
                    var values = new Properties();
                    values.load(new ByteArrayInputStream(metadata.toByteArray()));
                    String group = values.getProperty("groupId"), artifact = values.getProperty("artifactId"), version =
                            values.getProperty("version");
                    // Embedded metadata in a shaded dependency is not its primary coordinate.
                    if (group != null && artifact != null && version != null
                            && (filename.equals(artifact + "-" + version + ".jar")
                            || filename.equals(group + "." + artifact + "-" + version + ".jar"))
                            && !coordinates.add(group + ":" + artifact)) {
                        throw new IOException("Repeated runtime artifact coordinate");
                    }
                }
            }
        }
        if (!observed.equals(central.keySet())) {
            throw new IOException("Incomplete runtime JAR");
        }
        // Empty or resource-only JARs are legal runtime dependencies.
        return expanded;
    }

    @Override
    public String toString() {
        return "OrderedRuntimeArtifacts[redacted]";
    }
}
