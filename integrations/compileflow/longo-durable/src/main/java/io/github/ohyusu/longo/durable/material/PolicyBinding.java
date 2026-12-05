package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record PolicyBinding(ImplementationDescriptor implementation, SchemaContent configuration) {
    /**
     * Pairs exact policy code with its schema-identified configuration.
     *
     * @param implementation retained implementation identity for the policy
     * @param configuration schema and content reference for its frozen configuration
     */
    public PolicyBinding {
        implementation = Objects.requireNonNull(implementation, "implementation");
        configuration = Objects.requireNonNull(configuration, "configuration");
    }

    /**
     * Reads canonical policy implementation and configuration binding bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the policy implementation and configuration binding
     * @return the immutable policy implementation and configuration binding after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static PolicyBinding read(byte[] bytes) {
        return MaterialValues.read(bytes, null, PolicyBinding::from);
    }

    /**
     * Reads and optionally checks the digest of canonical policy implementation and configuration binding bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the policy implementation and configuration binding
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable policy implementation and configuration binding after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static PolicyBinding read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, PolicyBinding::from);
    }

    static PolicyBinding from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("implementation", "configuration"));
        return new PolicyBinding(ImplementationDescriptor.from(f.get("implementation")),
                SchemaContent.from(f.get("configuration")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("implementation", implementation, "configuration", configuration);
    }

    @Override
    public String toString() {
        return "PolicyBinding[redacted]";
    }
}
