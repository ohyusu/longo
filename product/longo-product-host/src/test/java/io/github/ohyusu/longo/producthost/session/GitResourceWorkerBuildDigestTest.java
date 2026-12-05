package io.github.ohyusu.longo.producthost.session;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.jar.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

/**
 * Calls the real production digest method with bounded input files.
 * The input named jdk is synthetic data, not an executable JDK. No linked class, worker main,
 * Git command, Host, or process launcher is invoked. Optional properties bind the two isolated
 * runs to the same owned absolute fixture paths and retain observations before assertions.
 */
class GitResourceWorkerBuildDigestTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    @TempDir Path temporary;

    @Test
    void ordinaryDirectoryAndArchiveKeepDeterministicContentDigests() throws Exception {
        Path fixture = fixture("normal");
        Path jdk = jdk(fixture);
        Path classes = directory(fixture.resolve("classes"));
        Path z = classes.resolve("Z.class"), a = classes.resolve("A.class");
        put(z, "bounded-z"); put(a, "bounded-a");
        String directoryOriginal = digest(jdk, classes);
        put(a, "changed-a");
        String directoryChanged = digest(jdk, classes);
        Files.delete(a); Files.delete(z);
        put(a, "bounded-a"); put(z, "bounded-z");
        String directoryRestored = digest(jdk, classes);
        Path archive = fixture.resolve("ordinary.runtime");
        jar(archive, null, "bounded-resource");
        String archiveOriginal = digest(jdk, archive);
        jar(archive, null, "changed-resource");
        String archiveChanged = digest(jdk, archive);
        jar(archive, null, "bounded-resource");
        String archiveRestored = digest(jdk, archive);
        report("normal", Map.of("directoryOriginal", directoryOriginal, "directoryChanged", directoryChanged,
                "directoryRestored", directoryRestored, "archiveOriginal", archiveOriginal,
                "archiveChanged", archiveChanged, "archiveRestored", archiveRestored));
        assertAll(
                () -> assertNotEquals(directoryOriginal, directoryChanged),
                () -> assertEquals(directoryOriginal, directoryRestored, "creation order is not digest order"),
                () -> assertNotEquals(archiveOriginal, archiveChanged),
                () -> assertEquals(archiveOriginal, archiveRestored));
    }

    @Test
    void classFileSymlinkCannotHideMutableExternalBytes() throws Exception {
        Path fixture = fixture("file-link");
        Path jdk = jdk(fixture), classes = directory(fixture.resolve("classes"));
        Path external = fixture.resolve("external.class");
        put(external, "bounded-class-fixture-one");
        link(classes.resolve("WorkerDependency.class"), external);
        Seen before = observe(jdk, classes);
        put(external, "bounded-class-fixture-two");
        Seen after = observe(jdk, classes);
        put(external, "bounded-class-fixture-one");
        report("file-link", Map.of("before", before.facts(), "after", after.facts(),
                "acceptedDigestUnchanged", before.sameAcceptedDigest(after), "linkedClassLoaded", false));
        reject(before, "session.git-runtime-artifact-invalid");
        reject(after, "session.git-runtime-artifact-invalid");
    }

    @Test
    void directorySymlinkCannotHideMutableExternalBytes() throws Exception {
        Path fixture = fixture("directory-link");
        Path jdk = jdk(fixture), classes = directory(fixture.resolve("classes"));
        Path external = directory(fixture.resolve("external-package"));
        Path payload = external.resolve("WorkerDependency.class");
        put(payload, "bounded-package-fixture-one");
        link(classes.resolve("linkedpackage"), external);
        Seen before = observe(jdk, classes);
        put(payload, "bounded-package-fixture-two");
        Seen after = observe(jdk, classes);
        put(payload, "bounded-package-fixture-one");
        report("directory-link", Map.of("before", before.facts(), "after", after.facts(),
                "acceptedDigestUnchanged", before.sameAcceptedDigest(after), "linkedClassLoaded", false));
        reject(before, "session.git-runtime-artifact-invalid");
        reject(after, "session.git-runtime-artifact-invalid");
    }

    @Test
    void manifestClassPathCannotHideMutableImplicitArchives() throws Exception {
        Path fixture = fixture("manifest-classpath"), jdk = jdk(fixture);
        var observations = new ArrayList<Map<String,Object>>();
        var assertions = new ArrayList<org.junit.jupiter.api.function.Executable>();
        for (String filename : List.of("entry.jar", "entry.runtime")) {
            Path owner = directory(fixture.resolve(filename.replace('.', '-')));
            Path dependency = owner.resolve("dependency.jar"), entry = owner.resolve(filename);
            jar(dependency, null, "bounded-dependency-one");
            jar(entry, "dependency.jar", "bounded-entry");
            byte[] originalEntry = Files.readAllBytes(entry);
            Seen before = observe(jdk, entry);
            jar(dependency, null, "bounded-dependency-two");
            Seen after = observe(jdk, entry);
            boolean entryUnchanged = Arrays.equals(originalEntry, Files.readAllBytes(entry));
            jar(dependency, null, "bounded-dependency-one");
            observations.add(Map.of("filename", filename, "before", before.facts(), "after", after.facts(),
                    "explicitEntryUnchanged", entryUnchanged,
                    "acceptedDigestUnchanged", before.sameAcceptedDigest(after), "archiveClassesLoaded", false));
            assertions.add(() -> assertTrue(entryUnchanged));
            assertions.add(() -> reject(before, "session.git-runtime-implicit-classpath"));
            assertions.add(() -> reject(after, "session.git-runtime-implicit-classpath"));
        }
        report("manifest-classpath", Map.of("cases", observations));
        assertAll(assertions);
    }

    @Test
    void classpathDirectoryAndItsNestedArchiveHaveDifferentRuntimeIdentity() throws Exception {
        Path fixture = fixture("entry-boundary"), jdk = jdk(fixture);
        Path directory = directory(fixture.resolve("classpath"));
        Path archive = directory.resolve("nested.jar");
        jar(archive, null, "archive-only-resource");
        String directoryDigest = digest(jdk, directory);
        String archiveDigest = digest(jdk, archive);
        try (var directoryLoader = new java.net.URLClassLoader(new java.net.URL[] {directory.toUri().toURL()}, null);
             var archiveLoader = new java.net.URLClassLoader(new java.net.URL[] {archive.toUri().toURL()}, null)) {
            assertNull(directoryLoader.getResource("fixture.txt"), "A classpath directory does not expand nested archives");
            try (var resource = archiveLoader.getResourceAsStream("fixture.txt")) {
                assertNotNull(resource);
                assertEquals("archive-only-resource", new String(resource.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        report("entry-boundary", Map.of("directoryDigest", directoryDigest, "archiveDigest", archiveDigest));
        assertNotEquals(directoryDigest, archiveDigest, "The exact classpath entries determine resource visibility");
    }

    @Test
    void binaryResourceBoundariesCannotAliasDifferentFileContents() throws Exception {
        Path fixture = fixture("content-boundary"), jdk = jdk(fixture);
        Path directory = directory(fixture.resolve("classpath"));
        Path first = directory.resolve("a.bin"), second = directory.resolve("b.bin");
        String boundary = "\0" + second + "\0";
        put(first, "left" + boundary + "middle");
        put(second, "right");
        String original = digest(jdk, directory);
        put(first, "left");
        put(second, "middle" + boundary + "right");
        String changed = digest(jdk, directory);
        report("content-boundary", Map.of("original", original, "changed", changed));
        assertNotEquals(original, changed, "Each exact file payload must retain its own digest boundary");
    }

    private record Seen(boolean accepted, String digest, String code) {
        Map<String,Object> facts() { return Map.of("accepted", accepted, "digest", digest, "code", code); }
        boolean sameAcceptedDigest(Seen other) { return accepted && other.accepted && digest.equals(other.digest); }
    }

    private static String digest(Path jdk, Path artifact) throws IOException {
        return GitResourceWorkerMain.workerBuildDigest(jdk, List.of(artifact));
    }

    private static Seen observe(Path jdk, Path artifact) throws IOException {
        try { return new Seen(true, digest(jdk, artifact), ""); }
        catch (IOException failure) { return new Seen(false, "", Objects.toString(failure.getMessage(), "")); }
    }

    private static void reject(Seen observed, String code) {
        assertFalse(observed.accepted, "untracked input must not be silently accepted");
        assertEquals(code, observed.code);
    }

    private Path fixture(String name) throws IOException {
        String shared = System.getProperty("cfa.git.digest.fixtureRoot");
        Path base = shared == null ? temporary.toRealPath() : Path.of(shared).toRealPath();
        return directory(base.resolve(name));
    }

    private static Path directory(Path path) throws IOException {
        Files.createDirectories(path);
        assertEquals(path, path.toRealPath());
        assertTrue(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS));
        return path;
    }

    private static Path jdk(Path fixture) throws IOException {
        Path jdk = directory(fixture.resolve("jdk"));
        put(jdk.resolve("release"), "bounded-jdk-input-release");
        put(jdk.resolve("bin/java"), "bounded-jdk-input-not-an-executable");
        put(jdk.resolve("lib/modules"), "bounded-jdk-input-modules");
        return jdk;
    }

    private static void put(Path path, String content) throws IOException {
        directory(path.getParent());
        Files.writeString(path, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
    }

    private static void link(Path link, Path target) throws IOException {
        if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
            assertTrue(Files.isSymbolicLink(link));
            assertEquals(target, Files.readSymbolicLink(link));
        } else Files.createSymbolicLink(link, target);
    }

    private static void jar(Path path, String classPath, String payload) throws IOException {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        if (classPath != null) manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, classPath);
        var metadata = new ByteArrayOutputStream(); manifest.write(metadata);
        try (var archive = new JarOutputStream(Files.newOutputStream(path, StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))) {
            entry(archive, "META-INF/MANIFEST.MF", metadata.toByteArray());
            entry(archive, "fixture.txt", payload.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static void entry(JarOutputStream archive, String name, byte[] bytes) throws IOException {
        JarEntry entry = new JarEntry(name); entry.setTime(0);
        archive.putNextEntry(entry); archive.write(bytes); archive.closeEntry();
    }

    private static void report(String name, Map<String,Object> values) throws IOException {
        String output = System.getProperty("cfa.git.digest.reportDir");
        if (output != null) Files.write(Path.of(output).resolve(name + ".json"), JSON.writeValueAsBytes(values),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
    }
}
