package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import java.time.Instant;
import java.util.*;

/** @hidden */
public record ReleaseManifest(SchemaContent definition, ExecutionArtifacts executionArtifacts,
        Map<String, ModelBinding> modelBindings, Map<String, ToolBinding> toolBindings, Policies policies,
        Map<String, CodecDescriptor> codecs, RuntimeContract runtimeContract, Map<String, ResourceContract> resourceContracts,
        Map<String, CredentialSlot> credentialSlots) implements Material {
    public static final String SCHEMA = "compileflow-agent.release/v1";

    public String schema() {
        return SCHEMA;
    }

    /**
     * Retains bounded declarations for exact Release reconstruction; publication and current qualification remain separate.
     *
     * @param definition schema and content reference for the Agent definition
     * @param executionArtifacts exact application and execution artifact declarations
     * @param modelBindings one through 16 model bindings keyed by published slot
     * @param toolBindings zero through 16 Tool bindings keyed by published identity
     * @param policies exact Step, context, approval and finalization policy bindings
     * @param codecs one through 256 codec declarations keyed by codec identity
     * @param runtimeContract required runtime ABI, Process source and recovery contract
     * @param resourceContracts zero through 16 resource contracts keyed by published slot
     * @param credentialSlots one through 32 logical credential slot declarations
     */
    public ReleaseManifest {
        definition = Objects.requireNonNull(definition, "definition");
        executionArtifacts = Objects.requireNonNull(executionArtifacts, "executionArtifacts");
        modelBindings = MaterialValues.map(modelBindings, 1, 16);
        toolBindings = MaterialValues.map(toolBindings, 0, 16);
        policies = Objects.requireNonNull(policies, "policies");
        codecs = MaterialValues.map(codecs, 1, 256);
        runtimeContract = Objects.requireNonNull(runtimeContract, "runtimeContract");
        resourceContracts = MaterialValues.map(resourceContracts, 0, 16);
        credentialSlots = MaterialValues.map(credentialSlots, 1, 32);
    }

    /**
     * Reads canonical Release manifest bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the Release manifest
     * @return the immutable Release manifest after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape or canonical bytes are invalid
     */
    public static ReleaseManifest read(byte[] bytes) {
        return MaterialValues.read(bytes, null, ReleaseManifest::from);
    }

    /**
     * Reads and optionally checks the digest of canonical Release manifest bytes.
     * Referenced artifacts and current authority are not resolved by this structural read.
     *
     * @param bytes exact canonical JSON bytes for the Release manifest
     * @param expectedDigest optional digest of these canonical material bytes; null omits the digest check
     * @return the immutable Release manifest after structural and canonical-byte validation
     * @throws IllegalArgumentException if the material shape, canonical bytes or supplied digest are invalid
     */
    public static ReleaseManifest read(byte[] bytes, String expectedDigest) {
        return MaterialValues.read(bytes, expectedDigest, ReleaseManifest::from);
    }

    @Override
    public CanonicalMaterial value() {
        return MaterialValues.encode(fields());
    }

    static ReleaseManifest from(RawJsonValue input) {
        var f = MaterialValues.object(input,
                Set.of("schema", "definition", "executionArtifacts", "modelBindings", "toolBindings", "policies",
                        "codecs", "runtimeContract", "resourceContracts", "credentialSlots"));
        String schema = MaterialValues.string(f.get("schema"));
        if (!schema.equals(SCHEMA)) {
            throw MaterialValues.invalid("Release schema");
        }
        return new ReleaseManifest(SchemaContent.from(f.get("definition")),
                ExecutionArtifacts.from(f.get("executionArtifacts")),
                MaterialValues.dictionary(f.get("modelBindings"), item -> ModelBinding.from(item)),
                MaterialValues.dictionary(f.get("toolBindings"), item -> MaterialValues.toolBinding(item)),
                Policies.from(f.get("policies")), MaterialValues.dictionary(f.get("codecs"), item -> CodecDescriptor.from(item)),
                RuntimeContract.from(f.get("runtimeContract")),
                MaterialValues.dictionary(f.get("resourceContracts"), item -> MaterialValues.resourceContract(item)),
                MaterialValues.dictionary(f.get("credentialSlots"), item -> CredentialSlot.from(item)));
    }

    Map<String, Object> fields() {
        return MaterialValues.fields("schema", schema(), "definition", definition,
                "executionArtifacts", executionArtifacts, "modelBindings", modelBindings, "toolBindings", toolBindings,
                "policies", policies, "codecs", codecs, "runtimeContract", runtimeContract, "resourceContracts",
                resourceContracts, "credentialSlots", credentialSlots);
    }

    @Override
    public String toString() {
        return "ReleaseManifest[redacted]";
    }
}
