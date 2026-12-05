package io.github.ohyusu.longo.durable.evidence;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Oversized caller-owned content must be rejected without another input-sized allocation or JDBC I/O. */
class PostgresEvidenceWriteBudgetTest {
    @Test
    void evidenceBlockIsRejectedBeforeCopyingOrBorrowingAConnection() throws Exception {
        rejectBeforeCopy("evidence", "IllegalArgumentException");
    }

    @Test
    void materialIsRejectedBeforeCopyingOrUsingTheCallerConnection() throws Exception {
        rejectBeforeCopy("material", "IllegalStateException");
    }

    private static void rejectBeforeCopy(String writer, String expected) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Process child = new ProcessBuilder(java, "-Xint", "-Xms16m", "-Xmx48m", "-XX:+UseG1GC",
                "-cp", classpath, OversizedWrite.class.getName(), writer).redirectErrorStream(true).start();
        try {
            assertTrue(child.waitFor(30, TimeUnit.SECONDS), "Bounded evidence write probe did not finish");
            String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(output.contains("INPUT_READY:33554432"), output);
            assertEquals(0, child.exitValue(), output);
            assertTrue(output.contains("REJECTED:" + expected), output);
        } finally {
            if (child.isAlive()) child.destroyForcibly();
            child.getInputStream().close();
        }
    }

    public static final class OversizedWrite {
        private static byte[] input;

        public static void main(String[] args) throws Exception {
            // The original array fits; a second 32 MiB copy does not.
            input = new byte[32 * 1024 * 1024];
            String digest = EvidenceDigests.sha256(input);
            System.out.println("INPUT_READY:" + input.length);
            System.out.flush();
            try {
                switch (args[0]) {
                    case "evidence" -> new PostgresDurableEvidenceStore(noIo(DataSource.class), "tenant", 5)
                            .put(digest, input);
                    case "material" -> PostgresMaterialStorage.put(noIo(Connection.class), "tenant",
                            Optional.empty(), digest, "test-material/1", input, 5);
                    default -> throw new AssertionError("Unknown writer");
                }
                throw new AssertionError("Oversized evidence was accepted");
            } catch (IllegalArgumentException | IllegalStateException expected) {
                System.out.println("REJECTED:" + expected.getClass().getSimpleName());
            } catch (OutOfMemoryError copyFailure) {
                copyFailure.printStackTrace(System.out);
                System.exit(2);
            }
        }

        private static <T> T noIo(Class<T> type) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                    (instance, method, args) -> { throw new AssertionError("Unexpected JDBC I/O: " + method.getName()); }));
        }
    }
}
