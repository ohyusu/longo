package io.github.ohyusu.longo.diagnostics;

import java.lang.management.ManagementFactory;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.util.regex.Pattern;
import io.github.ohyusu.longo.core.diagnostics.AgentDiagnostics;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.jar.JarFile;

/** Measures the already installed replay runtime; never loads or downloads code. */
final class ReplayRuntimeIdentity {
    private ReplayRuntimeIdentity() {}

    static Map<String, Object> measure() throws IOException {
        if (AgentDiagnostics.class.getClassLoader() != ClassLoader.getSystemClassLoader()
                || ReplayRuntimeIdentity.class.getClassLoader() != ClassLoader.getSystemClassLoader()) {
            throw new IOException("REPLAY_IDENTITY_UNAVAILABLE");
        }
        if (!System.getProperty("jdk.module.path", "").isBlank()
                || ManagementFactory.getRuntimeMXBean().getInputArguments().stream().anyMatch(a ->
                    a.startsWith("-javaagent") || a.startsWith("-agentlib") || a.startsWith("-agentpath")
                    || a.startsWith("--patch-module") || a.startsWith("-Xbootclasspath"))) throw unavailable();
        String raw = System.getProperty("java.class.path", "");
        String[] entries = raw.split(Pattern.quote(File.pathSeparator), -1);
        if (entries.length < 1 || entries.length > 256) throw unavailable();
        List<Path> jars = new ArrayList<>();
        Set<Path> unique = new HashSet<>();
        for (String entry : entries) {
            if (entry.isBlank() || entry.indexOf('*') >= 0) throw unavailable();
            Path path = Path.of(entry).toRealPath();
            if (!Files.isRegularFile(path) || !unique.add(path)) throw unavailable();
            try (JarFile jar = new JarFile(path.toFile(), true)) {
                if (jar.getManifest() != null && jar.getManifest().getMainAttributes().getValue("Class-Path") != null) {
                    throw unavailable();
                }
            }
            jars.add(path);
        }
        try {
            for (Class<?> owner : List.of(AgentDiagnostics.class, ReplayRuntimeIdentity.class)) {
                Path own = Path.of(owner.getProtectionDomain().getCodeSource().getLocation().toURI()).toRealPath();
                if (!unique.contains(own)) throw unavailable();
            }
        } catch (URISyntaxException | NullPointerException invalid) { throw unavailable(); }
        Path home = Path.of(System.getProperty("java.home")).toRealPath();
        Map<String, Object> first = capture(jars, home);
        if (!first.equals(capture(jars, home))) throw unavailable();
        return first;
    }

    private static Map<String, Object> capture(List<Path> jars, Path home) throws IOException {
        List<Map<String, Object>> artifacts = new ArrayList<>();
        for (Path jar : jars) artifacts.add(Map.of("digest", hashFile(jar), "length", Long.toString(Files.size(jar))));
        MessageDigest digest = sha();
        List<Path> paths;
        try (var walk = Files.walk(home)) {
            paths = walk.limit(100_001).sorted(Comparator.comparing(p -> home.relativize(p).toString())).toList();
        }
        if (paths.size() > 100_000) throw unavailable();
        long bytes = 0;
        for (Path path : paths) {
            String name = home.relativize(path).toString().replace(File.separatorChar, '/');
            field(digest, name);
            if (Files.isSymbolicLink(path)) {
                Path target = path.toRealPath();
                if (!target.startsWith(home)) throw unavailable();
                field(digest, "LINK"); field(digest, home.relativize(target).toString().replace(File.separatorChar, '/'));
            } else if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                field(digest, "DIRECTORY");
            } else if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                long size = Files.size(path);
                bytes = Math.addExact(bytes, size);
                if (bytes > 8L * 1024 * 1024 * 1024) throw unavailable();
                field(digest, "FILE"); field(digest, Long.toString(size)); field(digest, hashFile(path));
            } else throw unavailable();
        }
        return Map.of("scheme", "closed-jars-jdk-tree/1", "orderedJars", artifacts,
                "jdkTreeDigest", "sha256:" + HexFormat.of().formatHex(digest.digest()),
                "jdkFileBytes", Long.toString(bytes), "jdkEntries", Integer.toString(paths.size()));
    }

    private static void field(MessageDigest d, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        d.update(ByteBuffer.allocate(4).putInt(bytes.length).array()); d.update(bytes);
    }
    private static MessageDigest sha() { try { return MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); } }
    private static String hashFile(Path file) throws IOException {
        MessageDigest digest = sha();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[65536]; int n;
            while ((n = in.read(buffer)) >= 0) if (n > 0) digest.update(buffer, 0, n);
        }
        return "sha256:" + HexFormat.of().formatHex(digest.digest());
    }
    private static IOException unavailable() { return new IOException("REPLAY_IDENTITY_UNAVAILABLE"); }
}
