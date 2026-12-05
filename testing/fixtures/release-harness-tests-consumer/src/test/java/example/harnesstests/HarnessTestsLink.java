package example.harnesstests;

import io.github.ohyusu.longo.harness.session.InMemorySessionStore;
import io.github.ohyusu.longo.harness.session.SessionStore;
import io.github.ohyusu.longo.harness.session.SessionStoreConformanceCorpus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

/** Same-version internal test-classpath compile/load probe; no corpus behavior is executed. */
public final class HarnessTestsLink extends SessionStoreConformanceCorpus {
    @Override
    protected SessionStore newStore() {
        return new InMemorySessionStore();
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || new HarnessTestsLink().newStore() == null) {
            throw new IllegalStateException("Expected frozen tests and main JAR hashes");
        }
        Path tests = origin(SessionStoreConformanceCorpus.class, args[0]);
        Path main = origin(InMemorySessionStore.class, args[1]);
        if (tests.equals(main)) {
            throw new IllegalStateException("Tests and main artifact must be distinct JARs");
        }
        System.out.println("Harness tests classifier: COMPILE_LOAD_PASS; conformance behavior not executed");
    }

    private static Path origin(Class<?> type, String expected) throws Exception {
        var source = type.getProtectionDomain().getCodeSource();
        if (source == null) {
            throw new IllegalStateException("Missing JAR CodeSource");
        }
        Path file = Path.of(source.getLocation().toURI()).toRealPath();
        if (!Files.isRegularFile(file) || !file.getFileName().toString().endsWith(".jar")) {
            throw new IllegalStateException("Reactor class directories are not admitted");
        }
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var input = Files.newInputStream(file)) {
            byte[] buffer = new byte[8192];
            for (int n; (n = input.read(buffer)) != -1;) {
                digest.update(buffer, 0, n);
            }
        }
        String actual = HexFormat.of().formatHex(digest.digest());
        if (!actual.equals(expected)) {
            throw new IllegalStateException("Loaded JAR differs from staged candidate");
        }
        System.out.println(type.getName() + " " + actual + " " + file.toUri().toASCIIString());
        return file;
    }
}
