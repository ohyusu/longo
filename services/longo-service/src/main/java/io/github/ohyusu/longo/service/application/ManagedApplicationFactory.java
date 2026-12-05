package io.github.ohyusu.longo.service.application;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import io.github.ohyusu.longo.durable.material.TargetResource;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelAttemptPolicy;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.business.ManagedBusinessAdapter;
import io.github.ohyusu.longo.durable.business.BusinessOperation;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.net.URI;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * An explicitly installed application author for bounded READs and approved original-receipt business writes.
 *
 * <p>The factory is application code in the complete deployment classpath, not a sandbox or a
 * remotely loadable plugin. Publication retains its exact artifact, original definition bytes and
 * declarations. The factory must not perform I/O in {@link #describe(byte[])}. Opening may resolve
 * only declared credentials; it must clean up partially opened resources if it throws. A returned
 * instance transfers ownership of its explicitly supplied cleanup action to the caller.</p>
 *
 * <p>Local applications continue to use Agent and AgentHarness directly. A shared business class
 * need not depend on this service interface.</p>
 */
public interface ManagedApplicationFactory {
    /** Maximum original application definition bytes accepted by this author. */
    int MAX_DEFINITION_BYTES = 1_048_576;

    /** @return the application's versioned, stable definition schema identifier */
    String definitionSchema();

    /**
     * Decodes original bytes without network, credentials, live model creation or business actions.
     * @param originalDefinition exact application-owned bytes, defensively copied by the caller
     * @return complete immutable declaration of the application's READ and business WRITE behavior
     */
    Description describe(byte[] originalDefinition);

    /**
     * Opens actual model/tool handles from the original definition after publication validation.
     * The factory cleans up on failure before returning; the caller owns a successful Instance.
     * @param originalDefinition original published bytes
     * @param credentials current host resolver restricted to this Release's declared references
     * @return actual executable Agent and its explicit resource owner
     */
    Instance open(byte[] originalDefinition, Credentials credentials);

    /**
     * Optional static accounting declaration for explicit Summary publication. This method has the
     * same no-I/O contract as describe. Runtime handles, stores, executors and credentials are absent.
     */
    default Optional<ManagedModel> managedModel(byte[] originalDefinition) { return Optional.empty(); }

    /** Exact immutable accounting/recovery behavior; the cost implementation is pinned by the original factory artifact. */
    record ManagedModel(ModelAttemptPolicy policy,EffectRecoveryPlan recoveryPlan,String costPolicyId) {
        public ManagedModel {
            Objects.requireNonNull(policy);Objects.requireNonNull(recoveryPlan);
            costPolicyId=WireScalars.opaqueRef(costPolicyId,"costPolicyId");
            if(recoveryPlan.mode()!=EffectRecoveryPlan.Mode.RECONCILE||recoveryPlan.maxAttempts()!=1)throw invalid();
        }
    }

    /** Current host secret resolution. No secret value is serialized into a Release. */
    @FunctionalInterface
    interface Credentials {
        /** @param reference exact declared logical reference @return current secret */
        String resolve(Credential reference);
    }

    /**
     * Non-secret logical credential identity.
     * @param authorityId credential authority
     * @param logicalId application-visible logical key
     */
    record Credential(String authorityId, String logicalId) {
        public Credential {
            authorityId = WireScalars.opaqueRef(authorityId, "authorityId");
            logicalId = WireScalars.opaqueRef(logicalId, "logicalId");
        }
        @Override public String toString() { return "Credential[redacted]"; }
    }

    /**
     * Exact model declaration. providerId is the trusted factory's protocol declaration, distinct
     * from the Harness contribution identity; runtimeId and implementation are checked against the
     * actual AgentModel. Endpoint construction remains the trusted factory's responsibility.
     * @param providerId external provider protocol identity
     * @param runtimeId exact AgentModel.id()
     * @param providerModelId provider's own selected model name
     * @param implementation actual model implementation class in the frozen classpath
     * @param endpoint exact non-secret base endpoint
     * @param endpointAuthorityId endpoint authority
     * @param accountId logical provider account
     * @param credential non-secret secret-resolution reference
     * @param responseWindow finite per-dispatch response window
     * @param capabilities exact model capability declaration
     */
    record Model(String providerId, String runtimeId, String providerModelId,
            Class<? extends AgentModel> implementation, URI endpoint, String endpointAuthorityId,
            String accountId, Credential credential, Duration responseWindow, ModelCapabilities capabilities) {
        public Model {
            providerId = WireScalars.opaqueRef(providerId, "providerId");
            runtimeId = ApiValues.requireText(runtimeId, "runtimeId", 256);
            providerModelId = ApiValues.requireText(providerModelId, "providerModelId", 256);
            Objects.requireNonNull(implementation);
            Objects.requireNonNull(endpoint);
            if (!Set.of("http", "https").contains(endpoint.getScheme()) || endpoint.getHost() == null
                    || endpoint.getRawUserInfo() != null || endpoint.getRawQuery() != null
                    || endpoint.getRawFragment() != null) throw invalid();
            endpointAuthorityId = WireScalars.opaqueRef(endpointAuthorityId, "endpointAuthorityId");
            accountId = WireScalars.opaqueRef(accountId, "accountId");
            Objects.requireNonNull(credential);
            responseWindow = window(responseWindow);
            Objects.requireNonNull(capabilities);
        }
        @Override public String toString() { return "Model[redacted]"; }
    }

    /**
     * One explicitly published resource. Without onlineTarget its complete contents must be
     * in the immutable definition. An online target declares a bounded external resource;
     * the declaration contains no live data or authorization grant.
     * @param id exact published resource slot
     * @param description non-secret business description
     * @param onlineTarget exact external target, or empty for published-definition content
     */
    record Resource(String id, String description, Optional<OnlineResource> onlineTarget) {
        /** Declares complete immutable definition content. */
        public Resource(String id, String description) { this(id, description, Optional.empty()); }
        public Resource {
            id = WireScalars.opaqueRef(id, "resourceId");
            description = ApiValues.requireText(description, "resourceDescription", 4096);
            onlineTarget = Objects.requireNonNull(onlineTarget);
        }
        /** Declares an exact online resource; this does not grant access to it. */
        public static Resource online(String id, String description, OnlineResource target) {
            return new Resource(id, description, Optional.of(Objects.requireNonNull(target)));
        }
    }

    /**
     * Fixed business resource within the Host-bound tenant/application. Input arguments cannot
     * change this target. Row filtering inside the resource remains with the enterprise API,
     * using the trusted actor received by OnlineReader, never a model-supplied actor or tenant.
     * @param kind explicit business kind, such as REPORT or KNOWLEDGE_BASE
     * @param authorityId authority serving the live resource
     * @param accountId exact business account
     * @param namespace exact resource namespace
     * @param resourceId exact bounded business resource
     * @param credential declared logical credential, resolved by the Host without publication of secrets
     */
    record OnlineResource(String kind, String authorityId, String accountId, String namespace,
            String resourceId, Credential credential) {
        public OnlineResource {
            kind = WireScalars.opaqueRef(kind, "kind");
            authorityId = WireScalars.opaqueRef(authorityId, "authorityId");
            accountId = WireScalars.opaqueRef(accountId, "accountId");
            namespace = WireScalars.opaqueRef(namespace, "namespace");
            resourceId = WireScalars.opaqueRef(resourceId, "resourceId");
            Objects.requireNonNull(credential);
        }
    }

    /** Trusted identity and original invocation, supplied only after native/source joins. */
    record OnlineReadRequest(IntentActor actor, String ownerBindingRef, TurnRef turnRef,
            TargetResource resource, ToolInvocation invocation) {
        public OnlineReadRequest {
            Objects.requireNonNull(actor); Objects.requireNonNull(turnRef);
            ownerBindingRef = WireScalars.digest(ownerBindingRef, "ownerBindingRef");
            Objects.requireNonNull(resource); Objects.requireNonNull(invocation);
        }
        @Override public String toString() { return "OnlineReadRequest[redacted]"; }
    }

    /** Borrowed bounded business READ adapter. It cannot authorize its own invocation. */
    @FunctionalInterface
    interface OnlineReader {
        /**
         * Reads the exact bound resource using the authenticated actor. Honor the absolute deadline;
         * do not route by request metadata or replace the target with an input argument.
         * @param request trusted source identity plus original validated tool input
         * @param execution actual deadline and cooperative cancellation
         * @return the observed result; its later adoption is a separate current-authority decision
         */
        ToolResult read(OnlineReadRequest request, ToolExecutionContext execution);
    }

    /**
     * Constructs the provider-visible declaration for an online reader. Direct handler invocation
     * refuses: only the Managed runtime can supply its original authenticated source identity.
     * @param declaration exact READ tool declaration
     * @return executable declaration requiring an explicit Instance online reader
     */
    static Tool onlineTool(ReadTool declaration) {
        Objects.requireNonNull(declaration);
        return new Tool(declaration.spec(), EffectKind.READ_ONLY, declaration.timeout(),
                (invocation, context) -> { throw new IllegalStateException("Online READ requires original Managed authority"); });
    }

    /**
     * One explicitly bound JSON-input READ tool. Its executable implementation is attributed to the
     * trusted application factory's complete artifact, never a generated handler-lambda class.
     * @param spec exact provider-visible declaration, including descriptions and schemas
     * @param timeout cooperative execution window
     * @param resourceId declared static content or exact bounded online resource slot
     */
    record ReadTool(ToolSpec spec, Duration timeout, String resourceId) {
        public ReadTool {
            Objects.requireNonNull(spec);
            if (!(spec.inputContract() instanceof ToolInputContract.JsonSchema)
                    || spec.outputJsonSchema().isEmpty()) throw invalid();
            timeout = window(timeout);
            resourceId = WireScalars.opaqueRef(resourceId, "resourceId");
        }
    }

    /**
     * Explicit WRITE declaration for one fixed online resource and permanent receipt namespace.
     * Its adapter must atomically bind the business mutation and original receipt at the target.
     */
    record BusinessWrite(ToolSpec spec, Duration timeout, String resourceId, String businessScope,
            Class<? extends ManagedBusinessAdapter> implementation) {
        public BusinessWrite {
            Objects.requireNonNull(spec);
            if (!(spec.inputContract() instanceof ToolInputContract.JsonSchema) || spec.outputJsonSchema().isEmpty()) throw invalid();
            timeout = window(timeout);
            resourceId = WireScalars.opaqueRef(resourceId, "resourceId");
            businessScope = new BusinessOperation(businessScope, resourceId, "validation", "0".repeat(64)).scope();
            Objects.requireNonNull(implementation);
        }
    }

    /** A provider-visible declaration only; a direct handler call cannot bypass Managed approval and authority. */
    static Tool businessTool(BusinessWrite declaration) {
        Objects.requireNonNull(declaration);
        return new Tool(declaration.spec(), EffectKind.WRITE, declaration.timeout(),
                (invocation, context) -> { throw new IllegalStateException("Business WRITE requires original Managed approval"); });
    }

    /**
     * Complete static Agent behavior and application resource declaration.
     * READ tools retain their declared order, followed by businessWrites in their declared order.
     * Dynamic contributors, questions and tool-driven run completion require separate explicit contracts.
     * @param agentId stable agent identifier
     * @param version application definition version
     * @param instructions exact instructions
     * @param model exact model declaration
     * @param tools tools in original provider-visible order
     * @param resources exact static-content or online resource declarations
     * @param modelOptions exact provider-neutral options
     * @param metadata non-authoritative annotations, also retained without loss
     * @param outputSchema optional exact final-output contract
     * @param businessWrites approved business WRITE declarations in their original provider-visible order
     */
    record Description(String agentId, String version, String instructions, Model model,
            List<ReadTool> tools, List<Resource> resources, Map<String, Object> modelOptions,
            Map<String, String> metadata, Optional<JsonOutputSchema> outputSchema, List<BusinessWrite> businessWrites) {
        /** A READ-only declaration uses the same author and lifecycle. */
        public Description(String agentId, String version, String instructions, Model model,
                List<ReadTool> tools, List<Resource> resources, Map<String, Object> modelOptions,
                Map<String, String> metadata, Optional<JsonOutputSchema> outputSchema) {
            this(agentId, version, instructions, model, tools, resources, modelOptions, metadata, outputSchema, List.of());
        }
        public Description {
            agentId = ApiValues.requireText(agentId, "agentId", 160);
            version = ApiValues.requireText(version, "version", 128);
            instructions = ApiValues.requireContent(instructions, "instructions", 1_048_576);
            if (instructions.isBlank()) {
                throw new IllegalArgumentException("instructions must not be blank");
            }
            Objects.requireNonNull(model);
            tools = List.copyOf(tools);
            businessWrites = List.copyOf(businessWrites);
            resources = List.copyOf(resources);
            if (tools.size() + businessWrites.size() == 0 || tools.size() + businessWrites.size() > 16 || resources.isEmpty() || resources.size() > 16
                    || !model.capabilities().toolCalling()) throw invalid();
            Set<String> resourceIds = new HashSet<>(), toolIds = new HashSet<>();
            for (Resource resource : resources) if (!resourceIds.add(resource.id())) throw invalid();
            Set<String> usedResources = new HashSet<>();
            for (ReadTool tool : tools) {
                if (!toolIds.add(tool.spec().name()) || !resourceIds.contains(tool.resourceId())) throw invalid();
                usedResources.add(tool.resourceId());
            }
            Set<String> readResources = Set.copyOf(usedResources);
            Map<String, String> businessScopes = new java.util.HashMap<>();
            for (BusinessWrite write : businessWrites) {
                if (!toolIds.add(write.spec().name()) || !resourceIds.contains(write.resourceId())
                        || readResources.contains(write.resourceId())) throw invalid();
                Resource target = resources.stream().filter(value -> value.id().equals(write.resourceId())).findFirst().orElseThrow();
                if (target.onlineTarget().isEmpty()) throw invalid();
                String old = businessScopes.putIfAbsent(write.resourceId(), write.businessScope());
                if (old != null && !old.equals(write.businessScope())) throw invalid();
                usedResources.add(write.resourceId());
            }
            if (!usedResources.equals(resourceIds)) throw invalid();
            modelOptions = ApiValues.immutableOptions(modelOptions, "modelOptions");
            metadata = ApiValues.immutableStringMap(metadata, "metadata");
            outputSchema = Objects.requireNonNull(outputSchema);
            if (outputSchema.isPresent() && !model.capabilities().structuredOutput()) throw invalid();
        }
        @Override public String toString() { return "Description[redacted]"; }
    }

    /** Actual executable handles and one explicit, idempotent cleanup owner. */
    final class Instance implements AutoCloseable {
        private final Agent agent;
        private final AutoCloseable resources;
        private final Optional<DurableModelBinding> modelBinding;
        private final Map<String, OnlineReader> onlineReaders;
        private final Map<String, ManagedBusinessAdapter> businessAdapters;
        private boolean closeStarted;
        private boolean closeFinished;
        private Throwable closeFailure;
        /** @param agent actual executable agent @param resources owned resources, closed at most once */
        public Instance(Agent agent, AutoCloseable resources) {
            this(agent,resources,Optional.empty(),Map.of());
        }
        /** Retains the exact trusted factory execution binding, including its original executor and reader. */
        public Instance(Agent agent,AutoCloseable resources,DurableModelBinding modelBinding){
            this(agent,resources,Optional.of(Objects.requireNonNull(modelBinding)),Map.of());
        }
        /** Binds actual business READ adapters by their exact published tool names. */
        public Instance(Agent agent, AutoCloseable resources, Map<String, OnlineReader> onlineReaders) {
            this(agent, resources, Optional.empty(), onlineReaders);
        }
        /** Binds explicit model accounting and the same exact online READ adapters. */
        public Instance(Agent agent, AutoCloseable resources, DurableModelBinding modelBinding,
                Map<String, OnlineReader> onlineReaders) {
            this(agent, resources, Optional.of(Objects.requireNonNull(modelBinding)), onlineReaders);
        }
        /** Actual original adapters; keys must exactly cover the published business WRITE names. */
        public Instance(Agent agent, AutoCloseable resources, Map<String, OnlineReader> onlineReaders,
                Map<String, ManagedBusinessAdapter> businessAdapters) {
            this(agent, resources, Optional.empty(), onlineReaders, businessAdapters);
        }
        private Instance(Agent agent,AutoCloseable resources,Optional<DurableModelBinding> modelBinding,
                Map<String, OnlineReader> onlineReaders) {
            this(agent, resources, modelBinding, onlineReaders, Map.of());
        }
        private Instance(Agent agent,AutoCloseable resources,Optional<DurableModelBinding> modelBinding,
                Map<String, OnlineReader> onlineReaders, Map<String, ManagedBusinessAdapter> businessAdapters){
            this.agent = Objects.requireNonNull(agent);
            this.resources = Objects.requireNonNull(resources);
            this.modelBinding=Objects.requireNonNull(modelBinding);
            this.onlineReaders=Map.copyOf(Objects.requireNonNull(onlineReaders));
            this.businessAdapters=Map.copyOf(Objects.requireNonNull(businessAdapters));
            if (this.onlineReaders.size()+this.businessAdapters.size()>16) throw invalid();
        }
        /** @return an original binding only for the explicitly declared Managed accounting path */
        public Optional<DurableModelBinding> modelBinding(){return modelBinding;}
        /** @return immutable borrowed readers; publication verifies exact declared coverage */
        public Map<String, OnlineReader> onlineReaders() { return onlineReaders; }
        /** @return frozen adapter instances; callbacks cannot be replaced by later factory opens */
        public Map<String, ManagedBusinessAdapter> businessAdapters() { return businessAdapters; }
        /** @return the actual Agent; borrowed model/tool handles remain owned through this Instance */
        public Agent agent() { return agent; }
        /**
         * Releases owned resources once and preserves the outcome for concurrent or later callers.
         * A cleanup callback cannot recursively confirm its own completion.
         * Does not independently close an owning service.
         */
        @Override public synchronized void close() throws Exception {
            if (closeStarted) {
                if (!closeFinished) throw new IllegalStateException("Application resource cleanup is already in progress");
                if (closeFailure != null) {
                    throw new IllegalStateException("Application resource cleanup was not confirmed", closeFailure);
                }
                return;
            }
            closeStarted = true;
            try {
                resources.close();
            } catch (Exception | Error failure) {
                closeFailure = failure;
                throw failure;
            } finally {
                closeFinished = true;
            }
        }
        @Override public String toString() { return "Instance[redacted]"; }
    }

    private static Duration window(Duration value) {
        Objects.requireNonNull(value);
        if (value.isNegative() || value.isZero() || value.compareTo(Duration.ofHours(1)) > 0
                || value.toMillis() == 0 || !value.equals(Duration.ofMillis(value.toMillis()))) throw invalid();
        return value;
    }
    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("Invalid Managed application declaration");
    }
}
