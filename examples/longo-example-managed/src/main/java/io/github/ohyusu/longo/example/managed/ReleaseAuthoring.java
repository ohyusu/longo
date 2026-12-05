package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.util.*;

/**
 * Shared exact-content machinery for the two fixed application authors; not an extension SPI.
 */
abstract class ReleaseAuthoring {
    final OrderedRuntimeArtifacts actual;
    final Map<String, byte[]> closure = new TreeMap<>();
    final Map<String, CodecDescriptor> codecs = new TreeMap<>();

    ReleaseAuthoring(OrderedRuntimeArtifacts actual) {
        this.actual = Objects.requireNonNull(actual);
        actual
            .closure()
            .forEach((ref, bytes) -> closure.put(ref, bytes.clone()));
    }

    final SchemaContent contract(String id, Map<String, ?> value) {
        return material(id, "cfa.example.managed." + id + "/v1", json(value), "application/json");
    }

    final SchemaContent material(String id, String schema, byte[] bytes, String mediaType) {
        register(id, schema);
        return new SchemaContent(schema, 1, id, blob(bytes, mediaType));
    }

    final void register(String id, String schema) {
        CodecDescriptor codec = new CodecDescriptor(schema, 1, CodecDescriptor.Encoding.EXACT_BYTES,
                blob(json(
                                schema.equals("compileflow.tbbpm.xml")
                                ? Map.of("syntax", "TBBPM_XML", "readerContract", "compileflow-tbbpm-parser")
                                : Map.of("type", "object")), "application/json"),
                impl(ReleaseAuthoring.class, "cfa.managed-exact-content.v1"),
                impl(ReleaseAuthoring.class, "cfa.managed-exact-content.v1"),
                actual.classpath().stream().map(ArtifactReference::artifactId).sorted().toList());
        CodecDescriptor previous = codecs.putIfAbsent(id, codec);
        if (previous != null && !previous.equals(codec)) {
            throw new IllegalStateException("Conflicting codec");
        }
    }

    final Blob blob(byte[] bytes, String mediaType) {
        String ref = "sha256:" + EvidenceDigests.sha256(bytes);
        byte[] previous = closure.putIfAbsent(ref, bytes.clone());
        if (previous != null && !Arrays.equals(previous, bytes)) {
            throw new IllegalStateException("Digest collision");
        }
        return new Blob(ref, bytes.length, mediaType);
    }

    final ImplementationDescriptor impl(Class<?> type, String abi) {
        return actual.implementation(type, abi);
    }

    /**
     * Exact-content codec: structured callers supply their schema reader; bytes are never rewritten.
     */
    public static byte[] readExactMaterial(byte[] bytes, boolean json) {
        if (bytes.length > 1_048_576) {
            throw new IllegalArgumentException("Content exceeds limit");
        }
        if (json) {
            StrictJsonReader.read(bytes, 1_048_576);
        }
        return bytes.clone();
    }

    static byte[] json(Map<String, ?> value) {
        return InternalMaterialCodec.encode(value, 1_048_576).bytes();
    }

    static PlatformRequirements platform(SchemaContent environment) {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        PlatformRequirements.OsFamily family = os.contains("mac")
                ? PlatformRequirements.OsFamily.MACOS
                : os.contains("linux")
                ? PlatformRequirements.OsFamily.LINUX
                : os.contains("windows") ? PlatformRequirements.OsFamily.WINDOWS : null;
        String arch = System.getProperty("os.arch");
        PlatformRequirements.Architecture architecture = Set.of("aarch64", "arm64").contains(arch)
                ? PlatformRequirements.Architecture.AARCH64
                : Set.of("amd64", "x86_64").contains(arch) ? PlatformRequirements.Architecture.X86_64 : null;
        if (Runtime.version().feature() < 21 || family == null || architecture == null) {
            throw new IllegalStateException("Unsupported actual JVM platform");
        }
        return new PlatformRequirements(21, family, architecture, PlatformRequirements.JavaCompatibility.MINIMUM_FEATURE_WITH_QUALIFIED_RUNTIME,
                List.of(), environment);
    }
}
