package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record RuntimeDescriptor(long javaFeature, String vendor, String version, String build, String distributionDigest,
        OsFamily osFamily, Architecture architecture, List<ArtifactReference> nativeLibraries, SchemaContent environment)
        implements Material {
    public static final String SCHEMA = "compileflow-agent.runtime-descriptor/v1";

    public String schema() {
        return SCHEMA;
    }

    /** Operating-system family observed by this runtime descriptor. */
    public enum OsFamily {
        /** Linux operating-system family. */
        LINUX,
        /** macOS operating-system family. */
        MACOS,
        /** Windows operating-system family. */
        WINDOWS
    }

    /** Processor architecture observed by this runtime descriptor. */
    public enum Architecture {
        /** 64-bit x86 architecture. */
        X86_64,
        /** 64-bit Arm architecture. */
        AARCH64
    }

    /**
     * Records an exact observed runtime without declaring it compatible with any Release.
     *
     * @param javaFeature positive Java feature version of the observed runtime
     * @param vendor retained Java distribution vendor text
     * @param version retained Java version text
     * @param build retained Java build identifier
     * @param distributionDigest digest identifying the exact runtime distribution
     * @param osFamily observed operating-system family
     * @param architecture observed processor architecture
     * @param nativeLibraries ordered observed native-library artifact references, from zero through 64
     * @param environment schema and content reference for the observed environment
     */
    public RuntimeDescriptor {
        javaFeature = WireScalars.positiveCount(javaFeature, "javaFeature");
        vendor = MaterialValues.text(vendor, 1, 128, "vendor");
        version = MaterialValues.text(version, 1, 128, "version");
        build = MaterialValues.text(build, 1, 128, "build");
        distributionDigest = WireScalars.digest(distributionDigest, "distributionDigest");
        osFamily = Objects.requireNonNull(osFamily, "osFamily");
        architecture = Objects.requireNonNull(architecture, "architecture");
        nativeLibraries = MaterialValues.list(nativeLibraries, 0, 64, false, item -> Objects.requireNonNull(item, "item"));
        environment = Objects.requireNonNull(environment, "environment");
    }

    /**
     * Reads canonical observed runtime descriptor bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the observed runtime descriptor
     * @return the immutable observed runtime descriptor after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static RuntimeDescriptor read(byte[] bytes) {
        return MaterialValues.read(bytes, null, RuntimeDescriptor::from);
    }

    /**
     * Reads and optionally checks the digest of canonical observed runtime descriptor bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the observed runtime descriptor
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable observed runtime descriptor after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static RuntimeDescriptor read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, RuntimeDescriptor::from);
    }

    @Override
    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    static RuntimeDescriptor from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("schema", "javaFeature", "vendor", "version", "build", "distributionDigest", "osFamily",
                        "architecture", "nativeLibraries", "environment"));
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        return new RuntimeDescriptor(WireScalars.parsePositiveCount(MaterialValues.string(f.get("javaFeature")),
                        "javaFeature"), MaterialValues.string(f.get("vendor")), MaterialValues.string(f.get("version")),
                MaterialValues.string(f.get("build")), MaterialValues.string(f.get("distributionDigest")),
                MaterialValues.enumeration(f.get("osFamily"), OsFamily.class),
                MaterialValues.enumeration(f.get("architecture"), Architecture.class),
                MaterialValues.array(f.get("nativeLibraries"), false, item -> ArtifactReference.from(item)),
                SchemaContent.from(f.get("environment")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "javaFeature", javaFeature,
                "vendor", vendor, "version", version, "build", build, "distributionDigest", distributionDigest,
                "osFamily", osFamily, "architecture", architecture, "nativeLibraries", nativeLibraries, "environment",
                environment);
    }

    @Override
    public String toString() {
        return "RuntimeDescriptor[redacted]";
    }
}
