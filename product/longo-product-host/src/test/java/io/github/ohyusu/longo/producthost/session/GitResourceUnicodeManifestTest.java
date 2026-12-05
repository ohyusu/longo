package io.github.ohyusu.longo.producthost.session;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

/** Actual production inspection, using archives with text resources and no fixture classes. */
class GitResourceUnicodeManifestTest {
    @TempDir Path temporary;

    @Test
    void rejectsUnicodeWhitespaceThatCanNameAnImplicitArchive() throws Exception {
        String shared = System.getProperty("cfa.manifest.fixtureRoot");
        Path root = shared == null ? temporary : Path.of(shared).resolve("worker");
        Files.createDirectories(root);
        root = root.toRealPath();
        // Bounded digest input only; these files are not an executable or qualified JDK.
        Path jdk = root.resolve("bounded-jdk-input");
        Files.createDirectories(jdk.resolve("bin"));
        Files.createDirectories(jdk.resolve("lib"));
        Files.writeString(jdk.resolve("release"), "bounded-release\n");
        Files.writeString(jdk.resolve("bin/java"), "bounded-java\n");
        Files.writeString(jdk.resolve("lib/modules"), "bounded-modules\n");
        var normal = new LinkedHashMap<String,String>();
        for (String label : List.of("absent", "empty")) {
            Path entry = root.resolve(label + ".jar");
            String value = label.equals("absent") ? null : "";
            writeArchive(entry, value, "normal-control\n");
            assertEquals(value, manifestValue(entry));
            Observation actual = observe(jdk, entry);
            assertTrue(actual.accepted(), "normal fixture must be accepted: " + actual.rejection());
            normal.put(label, actual.identity());
        }
        Path asciiEntry = root.resolve("ascii-blank.jar");
        writeArchive(asciiEntry, " ", "ascii-space-control\n");
        assertEquals(" ", manifestValue(asciiEntry));
        Observation ascii = observe(jdk, asciiEntry);
        Path entry = root.resolve("entry.jar");
        Path dependency = root.resolve("\u2003");
        writeArchive(entry, "\u2003", "entry-control\n");
        writeArchive(dependency, null, "dependency-first\n");
        String actualManifest = manifestValue(entry);
        assertEquals("\u2003", actualManifest);
        assertTrue(actualManifest.isBlank(), "the regression requires a Unicode blank dependency token");
        String entryBefore = sha(entry), dependencyBefore = sha(dependency);
        Observation before = observe(jdk, entry);
        writeArchive(dependency, null, "dependency-second\n");
        Observation after = observe(jdk, entry);
        String entryAfter = sha(entry), dependencyAfter = sha(dependency);
        assertEquals(entryBefore, entryAfter);
        assertNotEquals(dependencyBefore, dependencyAfter);
        var report = new LinkedHashMap<String,Object>();
        report.put("normal", normal);
        report.put("asciiWhitespaceManifestValue", " ");
        report.put("asciiWhitespace", ascii.asMap());
        report.put("manifestValue", actualManifest);
        report.put("stringIsBlank", actualManifest.isBlank());
        report.put("entryShaBefore", entryBefore);
        report.put("entryShaAfter", entryAfter);
        report.put("dependencyShaBefore", dependencyBefore);
        report.put("dependencyShaAfter", dependencyAfter);
        report.put("before", before.asMap());
        report.put("after", after.asMap());
        report.put("acceptedIdentityUnchanged", before.accepted() && after.accepted()
            && before.identity().equals(after.identity()));
        report.put("fixtureClassesPresentOrLoaded", false);
        String reports = System.getProperty("cfa.manifest.reportDir");
        if (reports != null) Files.write(Path.of(reports).resolve("worker.json"),
            JsonMapper.builder().build().writeValueAsBytes(report), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        assertAll(
            () -> assertFalse(ascii.accepted(), "every nonempty Class-Path value must be rejected"),
            () -> assertEquals("session.git-runtime-implicit-classpath", ascii.rejection()),
            () -> assertFalse(before.accepted(), "Unicode blank must not hide an implicit dependency"),
            () -> assertEquals("session.git-runtime-implicit-classpath", before.rejection()),
            () -> assertFalse(after.accepted(), "Unicode blank must remain rejected after dependency mutation"),
            () -> assertEquals("session.git-runtime-implicit-classpath", after.rejection()));
    }

    private static Observation observe(Path jdk, Path entry) throws Exception {
        try {
            return new Observation(true, GitResourceWorkerMain.workerBuildDigest(jdk, List.of(entry)), "");
        } catch (Exception failure) {
            return new Observation(false, "", failure.getMessage());
        }
    }

    private record Observation(boolean accepted, String identity, String rejection) {
        Map<String,Object> asMap() {
            return Map.of("accepted", accepted, "identity", identity, "rejection", rejection);
        }
    }

    private static String manifestValue(Path entry) throws Exception {
        try (JarFile jar = new JarFile(entry.toFile(), false)) {
            return jar.getManifest().getMainAttributes().getValue(Attributes.Name.CLASS_PATH);
        }
    }

    private static void writeArchive(Path file, String classpath, String content) throws Exception {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        if (classpath != null) manifest.getMainAttributes().put(Attributes.Name.CLASS_PATH, classpath);
        var bytes = new ByteArrayOutputStream();
        manifest.write(bytes);
        try (var output = Files.newOutputStream(file); var jar = new JarOutputStream(output)) {
            put(jar, "META-INF/MANIFEST.MF", bytes.toByteArray());
            put(jar, "cfa-unicode-production-probe/marker.txt", content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private static void put(JarOutputStream jar, String name, byte[] bytes) throws Exception {
        JarEntry entry = new JarEntry(name);
        entry.setTime(0);
        jar.putNextEntry(entry);
        jar.write(bytes);
        jar.closeEntry();
    }

    private static String sha(Path path) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
    }
}
