package io.github.ohyusu.longo.durable.material;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The input exists before the read; rejecting it must not require another input-sized allocation. */
class MaterialReadBudgetTest {
    @Test
    void rejectsOversizedMaterialBeforeCopyingIt() throws Exception {
        rejectBeforeCopy("material");
    }

    @Test
    void rejectsOversizedRegistrationBeforeCopyingIt() throws Exception {
        rejectBeforeCopy("registration");
    }

    @Test
    void rejectsOversizedRequirementBeforeCopyingIt() throws Exception {
        rejectBeforeCopy("requirement");
    }

    private static void rejectBeforeCopy(String reader) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Process child = new ProcessBuilder(java, "-Xint", "-Xms16m", "-Xmx48m", "-XX:+UseG1GC",
                "-cp", classpath, OversizedRead.class.getName(), reader).redirectErrorStream(true).start();
        try {
            assertTrue(child.waitFor(30, TimeUnit.SECONDS), "Bounded material read probe did not finish");
            String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(output.contains("INPUT_READY:33554432"), output);
            assertEquals(0, child.exitValue(), output);
            assertTrue(output.contains("REJECTED:IllegalArgumentException"), output);
        } finally {
            if (child.isAlive()) child.destroyForcibly();
            child.getInputStream().close();
        }
    }

    public static final class OversizedRead {
        private static byte[] input;

        public static void main(String[] args) {
            // G1 can retain this original array in 48 MiB; a second 32 MiB copy cannot fit.
            input = new byte[32 * 1024 * 1024];
            System.out.println("INPUT_READY:" + input.length);
            System.out.flush();
            try {
                switch (args[0]) {
                    case "material" -> StorageHeader.read(input);
                    case "registration" -> ExecutionRegistration.read(input);
                    case "requirement" -> ExecutionRequirement.read(input, "sha256:" + "0".repeat(64));
                    default -> throw new AssertionError("Unknown reader");
                }
                throw new AssertionError("Oversized material was accepted");
            } catch (IllegalArgumentException expected) {
                System.out.println("REJECTED:IllegalArgumentException");
            } catch (OutOfMemoryError copyFailure) {
                copyFailure.printStackTrace(System.out);
                System.exit(2);
            }
        }
    }
}
