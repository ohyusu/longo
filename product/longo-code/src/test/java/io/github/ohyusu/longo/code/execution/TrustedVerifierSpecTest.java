package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.code.evidence.CodeJson;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Pure codec contracts. No CodeWorkspace, process runner or PTY is constructed. */
class TrustedVerifierSpecTest {
    private static final String WORKSPACE = "/cfa/pure-codec-boundary";
    private static final String RUNNER = "pure-codec-boundary";
    private static final Duration REQUESTED = Duration.ofMinutes(2);

    @Test void millisecondAndDurationConstructorsHaveOneCanonicalForm() {
        var command = List.of("echo", "pure-codec");
        var legacy = new TrustedVerifierSpec(digest("argv", command, REQUESTED, Duration.ofSeconds(5), "HOST_MAXIMUM_CAP"),
                WORKSPACE, "argv", command, ".", 120_000L, 5_000L, "HOST_MAXIMUM_CAP", "", Map.of(), RUNNER, Map.of());
        // Independent structural-identity and record-encoding golden vectors.
        assertEquals("d0083690284376e97b4cd4aaf1281b55da6823d3b00e21b4f856a20deb39f944", legacy.digest());
        var exact = spec("argv", command, REQUESTED, Duration.ofSeconds(5), "HOST_MAXIMUM_CAP");
        assertArrayEquals(legacy.canonicalBytes(), exact.canonicalBytes());
        assertEquals(legacy, TrustedVerifierSpec.read(legacy.canonicalBytes()));
        var json = CodeJson.object(new String(legacy.canonicalBytes(), StandardCharsets.UTF_8));
        assertFalse(json.has("requestedTimeoutNanosRemainder"));
        assertFalse(json.has("effectiveTimeoutNanosRemainder"));
        assertEquals(REQUESTED, legacy.requestedTimeout());
        assertEquals(Duration.ofSeconds(5), legacy.effectiveTimeout());

        var shell = List.of("/bin/sh", "-lc", ":" + " ".repeat(8191));
        var legacyShell = new TrustedVerifierSpec(digest("shell", shell, REQUESTED, REQUESTED, "TOOL_DEFAULT"),
                WORKSPACE, "shell", shell, ".", 120_000L, 120_000L, "TOOL_DEFAULT", "", Map.of(), RUNNER, Map.of());
        assertEquals("5aa4dbd6367930a9075e912317d94aad89e1a9fe0f58c611c1585e6a41b9a681", legacyShell.digest());
    }

    @Test void fixedShellFramingPreservesAcceptedScriptBoundary() {
        for (var framing : List.of(List.of("/bin/sh", "-lc"), List.of("cmd.exe", "/d", "/s", "/c"))) {
            for (int length : new int[] { 8193, 65536 }) {
                var command = new ArrayList<>(framing);
                command.add(":" + " ".repeat(length - 1));
                var value = spec("shell", command, REQUESTED, REQUESTED, "TOOL_DEFAULT");
                assertEquals(command, value.argv());
                assertEquals(value, TrustedVerifierSpec.read(value.canonicalBytes()));
            }
        }
        for (var command : List.of(
                List.of("/bin/bash", "-lc", "true"),
                List.of("/bin/sh", "-c", "true"),
                List.of("/bin/sh", "-lc", "true", "extra"),
                List.of("cmd.exe", "/c", "true"),
                List.of("cmd.exe", "/d", "/s", "/c", "true", "extra"),
                List.of("/bin/sh", "-lc", " "),
                List.of("/bin/sh", "-lc", ":" + " ".repeat(65536)),
                List.of("/bin/sh", "-lc", "echo\0x"))) {
            assertThrows(IllegalArgumentException.class,
                    () -> spec("shell", command, REQUESTED, REQUESTED, "TOOL_DEFAULT"));
        }
    }

    @Test void argvLimitsRemainIndependentOfShellScriptLimit() {
        var atTotalLimit = Collections.nCopies(8, "a".repeat(8192));
        assertEquals(atTotalLimit, spec("argv", atTotalLimit, REQUESTED, REQUESTED, "TOOL_DEFAULT").argv());
        for (var command : List.of(
                List.<String>of(), List.of("a".repeat(8193)), Collections.nCopies(9, "a".repeat(8192)),
                Collections.nCopies(65, "a"), List.of("echo", ""), List.of("echo", "a\0b"))) {
            assertThrows(IllegalArgumentException.class,
                    () -> spec("argv", command, REQUESTED, REQUESTED, "TOOL_DEFAULT"));
        }
    }

    @Test void actualTimeoutPolicyPrecisionSurvivesRetentionAndRead() {
        var command = List.of("echo", "pure-codec");
        for (var maximum : List.of(Duration.ofNanos(1), Duration.ofNanos(500_000),
                Duration.ofSeconds(5).plusNanos(123_456), Duration.ofSeconds(5).plusNanos(1_123_456))) {
            var resolved = CommandTimeoutPolicy.resolve("none", command, "argv", REQUESTED, maximum, OptionalInt.empty());
            assertEquals(maximum, resolved.effective());
            var retained = spec("argv", command, resolved.requested(), resolved.effective(), resolved.source());
            assertEquals(resolved.requested(), retained.requestedTimeout());
            assertEquals(resolved.effective(), retained.effectiveTimeout());
            assertEquals(retained, TrustedVerifierSpec.read(retained.canonicalBytes()));
            assertEquals(retained.originalCommandDigest(),
                    digest("argv", command, retained.requestedTimeout(), retained.effectiveTimeout(), retained.timeoutSource()));
        }
        var fractionalRequest = REQUESTED.plusNanos(654_321);
        var fractionalEffective = Duration.ofSeconds(5).plusNanos(123_456);
        var both = spec("argv", command, fractionalRequest, fractionalEffective, "HOST_MAXIMUM_CAP");
        var reread = TrustedVerifierSpec.read(both.canonicalBytes());
        assertEquals(fractionalRequest, reread.requestedTimeout());
        assertEquals(fractionalEffective, reread.effectiveTimeout());
        assertEquals(654_321, reread.requestedTimeoutNanosRemainder());
        assertEquals(123_456, reread.effectiveTimeoutNanosRemainder());
    }

    @Test void invalidAndNoncanonicalTimeoutRemaindersCannotBypassCodecOrBudget() {
        var command = List.of("echo", "pure-codec");
        var legacy = spec("argv", command, REQUESTED, Duration.ofSeconds(5), "HOST_MAXIMUM_CAP");
        for (String extra : List.of("\"requestedTimeoutNanosRemainder\":0", "\"effectiveTimeoutNanosRemainder\":0",
                "\"effectiveTimeoutNanosRemainder\":-1", "\"effectiveTimeoutNanosRemainder\":1000000",
                "\"effectiveTimeoutNanosRemainder\":1.5", "\"effectiveTimeoutNanosRemainder\":null",
                "\"effectiveTimeoutNanosRemainder\":2147483648", "\"unrecognizedField\":1")) {
            assertThrows(IllegalArgumentException.class,
                    () -> TrustedVerifierSpec.read(appendField(legacy.canonicalBytes(), extra)));
        }
        for (var invalid : List.of(Duration.ZERO, Duration.ofNanos(-1), Duration.ofDays(1).plusNanos(1))) {
            assertThrows(IllegalArgumentException.class,
                    () -> spec("argv", command, REQUESTED, invalid, "HOST_MAXIMUM_CAP"));
        }
        assertThrows(IllegalArgumentException.class,
                () -> spec("argv", command, Duration.ZERO, Duration.ofSeconds(1), "TOOL_DEFAULT"));
        var fractional = spec("argv", command, REQUESTED, Duration.ofSeconds(5).plusNanos(123_456), "HOST_MAXIMUM_CAP");
        String encoded = new String(fractional.canonicalBytes(), StandardCharsets.UTF_8);
        assertTrue(encoded.contains("\"effectiveTimeoutNanosRemainder\":123456"));
        byte[] changed = encoded.replace("\"effectiveTimeoutNanosRemainder\":123456",
                "\"effectiveTimeoutNanosRemainder\":123457").getBytes(StandardCharsets.UTF_8);
        assertThrows(IllegalArgumentException.class, () -> TrustedVerifierSpec.read(changed));
    }

    private static byte[] appendField(byte[] bytes, String field) {
        String text = new String(bytes, StandardCharsets.UTF_8);
        return (text.substring(0, text.length() - 1) + "," + field + "}").getBytes(StandardCharsets.UTF_8);
    }
    private static TrustedVerifierSpec spec(String mode, List<String> argv, Duration requested, Duration effective,
            String source) {
        return new TrustedVerifierSpec(digest(mode, argv, requested, effective, source), WORKSPACE, mode, argv, ".",
                requested, effective, source, "", Map.of(), RUNNER, Map.of());
    }
    /** Fixture construction shares the production identity; public preparation counterexamples are separate tests. */
    private static String digest(String mode, List<String> argv, Duration requested, Duration effective, String source) {
        return TrustedVerifierSpec.commandDigest(mode, argv, Path.of(WORKSPACE), Map.of(), new byte[0],
                requested, effective, source, RUNNER);
    }
}
