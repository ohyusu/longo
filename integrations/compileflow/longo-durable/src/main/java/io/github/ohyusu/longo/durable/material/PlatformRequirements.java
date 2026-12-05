package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/**
 * Platform and runtime requirements of published execution artifacts. Structural validation does not establish current authority.
 * @hidden
 */
public record PlatformRequirements(long javaFeature, OsFamily osFamily, Architecture architecture,
        JavaCompatibility javaCompatibility, List<ArtifactReference> nativeLibraries, SchemaContent environmentContract) {
    /** Operating-system family required by this platform contract. */
    public enum OsFamily {
        /** Linux operating-system family. */
        LINUX,
        /** macOS operating-system family. */
        MACOS,
        /** Windows operating-system family. */
        WINDOWS
    }

    /** Processor architecture required by this platform contract. */
    public enum Architecture {
        /** 64-bit x86 architecture. */
        X86_64,
        /** 64-bit Arm architecture. */
        AARCH64
    }

    /** Rule relating a Java feature requirement to separately qualified runtime evidence. */
    public enum JavaCompatibility {
        /** Meet the minimum feature version and retain an explicit qualification for the actual runtime. */
        MINIMUM_FEATURE_WITH_QUALIFIED_RUNTIME
    }

    /**
     * Retains published platform requirements; runtime qualification is a separate decision.
     *
     * @param javaFeature positive minimum Java feature required by the compatibility rule
     * @param osFamily required operating-system family
     * @param architecture required processor architecture
     * @param javaCompatibility rule for relating the Java feature requirement to a qualified runtime
     * @param nativeLibraries ordered native-library artifact references, from zero through 64
     * @param environmentContract schema and content reference for required runtime environment semantics
     */
    public PlatformRequirements {
        javaFeature = WireScalars.positiveCount(javaFeature, "javaFeature");
        osFamily = Objects.requireNonNull(osFamily, "osFamily");
        architecture = Objects.requireNonNull(architecture, "architecture");
        javaCompatibility = Objects.requireNonNull(javaCompatibility, "javaCompatibility");
        nativeLibraries = MaterialValues.list(nativeLibraries, 0, 64, false, item -> Objects.requireNonNull(item, "item"));
        environmentContract = Objects.requireNonNull(environmentContract, "environmentContract");
    }

    /**
     * Reads canonical published platform requirements bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the published platform requirements
     * @return the immutable published platform requirements after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static PlatformRequirements read(byte[] bytes) {
        return MaterialValues.read(bytes, null, PlatformRequirements::from);
    }

    /**
     * Reads and optionally checks the digest of canonical published platform requirements bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the published platform requirements
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable published platform requirements after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static PlatformRequirements read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, PlatformRequirements::from);
    }

    static PlatformRequirements from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("javaFeature", "osFamily", "architecture", "javaCompatibility", "nativeLibraries",
                        "environmentContract"));
        return new PlatformRequirements(WireScalars.parsePositiveCount(MaterialValues.string(f.get("javaFeature")), "javaFeature"),
                MaterialValues.enumeration(f.get("osFamily"), OsFamily.class),
                MaterialValues.enumeration(f.get("architecture"), Architecture.class),
                MaterialValues.enumeration(f.get("javaCompatibility"), JavaCompatibility.class),
                MaterialValues.array(f.get("nativeLibraries"), false, item -> ArtifactReference.from(item)),
                SchemaContent.from(f.get("environmentContract")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("javaFeature", javaFeature, "osFamily", osFamily, "architecture", architecture,
                "javaCompatibility", javaCompatibility, "nativeLibraries", nativeLibraries, "environmentContract",
                environmentContract);
    }

    @Override
    public String toString() {
        return "PlatformRequirements[redacted]";
    }
}
