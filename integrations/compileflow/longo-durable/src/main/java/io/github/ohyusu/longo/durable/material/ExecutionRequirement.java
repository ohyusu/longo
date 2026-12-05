package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Original exact execution requirement. A supported reference is trusted worker configuration,
 * not a business authorization or a declaration that an arbitrary runtime is compatible.
 * @hidden
 */
public record ExecutionRequirement(String releaseRef, String executionRegistrationRef, String deploymentRef,
        String applicationArtifactRef, String processDefinitionRef, int frameSchema) {
    public static final String SCHEMA = "cfa.execution-requirement/1";
    private static final int FRAME_SCHEMA = 4;
    private static final int MAX_BYTES = 4096;
    private static final Set<String> FIELDS = Set.of("schema", "releaseRef", "executionRegistrationRef", "deploymentRef",
            "applicationArtifactRef", "processDefinitionRef", "frameSchema");

    public ExecutionRequirement {
        releaseRef = WireScalars.digest(releaseRef, "releaseRef");
        executionRegistrationRef = WireScalars.digest(executionRegistrationRef, "executionRegistrationRef");
        deploymentRef = WireScalars.digest(deploymentRef, "deploymentRef");
        applicationArtifactRef = WireScalars.digest(applicationArtifactRef, "applicationArtifactRef");
        processDefinitionRef = WireScalars.digest(processDefinitionRef, "processDefinitionRef");
        if (frameSchema != FRAME_SCHEMA) {
            throw new IllegalArgumentException("Unsupported registered frame schema");
        }
    }

    /**
     * Source artifact and application archive retain distinct meanings; both are fixed by R/B.
     *
     * @param release exact publication containing the entrypoint archive and process definition
     * @param registration original execution registration joined to that publication
     * @param bindingDigest exact deployment SHA-256 without a prefix
     * @return requirement fixing the original publication, registration, deployment, artifacts and frame schema
     * @throws IllegalArgumentException if registration joins or the unique application archive are invalid
     * @throws IllegalStateException if the current frame writer requires a newly versioned requirement
     */
    public static ExecutionRequirement create(ReleaseManifest release, ExecutionRegistration registration,
            String bindingDigest) {
        if (DurableAgentFrame.SCHEMA_VERSION != FRAME_SCHEMA) {
            throw new IllegalStateException("A new frame writer requires a versioned execution requirement");
        }
        return fromOriginal(release, registration, bindingDigest);
    }

    private static ExecutionRequirement fromOriginal(ReleaseManifest release, ExecutionRegistration registration,
            String bindingDigest) {
        registration.validateRelease(release);
        String application = release
            .executionArtifacts()
            .classpath()
            .stream()
            .filter(artifact -> artifact.artifactId().equals(release.executionArtifacts().entrypoint().artifactId()))
            .map(artifact -> artifact.content().digest())
            .reduce((left, right) -> {
                throw new IllegalArgumentException("Ambiguous application archive");
            })
            .orElseThrow(() -> new IllegalArgumentException("Original application archive missing"));
        return new ExecutionRequirement(registration.releaseRef(), registration.digest(),
                "sha256:" + EvidenceDigests.require(bindingDigest), application,
                release.runtimeContract().processDefinition().content().digest(), FRAME_SCHEMA);
    }

    /**
     * Derives a requirement only after the deployment's retained registration matches its actual local bindings.
     *
     * @param release exact publication to which the deployment is registered
     * @param deployment trusted local deployment containing its original execution registration
     * @return requirement bound to the verified registration and exact deployment identity
     * @throws IllegalArgumentException if registration is absent or differs from the deployment or publication
     */
    public static ExecutionRequirement create(ReleaseManifest release, DurableAgentDeployment deployment) {
        ExecutionRegistration registration = deployment
            .executionRegistration()
            .orElseThrow(() -> new IllegalArgumentException("Registered execution requires its exact registration"));
        registration.validateDeployment(deployment);
        return create(release, registration, DurableAgentBindingIdentity.create(deployment).digest());
    }

    /**
     * Historical validation derives only from the original retained Release, never current code.
     *
     * @param release original retained publication supplying the archive and process-definition identities
     * @param registration original registration associated with that publication
     * @param bindingDigest original deployment SHA-256 without a prefix
     * @throws IllegalArgumentException if this requirement differs from those original inputs
     */
    public void validateRelease(ReleaseManifest release, ExecutionRegistration registration, String bindingDigest) {
        if (!equals(fromOriginal(release, registration, bindingDigest))) {
            throw new IllegalArgumentException("Original Release execution requirement mismatch");
        }
    }

    /**
     * Compares the retained publication, registration and deployment identities without granting worker authority.
     *
     * @param registration original execution registration
     * @param bindingDigest original deployment SHA-256 without a prefix
     * @throws IllegalArgumentException if any compared identity differs
     */
    public void validateRegistration(ExecutionRegistration registration, String bindingDigest) {
        if (!releaseRef.equals(registration.releaseRef()) || !executionRegistrationRef.equals(registration.digest())
                || !deploymentRef.equals("sha256:" + EvidenceDigests.require(bindingDigest))) {
            throw new IllegalArgumentException("Original execution requirement mismatch");
        }
    }

    public String schema() {
        return SCHEMA;
    }

    public byte[] bytes() {
        return InternalMaterialCodec
            .encode(Map.of("schema", SCHEMA, "releaseRef", releaseRef, "executionRegistrationRef",
                            executionRegistrationRef, "deploymentRef", deploymentRef, "applicationArtifactRef",
                            applicationArtifactRef, "processDefinitionRef", processDefinitionRef, "frameSchema",
                            Integer.toString(frameSchema)), MAX_BYTES)
            .bytes();
    }

    public String digest() {
        return "sha256:" + EvidenceDigests.sha256(bytes());
    }

    /**
     * Reads bounded canonical requirement bytes and verifies an independently retained exact digest.
     *
     * @param bytes original encoded requirement, copied before parsing
     * @param expectedDigest exact requirement digest, including its sha256: prefix
     * @return decoded requirement after shape, canonical-byte and digest verification
     * @throws IllegalArgumentException if the fields, schema, canonical encoding or content identity differ
     */
    public static ExecutionRequirement read(byte[] bytes, String expectedDigest) {
        Objects.requireNonNull(bytes);
        if (bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("Invalid execution requirement size");
        }
        byte[] exact = bytes.clone();
        var members = StrictJsonReader.read(exact, MAX_BYTES).root().members();
        if (!members.keySet().equals(FIELDS) || !SCHEMA.equals(text(members.get("schema")))) {
            throw new IllegalArgumentException("Invalid execution requirement fields");
        }
        ExecutionRequirement value = new ExecutionRequirement(text(members.get("releaseRef")),
                text(members.get("executionRegistrationRef")), text(members.get("deploymentRef")),
                text(members.get("applicationArtifactRef")), text(members.get("processDefinitionRef")),
                Integer.parseInt(text(members.get("frameSchema"))));
        if (!Arrays.equals(exact, value.bytes())
                || !value.digest().equals(WireScalars.digest(expectedDigest, "expectedDigest"))) {
            throw new IllegalArgumentException("Invalid execution requirement identity");
        }
        return value;
    }

    private static String text(RawJsonValue value) {
        if (!(value instanceof RawJsonValue.StringValue string)) {
            throw new IllegalArgumentException("Expected string");
        }
        return string.value();
    }

    @Override
    public String toString() {
        return "ExecutionRequirement[redacted]";
    }
}
