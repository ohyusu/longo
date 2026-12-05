package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record ReadToolBinding(SchemaContent contract, ImplementationDescriptor implementation,
        ImplementationDescriptor prepareImplementation, SchemaContent inputSchema, SchemaContent outputSchema, String resourceSlot,
        String credentialSlot, SchemaContent readContract, ReadRecovery recovery) implements ToolBinding {
    public String kind() {
        return "READ_TOOL";
    }

    public String effectKind() {
        return "READ_ONLY";
    }

    public String observationIdentity() {
        return "RUN_EFFECT_ATTEMPT_EXACT_INPUT";
    }

    /**
     * Retains the exact read Tool contract and the rule for producing fresh observations on retry.
     *
     * @param contract schema and content reference for the Tool contract
     * @param implementation implementation that performs the read observation
     * @param prepareImplementation implementation that freezes the read's exact input and resource
     * @param inputSchema provider-visible input schema reference
     * @param outputSchema successful observation content schema reference
     * @param resourceSlot published slot for the actual read resource
     * @param credentialSlot published slot for its trusted credential
     * @param readContract schema and content reference for the exact observation semantics
     * @param recovery bounded read retry declaration that preserves previously adopted bytes
     */
    public ReadToolBinding {
        contract = Objects.requireNonNull(contract, "contract");
        implementation = Objects.requireNonNull(implementation, "implementation");
        prepareImplementation = Objects.requireNonNull(prepareImplementation, "prepareImplementation");
        inputSchema = Objects.requireNonNull(inputSchema, "inputSchema");
        outputSchema = Objects.requireNonNull(outputSchema, "outputSchema");
        resourceSlot = WireScalars.opaqueRef(resourceSlot, "resourceSlot");
        credentialSlot = WireScalars.opaqueRef(credentialSlot, "credentialSlot");
        readContract = Objects.requireNonNull(readContract, "readContract");
        recovery = Objects.requireNonNull(recovery, "recovery");
    }

    /**
     * Reads canonical read Tool binding bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the read Tool binding
     * @return the immutable read Tool binding after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static ReadToolBinding read(byte[] bytes) {
        return MaterialValues.read(bytes, null, ReadToolBinding::from);
    }

    /**
     * Reads and optionally checks the digest of canonical read Tool binding bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the read Tool binding
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable read Tool binding after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static ReadToolBinding read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, ReadToolBinding::from);
    }

    static ReadToolBinding from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("kind", "contract", "implementation", "prepareImplementation", "inputSchema", "outputSchema",
                        "resourceSlot", "credentialSlot", "effectKind", "readContract", "observationIdentity",
                        "recovery"));
        MaterialValues.same("READ_TOOL", MaterialValues.string(f.get("kind")), "kind");
        MaterialValues.same("READ_ONLY", MaterialValues.string(f.get("effectKind")), "effectKind");
        MaterialValues.same("RUN_EFFECT_ATTEMPT_EXACT_INPUT", MaterialValues.string(f.get("observationIdentity")),
                "observationIdentity");
        return new ReadToolBinding(SchemaContent.from(f.get("contract")), ImplementationDescriptor.from(f.get("implementation")),
                ImplementationDescriptor.from(f.get("prepareImplementation")), SchemaContent.from(f.get("inputSchema")),
                SchemaContent.from(f.get("outputSchema")), MaterialValues.string(f.get("resourceSlot")),
                MaterialValues.string(f.get("credentialSlot")), SchemaContent.from(f.get("readContract")),
                ReadRecovery.from(f.get("recovery")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("kind", "READ_TOOL", "contract", contract, "implementation", implementation,
                "prepareImplementation", prepareImplementation, "inputSchema", inputSchema, "outputSchema", outputSchema,
                "resourceSlot", resourceSlot, "credentialSlot", credentialSlot, "effectKind", "READ_ONLY",
                "readContract", readContract, "observationIdentity", "RUN_EFFECT_ATTEMPT_EXACT_INPUT", "recovery",
                recovery);
    }

    @Override
    public String toString() {
        return "ReadToolBinding[redacted]";
    }
}
