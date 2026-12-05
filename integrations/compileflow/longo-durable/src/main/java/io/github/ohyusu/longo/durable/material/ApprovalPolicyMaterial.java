package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.util.*;

/**
 * Domain-separated identity of the complete Release approval policy, including implementation.
 * @hidden
 */
public record ApprovalPolicyMaterial(PolicyBinding binding) implements Material {
    public static final String SCHEMA = "compileflow-agent.approval-policy/v1";

    /**
     * Requires the complete approval policy binding whose identity will be retained.
     *
     * @param binding policy contract, configuration and implementation identity
     */
    public ApprovalPolicyMaterial {
        Objects.requireNonNull(binding, "binding");
    }

    public String schema() {
        return SCHEMA;
    }

    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    /**
     * Decodes canonical approval policy fields and validates their local invariants.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated approval policy fields, without establishing current authority
     */
    public static ApprovalPolicyMaterial read(byte[] bytes) {
        return MaterialValues.read(bytes, null, ApprovalPolicyMaterial::from);
    }

    /**
     * Decodes canonical approval policy fields and optionally verifies the retained digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param digest expected canonical digest reference, or null to omit digest comparison
     * @return validated approval policy fields matching the supplied digest when present
     */
    public static ApprovalPolicyMaterial read(byte[] bytes, String digest) {
        return MaterialValues.read(bytes, digest, ApprovalPolicyMaterial::from);
    }

    static ApprovalPolicyMaterial from(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("schema", "binding"));
        MaterialValues.same(SCHEMA, MaterialValues.string(f.get("schema")), "schema");
        return new ApprovalPolicyMaterial(PolicyBinding.from(f.get("binding")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", SCHEMA, "binding", binding);
    }

    @Override
    public String toString() {
        return "ApprovalPolicyMaterial[redacted]";
    }
}
