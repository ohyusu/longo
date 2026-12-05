package io.github.ohyusu.longo.durable.material;

import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.session.SessionBindingResolver;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Immutable trusted execution registration. Its content identity is not execution authorization,
 * runtime qualification, or proof that a Java factory honestly implements its declared binding.
 * This internal format is separate from the public material/profile union.
 * @hidden
 */
public record ExecutionRegistration(String releaseRef, Map<String, ResourceBinding> resourceBindings,
        Map<String, ResolvedModelBinding> modelBindings, SchemaContent resolvedDefaults,
        Map<String, ModelRoute> modelRoutes, Map<String, ToolRoute> toolRoutes) {
    public static final String SCHEMA = "cfa.execution-registration/1";
    private static final Set<String> FIELDS = Set.of("schema", "releaseRef", "resourceBindings", "modelBindings",
            "resolvedDefaults", "modelRoutes", "toolRoutes");

    /**
     * Copies and bounds the registered bindings, requiring complete Model routes and existing Tool resource bindings.
     * This validates declared structure; trusted publication must still verify the deployed implementation.
     *
     * @param releaseRef exact publication digest
     * @param resourceBindings resolved resources keyed by binding identity, with at most 16 entries
     * @param modelBindings resolved models keyed by published slot, with 1 through 16 entries
     * @param resolvedDefaults original resolved defaults under the published codec
     * @param modelRoutes one route for every resolved Model slot
     * @param toolRoutes at most 16 routes keyed by their exact Tool names
     * @throws IllegalArgumentException if a bound, identity or route association is invalid
     */
    public ExecutionRegistration {
        releaseRef = WireScalars.digest(releaseRef, "releaseRef");
        resourceBindings = MaterialValues.map(resourceBindings, 0, 16);
        modelBindings = MaterialValues.map(modelBindings, 1, 16);
        resolvedDefaults = Objects.requireNonNull(resolvedDefaults, "resolvedDefaults");
        modelRoutes = MaterialValues.map(modelRoutes, 1, 16);
        toolRoutes = MaterialValues.map(toolRoutes, 0, 16);
        MaterialValues.same(modelBindings.keySet(), modelRoutes.keySet(), "model route coverage");
        for (var entry : toolRoutes.entrySet()) {
            MaterialValues.same(entry.getKey(), entry.getValue().toolName(), "tool binding name");
            if (entry.getValue() instanceof WorkspaceRoute workspace) {
                if (resourceBindings.containsKey(workspace.resourceBindingId()) || resourceBindings.values().stream()
                        .anyMatch(resource -> resource.resourceSlot().equals(workspace.resourceBindingId()))) {
                    throw MaterialValues.invalid("Workspace cannot use a credential resource binding");
                }
            } else if (!resourceBindings.containsKey(entry.getValue().resourceBindingId())) {
                throw MaterialValues.invalid("tool resource binding");
            }
        }
    }

    public String schema() {
        return SCHEMA;
    }

    public byte[] canonicalBytes() {
        return canonical().bytes();
    }

    public byte[] bytes() {
        return canonicalBytes();
    }

    public String digest() {
        return canonical().digest();
    }

    private CanonicalMaterial canonical() {
        Map<String, Object> models = new LinkedHashMap<>(), tools = new LinkedHashMap<>();
        modelRoutes.forEach((id, route) -> models.put(id, route.fields()));
        toolRoutes.forEach((id, route) -> tools.put(id, routeFields(route)));
        return MaterialValues.encode(MaterialValues.fields("schema", schema(), "releaseRef", releaseRef,
                "resourceBindings", resourceBindings, "modelBindings", modelBindings, "resolvedDefaults",
                resolvedDefaults, "modelRoutes", models, "toolRoutes", tools));
    }

    /**
     * Reads exact canonical registration bytes without asserting an independently expected content digest.
     *
     * @param bytes original encoded registration, copied before parsing
     * @return structurally valid registration; authenticity and current authority remain external checks
     */
    public static ExecutionRegistration read(byte[] bytes) {
        return read(bytes, null);
    }

    /**
     * Rejects noncanonical bytes, unknown/duplicate fields, wrong tags and a mismatched expected digest.
     *
     * @param bytes original canonical registration bytes, copied before parsing
     * @param expectedDigest independently retained registration digest, or null when no digest assertion is requested
     * @return decoded registration after exact re-encoding and any requested content-identity check
     * @throws IllegalArgumentException if the decoded structure, canonical encoding or expected digest differs
     */
    public static ExecutionRegistration read(byte[] bytes, String expectedDigest) {
        Objects.requireNonNull(bytes, "bytes");
        if (bytes.length > MaterialValues.MAX_BYTES) {
            throw MaterialValues.invalid("registration size");
        }
        byte[] original = bytes.clone();
        var f = MaterialValues.object(StrictJsonReader.read(original, MaterialValues.MAX_BYTES).root(), FIELDS, FIELDS);
        String schema = MaterialValues.string(f.get("schema"));
        if (!SCHEMA.equals(schema)) throw MaterialValues.invalid("registration schema");
        ExecutionRegistration value = new ExecutionRegistration(MaterialValues.string(f.get("releaseRef")),
                MaterialValues.dictionary(f.get("resourceBindings"), ResourceBinding::from),
                MaterialValues.dictionary(f.get("modelBindings"), ResolvedModelBinding::from),
                SchemaContent.from(f.get("resolvedDefaults")),
                MaterialValues.dictionary(f.get("modelRoutes"), ModelRoute::from),
                MaterialValues.dictionary(f.get("toolRoutes"), ExecutionRegistration::routeFrom));
        CanonicalMaterial encoded = value.canonical();
        if (!Arrays.equals(original, encoded.bytes())) {
            throw MaterialValues.invalid("noncanonical registration bytes");
        }
        if (expectedDigest != null) {
            MaterialValues.same(WireScalars.digest(expectedDigest, "expectedDigest"), encoded.digest(),
                    "registration digest");
        }
        return value;
    }

    /**
     * Pure structural joins. Current publisher, credential and qualification checks remain with their owners.
     *
     * @param release exact publication whose resource, Model, Tool and codec declarations must match
     * @throws IllegalArgumentException if the publication identity or any registered route association differs
     */
    public void validateRelease(ReleaseManifest release) {
        Objects.requireNonNull(release, "release");
        MaterialValues.same(releaseRef, release.digest(), "registration Release");
        SessionBindingResolver.Prepared.validateBindings(release, resourceBindings, modelBindings, resolvedDefaults);
        MaterialValues.same(modelRoutes.keySet(), release.modelBindings().keySet(), "Release model route coverage");
        MaterialValues.same(toolRoutes.keySet(), release.toolBindings().keySet(), "Release tool route coverage");
        for (var entry : modelRoutes.entrySet()) {
            // External providerId and Harness contribution identity deliberately have different domains.
            MaterialValues.same(entry.getValue().modelId(), release.modelBindings().get(entry.getKey()).modelId(),
                    "Release model selector");
        }
        for (var entry : toolRoutes.entrySet()) {
            ToolRoute route = entry.getValue();
            ToolBinding declared = release.toolBindings().get(entry.getKey());
            if (declared instanceof WorkspaceToolBinding workspace && route instanceof WorkspaceRoute registered) {
                MaterialValues.same(workspace.operation(), registered.operation(), "Workspace operation branch");
                MaterialValues.same(workspace.resourceSlot(), registered.resourceBindingId(), "Workspace resource slot");
                if (!(release.resourceContracts().get(workspace.resourceSlot()) instanceof WorkspaceResourceContract resource)) {
                    throw MaterialValues.invalid("Workspace resource contract");
                }
                MaterialValues.same(resource.executionDomainRef(), registered.executionDomainRef(), "Workspace execution domain");
                continue;
            }
            String slot, credential;
            if (declared instanceof ReadToolBinding read && route instanceof ReadRoute) {
                slot = read.resourceSlot();
                credential = read.credentialSlot();
            } else if (declared instanceof BusinessToolBinding write && route instanceof BusinessRoute) {
                slot = write.resourceSlot();
                credential = write.credentialSlot();
            } else if (declared instanceof PgWriteToolBinding write && route instanceof PgRefundRoute) {
                slot = write.resourceSlot();
                credential = write.credentialSlot();
            } else {
                throw MaterialValues.invalid("Release tool route branch");
            }
            ResourceBinding resource = resourceBindings.get(route.resourceBindingId());
            MaterialValues.same(slot, resource.resourceSlot(), "Release tool resource slot");
            MaterialValues.same(credential, resource.credentialSlot(), "Release tool credential slot");
        }
    }

    /**
     * Exact original CREATE projection; does not invent the Session's identity, profile or creation time.
     *
     * @param binding original Session binding whose publication, resources, models and defaults are compared
     * @throws IllegalArgumentException if the original resolved values differ from this registration
     */
    public void validateSessionBinding(SessionBinding binding) {
        Objects.requireNonNull(binding, "binding");
        MaterialValues.same(releaseRef, binding.releaseRef(), "Session Release");
        MaterialValues.same(resourceBindings, binding.resourceBindings(), "Session resources");
        MaterialValues.same(modelBindings, binding.modelBindings(), "Session models");
        MaterialValues.same(resolvedDefaults, binding.resolvedDefaults(), "Session defaults");
    }

    /**
     * Verifies a bijection to the actual deployment's Model/Tool objects. The first-party executor,
     * complete artifact and recovery contracts are additionally checked at trusted publication.
     *
     * @param deployment actual local Model and Tool bindings assembled by the trusted deployment
     * @throws IllegalArgumentException if routes are missing, ambiguous or inconsistent with effect and recovery branches
     */
    public void validateDeployment(DurableAgentDeployment deployment) {
        Objects.requireNonNull(deployment, "deployment");
        if (deployment.question().isPresent()) {
            throw MaterialValues.invalid("question registration unsupported");
        }
        if (modelRoutes.size() != deployment.models().size() || toolRoutes.size() != deployment.tools().size()) {
            throw MaterialValues.invalid("actual deployment route coverage");
        }
        Set<DurableModelBinding> matchedModels = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ModelRoute route : modelRoutes.values()) {
            DurableModelBinding found = null;
            for (DurableModelBinding actual : deployment.models()) {
                if (route.contribution().equals(actual.model().provider())
                        && route.modelId().equals(actual.model().modelId())
                        && route.runtimeImplementationRef().equals("sha256:" + actual.implementationDigest())) {
                    if (found != null) {
                        throw MaterialValues.invalid("ambiguous actual model");
                    }
                    found = actual;
                }
            }
            if (found == null || !matchedModels.add(found)) {
                throw MaterialValues.invalid("actual model route");
            }
        }
        Set<DurableToolBinding> matchedTools = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ToolRoute route : toolRoutes.values()) {
            DurableToolBinding found = null;
            for (DurableToolBinding actual : deployment.tools()) {
                if (route.contribution().equals(actual.tool().provider()) && route
                            .toolName()
                            .equals(actual.toolName())
                        && route.runtimeImplementationRef().equals("sha256:" + actual.implementationDigest())) {
                    if (found != null) {
                        throw MaterialValues.invalid("ambiguous actual tool");
                    }
                    found = actual;
                }
            }
            if (found == null || !matchedTools.add(found)) {
                throw MaterialValues.invalid("actual tool route");
            }
            var effect = found.tool().tool().effectKind();
            if (route instanceof ReadRoute && effect != EffectKind.READ_ONLY
                    || (route instanceof PgRefundRoute || route instanceof WorkspaceRoute || route instanceof BusinessRoute) && effect != EffectKind.WRITE) {
                throw MaterialValues.invalid("actual tool effect branch");
            }
            if (route instanceof BusinessRoute && (found.recoveryPlan().mode() != EffectRecoveryPlan.Mode.RECONCILE
                    || found.recoveryPlan().maxAttempts() != 1))
                throw MaterialValues.invalid("business recovery only observes the original operation");
            if (route instanceof PgRefundRoute && found.recoveryPlan().mode() != EffectRecoveryPlan.Mode.RECONCILE) {
                throw MaterialValues.invalid("actual refund recovery");
            }
            if (route instanceof WorkspaceRoute && found.recoveryPlan().mode() != EffectRecoveryPlan.Mode.RECONCILE) {
                throw MaterialValues.invalid("Workspace requires original-attempt observation");
            }
        }
    }

    /**
     * Exact route from a published Model slot to one Harness contribution and runtime implementation.
     *
     * @param contribution Harness provider identity, distinct from an external provider selector
     * @param modelId exact Model selector within that contribution
     * @param runtimeImplementationRef content identity of the runtime Model implementation
     */
    public record ModelRoute(ContributionIdentity contribution, String modelId, String runtimeImplementationRef) {
        /**
         * Validates the bounded contribution and Model selector with a canonical implementation digest.
         *
         * @param contribution original Harness provider identity
         * @param modelId nonempty Model selector of at most 256 characters
         * @param runtimeImplementationRef exact runtime implementation digest
         * @throws IllegalArgumentException if a selector, contribution field or digest is invalid
         */
        public ModelRoute {
            contribution = checked(contribution);
            modelId = MaterialValues.text(modelId, 1, 256, "modelId");
            runtimeImplementationRef = WireScalars.digest(runtimeImplementationRef, "runtimeImplementationRef");
        }

        private Map<String, Object> fields() {
            return MaterialValues.fields("contribution", contributionFields(contribution), "modelId", modelId,
                    "runtimeImplementationRef", runtimeImplementationRef);
        }

        private static ModelRoute from(RawJsonValue input) {
            Set<String> fields = Set.of("contribution", "modelId", "runtimeImplementationRef");
            var f = MaterialValues.object(input, fields);
            return new ModelRoute(contributionFrom(f.get("contribution")), MaterialValues.string(f.get("modelId")),
                    MaterialValues.string(f.get("runtimeImplementationRef")));
        }

        @Override
        public String toString() {
            return "ModelRoute[redacted]";
        }
    }

    /**
     * Closed registered Tool route; matching these retained declarations alone grants no current execution permission.
     */
    public sealed interface ToolRoute permits ReadRoute, PgRefundRoute, WorkspaceRoute, BusinessRoute {
        /** @return the closed read or exact PostgreSQL refund route discriminator */
        String kind();

        /** @return the exact visible Tool name used as this registration's route key */
        String toolName();

        /** @return the original Harness Tool provider identity */
        ContributionIdentity contribution();

        /** @return the content identity of the runtime Tool implementation */
        String runtimeImplementationRef();

        /** @return the exact key of the resolved resource used by this Tool */
        String resourceBindingId();
    }

    /**
     * Registered route for a Tool whose actual binding must declare a read-only effect.
     *
     * @param toolName exact visible Tool name
     * @param contribution original Harness Tool provider identity
     * @param runtimeImplementationRef exact runtime implementation digest
     * @param resourceBindingId key of the original resolved resource binding
     */
    public record ReadRoute(String toolName, ContributionIdentity contribution, String runtimeImplementationRef,
            String resourceBindingId) implements ToolRoute {
        /**
         * Validates route identities without resolving resources or invoking the Tool.
         *
         * @param toolName exact visible Tool name
         * @param contribution original Harness provider identity
         * @param runtimeImplementationRef exact runtime implementation digest
         * @param resourceBindingId original resolved resource binding key
         * @throws IllegalArgumentException if a route identity or contribution field is invalid
         */
        public ReadRoute {
            toolName = WireScalars.opaqueRef(toolName, "toolName");
            contribution = checked(contribution);
            runtimeImplementationRef = WireScalars.digest(runtimeImplementationRef, "runtimeImplementationRef");
            resourceBindingId = WireScalars.opaqueRef(resourceBindingId, "resourceBindingId");
        }

        @Override
        public String kind() {
            return "READ_TOOL";
        }

        @Override
        public String toString() {
            return "ReadRoute[redacted]";
        }
    }

    /**
     * Registered route for a PostgreSQL refund Tool whose actual write binding must support reconciliation.
     *
     * @param toolName exact visible Tool name
     * @param contribution original Harness Tool provider identity
     * @param runtimeImplementationRef exact runtime implementation digest
     * @param resourceBindingId key of the original resolved resource binding
     * @param operationNamespace namespace of the registered refund operation identity
     */
    public record PgRefundRoute(String toolName, ContributionIdentity contribution, String runtimeImplementationRef,
            String resourceBindingId, String operationNamespace) implements ToolRoute {
        /**
         * Validates the route and operation namespace without granting target access.
         *
         * @param toolName exact visible Tool name
         * @param contribution original Harness provider identity
         * @param runtimeImplementationRef exact runtime implementation digest
         * @param resourceBindingId original resolved resource binding key
         * @param operationNamespace original refund operation namespace
         * @throws IllegalArgumentException if a route identity, namespace or contribution field is invalid
         */
        public PgRefundRoute {
            toolName = WireScalars.opaqueRef(toolName, "toolName");
            contribution = checked(contribution);
            runtimeImplementationRef = WireScalars.digest(runtimeImplementationRef, "runtimeImplementationRef");
            resourceBindingId = WireScalars.opaqueRef(resourceBindingId, "resourceBindingId");
            operationNamespace = WireScalars.opaqueRef(operationNamespace, "operationNamespace");
        }

        @Override
        public String kind() {
            return "PG_REFUND_EXACT";
        }

        @Override
        public String toString() {
            return "PgRefundRoute[redacted]";
        }
    }

    /**
     * Registered route for a closed Workspace operation. The resource binding identity names the
     * original published resource slot; its trusted resolver derives the full Session target.
     * Recovery observes the original attempt and never promises a permanent target receipt.
     */
    public record WorkspaceRoute(String toolName, ContributionIdentity contribution, String runtimeImplementationRef,
            String resourceBindingId, WorkspaceToolBinding.Operation operation, String executionDomainRef) implements ToolRoute {
        public WorkspaceRoute {
            toolName = WireScalars.opaqueRef(toolName, "toolName");
            contribution = checked(contribution);
            runtimeImplementationRef = WireScalars.digest(runtimeImplementationRef, "runtimeImplementationRef");
            resourceBindingId = WireScalars.opaqueRef(resourceBindingId, "resourceBindingId");
            Objects.requireNonNull(operation, "operation");
            executionDomainRef = WireScalars.digest(executionDomainRef, "executionDomainRef");
        }

        @Override public String kind() { return "WORKSPACE_" + operation.name(); }
        @Override public String toString() { return "WorkspaceRoute[redacted]"; }
    }

    /** Original pinned business adapter; its target identity is resolved by the registered resource. */
    public record BusinessRoute(String toolName, ContributionIdentity contribution, String runtimeImplementationRef,
            String resourceBindingId) implements ToolRoute {
        public BusinessRoute {
            toolName = WireScalars.opaqueRef(toolName, "toolName");
            contribution = checked(contribution);
            runtimeImplementationRef = WireScalars.digest(runtimeImplementationRef, "runtimeImplementationRef");
            resourceBindingId = WireScalars.opaqueRef(resourceBindingId, "resourceBindingId");
        }
        @Override public String kind() { return PreparedBusinessOperation.KIND; }
        @Override public String toString() { return "BusinessRoute[redacted]"; }
    }

    private static Map<String, Object> routeFields(ToolRoute route) {
        Map<String, Object> fields = new LinkedHashMap<>(MaterialValues.fields("kind", route.kind(), "toolName",
                route.toolName(), "contribution", contributionFields(route.contribution()), "runtimeImplementationRef",
                route.runtimeImplementationRef(), "resourceBindingId", route.resourceBindingId()));
        if (route instanceof PgRefundRoute refund) {
            fields.put("operationNamespace", refund.operationNamespace());
        }
        if (route instanceof WorkspaceRoute workspace) {
            fields.put("executionDomainRef", workspace.executionDomainRef());
        }
        return fields;
    }

    private static ToolRoute routeFrom(RawJsonValue input) {
        String kind = MaterialValues.discriminator(input, "kind");
        Set<String> fields = switch (kind) {
            case "READ_TOOL", "BUSINESS_QUERYABLE_WRITE" -> Set.of("kind", "toolName", "contribution", "runtimeImplementationRef",
                    "resourceBindingId");
            case "PG_REFUND_EXACT" -> Set.of("kind", "toolName", "contribution", "runtimeImplementationRef",
                    "resourceBindingId", "operationNamespace");
            case "WORKSPACE_MUTATION", "WORKSPACE_COMMAND" -> Set.of("kind", "toolName", "contribution",
                    "runtimeImplementationRef", "resourceBindingId", "executionDomainRef");
            default -> throw MaterialValues.invalid("tool route kind");
        };
        var f = MaterialValues.object(input, fields);
        String name = MaterialValues.string(f.get("toolName"));
        ContributionIdentity contribution = contributionFrom(f.get("contribution"));
        String implementation = MaterialValues.string(f.get("runtimeImplementationRef"));
        String resource = MaterialValues.string(f.get("resourceBindingId"));
        return switch (kind) {
            case "READ_TOOL" -> new ReadRoute(name, contribution, implementation, resource);
            case "BUSINESS_QUERYABLE_WRITE" -> new BusinessRoute(name, contribution, implementation, resource);
            case "PG_REFUND_EXACT" -> new PgRefundRoute(name, contribution, implementation, resource,
                    MaterialValues.string(f.get("operationNamespace")));
            case "WORKSPACE_MUTATION", "WORKSPACE_COMMAND" -> new WorkspaceRoute(name, contribution, implementation,
                    resource, kind.equals("WORKSPACE_MUTATION") ? WorkspaceToolBinding.Operation.MUTATION
                            : WorkspaceToolBinding.Operation.COMMAND, MaterialValues.string(f.get("executionDomainRef")));
            default -> throw MaterialValues.invalid("tool route kind");
        };
    }

    private static ContributionIdentity checked(ContributionIdentity contribution) {
        Objects.requireNonNull(contribution, "contribution");
        WireScalars.unicode(contribution.id(), "contribution.id", 256);
        WireScalars.unicode(contribution.revision(), "contribution.revision", 256);
        return contribution;
    }

    private static Map<String, Object> contributionFields(ContributionIdentity contribution) {
        return MaterialValues.fields("id", contribution.id(), "revision", contribution.revision(), "artifactDigest",
                contribution
                    .artifactDigest()
                    .map(value -> "sha256:" + value));
    }

    private static ContributionIdentity contributionFrom(RawJsonValue input) {
        var f = MaterialValues.object(input, Set.of("id", "revision", "artifactDigest"), Set.of("id", "revision"));
        Optional<String> artifact = f.has("artifactDigest")
                ? Optional.of(WireScalars
            .digest(MaterialValues.string(f.get("artifactDigest")), "artifactDigest")
            .substring(7))
                : Optional.empty();
        return new ContributionIdentity(MaterialValues.string(f.get("id")), MaterialValues.string(f.get("revision")),
                artifact);
    }

    @Override
    public String toString() {
        return "ExecutionRegistration[redacted]";
    }
}
