package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record ModelBinding(ImplementationDescriptor implementation, String providerId, String modelId,
        SchemaContent capabilityContract, SchemaContent options, SchemaContent endpointContract, String credentialSlot,
        SchemaContent recoveryContract, SchemaContent costPolicy) {
    public String selectorAssurance() {
        return "MUTABLE_PROVIDER_SELECTOR";
    }

    /**
     * Validates the declared model selector and contracts without resolving a provider model version.
     *
     * @param implementation model adapter artifact, entry point and ABI
     * @param providerId opaque provider identity
     * @param modelId provider model selector, which may be mutable
     * @param capabilityContract schema and content identity of required model capabilities
     * @param options schema and content identity of the model options
     * @param endpointContract schema and content identity of the endpoint contract
     * @param credentialSlot credential slot selected by the binding
     * @param recoveryContract schema and content identity of the recovery contract
     * @param costPolicy schema and content identity of the cost policy
     */
    public ModelBinding {
        implementation = Objects.requireNonNull(implementation, "implementation");
        providerId = WireScalars.opaqueRef(providerId, "providerId");
        modelId = MaterialValues.text(modelId, 1, 256, "modelId");
        capabilityContract = Objects.requireNonNull(capabilityContract, "capabilityContract");
        options = Objects.requireNonNull(options, "options");
        endpointContract = Objects.requireNonNull(endpointContract, "endpointContract");
        credentialSlot = WireScalars.opaqueRef(credentialSlot, "credentialSlot");
        recoveryContract = Objects.requireNonNull(recoveryContract, "recoveryContract");
        costPolicy = Objects.requireNonNull(costPolicy, "costPolicy");
    }

    /**
     * Decodes a declared model binding and its retained contracts.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @return validated binding metadata whose provider selector may remain mutable
     */
    public static ModelBinding read(byte[] bytes) {
        return MaterialValues.read(bytes, null, ModelBinding::from);
    }

    /**
     * Decodes a declared model binding and its retained contracts and optionally verifies the material digest.
     *
     * @param bytes exact canonical JSON bytes; noncanonical encodings are rejected
     * @param expectedDigest expected canonical digest reference, or null to omit comparison
     * @return validated binding metadata whose provider selector may remain mutable
     */
    public static ModelBinding read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, ModelBinding::from);
    }

    static ModelBinding from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("implementation", "providerId", "modelId", "selectorAssurance", "capabilityContract", "options",
                        "endpointContract", "credentialSlot", "recoveryContract", "costPolicy"));
        MaterialValues.same("MUTABLE_PROVIDER_SELECTOR", MaterialValues.string(f.get("selectorAssurance")),
                "selectorAssurance");
        return new ModelBinding(ImplementationDescriptor.from(f.get("implementation")), MaterialValues.string(f.get("providerId")),
                MaterialValues.string(f.get("modelId")), SchemaContent.from(f.get("capabilityContract")),
                SchemaContent.from(f.get("options")), SchemaContent.from(f.get("endpointContract")),
                MaterialValues.string(f.get("credentialSlot")), SchemaContent.from(f.get("recoveryContract")),
                SchemaContent.from(f.get("costPolicy")));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("implementation", implementation, "providerId", providerId, "modelId", modelId,
                "selectorAssurance", "MUTABLE_PROVIDER_SELECTOR", "capabilityContract", capabilityContract, "options",
                options, "endpointContract", endpointContract, "credentialSlot", credentialSlot, "recoveryContract",
                recoveryContract, "costPolicy", costPolicy);
    }

    @Override
    public String toString() {
        return "ModelBinding[redacted]";
    }
}
