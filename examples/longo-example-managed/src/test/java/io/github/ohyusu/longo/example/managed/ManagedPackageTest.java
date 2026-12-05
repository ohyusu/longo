package io.github.ohyusu.longo.example.managed;

import java.util.stream.Collectors;
import static org.junit.jupiter.api.Assertions.*;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ManagedPackageTest {
    @TempDir
    Path temporary;

    @Test
    void completeResourceAndEmptyJarsRetainActualOrderAndBytes() throws Exception {
        Path resources =
                jar("resources.jar", Map.of("assets/a.txt", "original", "META-INF/test-notes.txt", "legal metadata"));
        Path empty = jar("empty.jar", Map.of());
        var actual = OrderedRuntimeArtifacts.inspect(List.of(resources, empty));
        assertEquals(2, actual.classpath().size());
        assertEquals("sha256:" + EvidenceDigests.sha256(Files.readAllBytes(resources)),
                actual.classpath().get(0).content().digest());
        assertEquals("sha256:" + EvidenceDigests.sha256(Files.readAllBytes(empty)),
                actual.classpath().get(1).content().digest());
        Map<String, byte[]> exported = actual.closure();
        String first = actual.classpath().get(0).content().digest();
        exported.get(first)[0] ^= 1;
        assertArrayEquals(Files.readAllBytes(resources), actual.closure().get(first));
        assertThrows(IllegalArgumentException.class, () -> actual.artifact(ManagedPackageTest.class));
    }

    @Test
    void repeatedBinaryAndRepeatedCoordinateAreRejected() throws Exception {
        Path first = jar("a.jar", Map.of("a.txt", "a"));
        Path same = temporary.resolve("copy.jar");
        Files.copy(first, same);
        assertThrows(IOException.class, () -> OrderedRuntimeArtifacts.inspect(List.of(first, same)));
        Path v1 = jar("library-1.jar",
                Map.of("META-INF/maven/g/library/pom.properties", "groupId=g\nartifactId=library\nversion=1\n"));
        Path v2 = jar("library-2.jar",
                Map.of("META-INF/maven/g/library/pom.properties", "groupId=g\nartifactId=library\nversion=2\n"));
        assertThrows(IOException.class, () -> OrderedRuntimeArtifacts.inspect(List.of(v1, v2)));
        Path prefixed = jar("g.library-3.jar",
                Map.of("META-INF/maven/g/library/pom.properties", "groupId=g\nartifactId=library\nversion=3\n"));
        assertThrows(IOException.class, () -> OrderedRuntimeArtifacts.inspect(List.of(v1, prefixed)));
    }

    @Test
    void implicitClasspathAndActualProjectConformanceClassAreRejected() throws Exception {
        Path implicit =
                jar("implicit.jar",
                        Map.of("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\nClass-Path: external.jar\n\n"));
        assertThrows(IOException.class, () -> OrderedRuntimeArtifacts.inspect(List.of(implicit)));
        Path hidden = jar("ordinary.jar",
                Map.of("io/github/ohyusu/longo/durable/conformance/Hidden.class", "not production"));
        assertThrows(IOException.class, () -> OrderedRuntimeArtifacts.inspect(List.of(hidden)));
        Path mcp =
                jar("mcp.jar", Map.of("io/github/ohyusu/longo/mcp/conformance/Hidden.class", "not production"));
        assertThrows(IOException.class, () -> OrderedRuntimeArtifacts.inspect(List.of(mcp)));
        Path named = jar("longo-durable-conformance-1.jar", Map.of("data.txt", "data"));
        assertThrows(IOException.class, () -> OrderedRuntimeArtifacts.inspect(List.of(named)));
        Path prefixed =
                jar("io.github.ohyusu.longo.longo-durable-conformance-1.jar", Map.of("data.txt", "data"));
        assertThrows(IOException.class, () -> OrderedRuntimeArtifacts.inspect(List.of(prefixed)));
    }

    @Test
    void missingCentralDirectoryAndInflatedMetadataAreRejected() throws Exception {
        Path archive = jar("truncated.jar", Map.of("a.txt", "a"));
        byte[] bytes = Files.readAllBytes(archive);
        Files.write(archive, Arrays.copyOf(bytes, bytes.length - 22));
        assertThrows(IOException.class, () -> OrderedRuntimeArtifacts.inspect(List.of(archive)));
        Path metadata = jar("oversized.jar", Map.of("META-INF/maven/g/a/pom.properties", "x".repeat(16_385)));
        assertThrows(IOException.class, () -> OrderedRuntimeArtifacts.inspect(List.of(metadata)));
    }

    @Test
    void packageIsStableExactListAndCannotOverwriteExistingList() throws Exception {
        Path runtime = Files.createDirectory(temporary.resolve("runtime"));
        Path lib = Files.createDirectory(runtime.resolve("lib"));
        Files.move(jar("z.jar", Map.of("z", "z")), lib.resolve("z.jar"));
        Files.move(jar("a.jar", Map.of("a", "a")), lib.resolve("a.jar"));
        ManagedPackageCli.prepare(runtime);
        byte[] original = "lib/a.jar\nlib/z.jar\n".getBytes(StandardCharsets.UTF_8);
        assertArrayEquals(original, Files.readAllBytes(runtime.resolve("classpath.list")));
        assertThrows(FileAlreadyExistsException.class, () -> ManagedPackageCli.prepare(runtime));
        assertArrayEquals(original, Files.readAllBytes(runtime.resolve("classpath.list")));
        try (var entries = Files.list(runtime)) {
            assertEquals(Set.of("lib", "classpath.list"),
                    entries
                        .map(p -> p.getFileName().toString())
                        .collect(Collectors.toSet()));
        }
    }

    @Test
    void directoryOrUnexpectedFileNeverProducesPartialClasspathList() throws Exception {
        Path runtime = Files.createDirectory(temporary.resolve("invalid"));
        Path lib = Files.createDirectory(runtime.resolve("lib"));
        Files.createDirectory(lib.resolve("classes.jar"));
        assertThrows(IOException.class, () -> ManagedPackageCli.prepare(runtime));
        assertFalse(Files.exists(runtime.resolve("classpath.list")));
        Files.delete(lib.resolve("classes.jar"));
        Files.writeString(lib.resolve("secret.txt"), "not a runtime JAR");
        assertThrows(IOException.class, () -> ManagedPackageCli.prepare(runtime));
        assertFalse(Files.exists(runtime.resolve("classpath.list")));
    }

    private Path jar(String name, Map<String, String> entries) throws IOException {
        Path destination = temporary.resolve(name);
        try (var output = new ZipOutputStream(Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW))) {
            for (var entry : new TreeMap<>(entries).entrySet()) {
                var file = new ZipEntry(entry.getKey());
                file.setTime(0);
                output.putNextEntry(file);
                output.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                output.closeEntry();
            }
        }
        return destination;
    }
}
