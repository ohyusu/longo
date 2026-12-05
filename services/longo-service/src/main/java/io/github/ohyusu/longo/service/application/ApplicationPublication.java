package io.github.ohyusu.longo.service.application;

import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.durable.model.ManagedAccountedModels;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.skill.*;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.durable.child.DurableChildCollectBinding;
import io.github.ohyusu.longo.durable.session.EffectDisclosure;
import io.github.ohyusu.longo.durable.postgres.ManagedExecutionHost;
import io.github.ohyusu.longo.durable.postgres.ManagedBusinessBinding;
import io.github.ohyusu.longo.durable.postgres.PostgresManagedBusinessRuntime;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.protocol.json.RawJsonValue;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.ManagedServiceMain;
import io.github.ohyusu.longo.service.PublishedRelease;
import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import io.github.ohyusu.longo.service.application.release.PreparedRelease;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import tools.jackson.databind.json.JsonMapper;
import static io.github.ohyusu.longo.service.application.ManagedApplicationFactory.*;

/** Internal material construction; the public factory never receives these recovery objects. */
final class ApplicationPublication {
    static final String DEFINITION = "cfa.managed-read-definition/v1";
    static final String MANAGED_DEFINITION = "cfa.managed-read-definition/v2";
    static final String CHILD_DEFINITION = "cfa.managed-read-definition/v3";
    static final String CHILD_CREDENTIAL = "child-delivery-slot";
    static final String MODEL = "primary-model";
    static final String MODEL_CREDENTIAL = "model-slot";
    private final OrderedRuntimeArtifacts actual;
    private final ManagedApplicationFactory factory;
    private final Description description;
    private final Optional<SkillPublicationInputs> skills;
    private final boolean contextGraph;
    private final boolean childGraph;
    private final Optional<ManagedModel> managedModel;
    private final Map<String, byte[]> closure = new TreeMap<>();
    private final Map<String, CodecDescriptor> codecs = new TreeMap<>();
    private final Map<String, String> resourceCredentials = new TreeMap<>();

    private ApplicationPublication(ManagedApplicationFactory factory, Description description,
            OrderedRuntimeArtifacts actual, Optional<SkillPublicationInputs> skills, boolean contextGraph,Optional<ManagedModel> managedModel) {
        this(factory,description,actual,skills,contextGraph,false,managedModel);
    }

    private ApplicationPublication(ManagedApplicationFactory factory, Description description,
            OrderedRuntimeArtifacts actual, Optional<SkillPublicationInputs> skills, boolean contextGraph,boolean childGraph,Optional<ManagedModel> managedModel) {
        this.contextGraph = contextGraph;
        if (!description.businessWrites().isEmpty() && (contextGraph || childGraph || skills.isPresent() || managedModel.isPresent()))
            throw new IllegalArgumentException("Business operations require the explicit business Session profile");
        this.childGraph = childGraph;
        if(childGraph){requireChildDescription(description);if(contextGraph||skills.isPresent()||managedModel.isPresent())throw invalid();}
        this.managedModel=Objects.requireNonNull(managedModel);
        if(managedModel.isPresent()&&(!contextGraph||!managedModel.orElseThrow().policy().responseWindow().equals(description.model().responseWindow())))throw invalid();
        this.skills = Objects.requireNonNull(skills);
        this.factory = factory;
        this.description = description;
        this.actual = actual;
        closure.putAll(actual.closure());
        int index = 0;
        for (Resource resource : description.resources().stream().sorted(Comparator.comparing(Resource::id)).toList())
            resourceCredentials.put(resource.id(), "resource-" + index++);
    }

    static PreparedRelease prepare(ManagedApplicationFactory factory, byte[] definition,
            OrderedRuntimeArtifacts actual) {
        byte[] original = original(definition);
        Description description = describe(factory, original);
        return new ApplicationPublication(factory, description, actual, Optional.empty(), false,managed(factory,original,false)).author(original);
    }

    static PreparedRelease prepare(ManagedApplicationFactory factory, byte[] definition,
            OrderedRuntimeArtifacts actual, SkillPublicationInputs skills) {
        byte[] original = original(definition);
        return new ApplicationPublication(factory, describe(factory, original), actual, Optional.of(skills), false,managed(factory,original,false)).author(original);
    }

    static PreparedRelease prepareContext(ManagedApplicationFactory factory, byte[] definition,
            OrderedRuntimeArtifacts actual, Optional<SkillPublicationInputs> skills) {
        byte[] original = original(definition);
        return new ApplicationPublication(factory, describe(factory, original), actual, skills, true,managed(factory,original,false)).author(original);
    }

    static PreparedRelease prepareSummary(ManagedApplicationFactory factory,byte[] definition,
            OrderedRuntimeArtifacts actual,Optional<SkillPublicationInputs> skills){
        byte[] original=original(definition);
        return new ApplicationPublication(factory,describe(factory,original),actual,skills,true,managed(factory,original,true)).author(original);
    }
    static PreparedRelease prepareChildren(ManagedApplicationFactory factory,byte[] definition,OrderedRuntimeArtifacts actual){
        byte[] original=original(definition);
        return new ApplicationPublication(factory,describe(factory,original),actual,Optional.empty(),false,true,managed(factory,original,false)).author(original);
    }
    private static Optional<ManagedModel> managed(ManagedApplicationFactory factory,byte[] original,boolean required){
        Optional<ManagedModel> result=Objects.requireNonNull(factory.managedModel(original.clone()));
        if(result.isPresent()!=required)throw invalid();return result;
    }
    private static boolean isManaged(PreparedRelease release){return MANAGED_DEFINITION.equals(release.manifest().definition().schemaId());}
    private static boolean childrenGraph(PreparedRelease release){return CHILD_DEFINITION.equals(release.manifest().definition().schemaId());}

    static PreparedRelease recreate(PreparedRelease prepared, ManagedApplicationFactory factory,
            OrderedRuntimeArtifacts actual) {
        byte[] original = definition(prepared, factory);
        return new ApplicationPublication(factory, describe(factory, original), actual, skills(prepared),
                contextGraph(prepared),childrenGraph(prepared),managed(factory,original,isManaged(prepared))).author(original);
    }

    private static boolean contextGraph(PreparedRelease prepared) {
        SchemaContent original = prepared.manifest().runtimeContract().processDefinition();
        if (!"compileflow.tbbpm.xml".equals(original.schemaId()) || original.schemaRevision() != 1
                || !"tbbpm".equals(original.codecId())) throw invalid();
        byte[] retained = prepared.contentBytes(original.content().digest());
        if(childrenGraph(prepared)){if(!Arrays.equals(retained,processBytes(false,true)))throw invalid();return false;}
        if (Arrays.equals(retained, processBytes(false))) return false;
        if (Arrays.equals(retained, processBytes(true))) return true;
        throw invalid();
    }

    private static byte[] processBytes(boolean contextGraph) {
        return processBytes(contextGraph,false);
    }
    private static byte[] processBytes(boolean contextGraph,boolean childGraph) {
        String resource = childGraph || contextGraph ? "META-INF/longo/processes/durable-agent-managed-v1.tbbpm.xml"
                : "META-INF/longo/processes/durable-agent.tbbpm.xml";
        try (var input = DurableAgentProcess.class.getClassLoader().getResourceAsStream(resource)) {
            if (input == null) throw invalid();
            return input.readAllBytes();
        } catch (IOException failure) { throw new IllegalStateException("Bundled process is unavailable"); }
    }

    static Optional<SkillPublicationInputs> skills(PreparedRelease release) {
        return release.manifest().policies().skillMaterials().isPresent()
                ? Optional.of(SkillPublicationInputs.read(release.manifest(), release.closure())) : Optional.empty();
    }

    static byte[] definition(PreparedRelease release, ManagedApplicationFactory factory) {
        String schema=release.manifest().definition().schemaId();
        if (!DEFINITION.equals(schema)&&!MANAGED_DEFINITION.equals(schema)&&!CHILD_DEFINITION.equals(schema)) throw invalid();
        Map<String, RawJsonValue> fields = StrictJsonReader.read(release.definitionBytes(), 4_194_304).root().members();
        Set<String> required=childrenGraph(release)?Set.of("schema","applicationSchema","applicationBytes","factory","description","controllers")
                :isManaged(release)?Set.of("schema","applicationSchema","applicationBytes","factory","description","managedModel")
                :Set.of("schema","applicationSchema","applicationBytes","factory","description");
        if (!fields.keySet().equals(required)
                || !schema.equals(string(fields.get("schema")))
                || !factory.definitionSchema().equals(string(fields.get("applicationSchema")))) throw invalid();
        if(childrenGraph(release)&&(!(fields.get("controllers") instanceof RawJsonValue.ArrayValue controllers)
                ||controllers.elements().size()!=1||!"CHILD".equals(string(controllers.elements().get(0)))))throw invalid();
        String base64 = string(fields.get("applicationBytes"));
        byte[] decoded = Base64.getDecoder().decode(base64);
        if (!Base64.getEncoder().encodeToString(decoded).equals(base64)) throw invalid();
        return original(decoded);
    }

    private PreparedRelease author(byte[] original) {
        String definitionSchema=childGraph?CHILD_DEFINITION:managedModel.isPresent()?MANAGED_DEFINITION:DEFINITION;
        Map<String,Object> definitionValue=new TreeMap<>(Map.of("schema",definitionSchema,"applicationSchema",factory.definitionSchema(),
                "applicationBytes",Base64.getEncoder().encodeToString(original),"factory",implementationValue(factory.getClass()),"description",declaration(description)));
        managedModel.ifPresent(value->definitionValue.put("managedModel",managedDeclaration(value)));
        if(childGraph)definitionValue.put("controllers",List.of("CHILD"));
        SchemaContent definition=material("application",definitionSchema,json(definitionValue),"application/json");
        SchemaContent environment = contract("environment", Map.of("databaseContract", "DEDICATED_SOURCE_POSTGRESQL",
                "resource", hasOnline(description)?"EXPLICIT_CURRENT_ONLINE_RESOURCE":childGraph?"PUBLISHED_DEFINITION_AND_CURRENT_CHILD_AUTHORITY":"IMMUTABLE_PUBLISHED_DEFINITION", "qualification", skills.isPresent() || !description.businessWrites().isEmpty() ? "EXTERNAL_CURRENT_QUALIFICATION_REQUIRED" : "CONTROLLED_PREVIEW_NOT_PRODUCTION"));
        SchemaContent defaults = contract("defaults", Map.of("harness", "AgentHarness.default", "modelBinding", MODEL,
                "resources", resourceIds()));
        var m = description.model();
        ModelBinding model = new ModelBinding(impl(m.implementation(), "cfa.agent-model.v1"), m.providerId(), m.runtimeId(),
                contract("model-capability", Map.of("toolCalling", m.capabilities().toolCalling(),
                        "structuredOutput", m.capabilities().structuredOutput())),
                contract("model-options", Map.of("agentOptionsJson", optionsJson(description.modelOptions()),
                        "providerModelId", m.providerModelId(), "responseWindowMillis", Long.toString(m.responseWindow().toMillis()))),
                contract("model-endpoint", Map.of("endpointUri", m.endpoint().toASCIIString(),
                        "endpointAuthorityId", m.endpointAuthorityId(), "accountId", m.accountId())), MODEL_CREDENTIAL,
                contract("model-recovery", managedModel.<Map<String,?>>map(value->Map.of("kind","MANAGED_ACCOUNTED",
                        "execution",managedDeclaration(value),"factory",managedFactoryIdentity())).orElseGet(()->Map.of("kind", "MANUAL", "automaticAttempts", "1"))),
                contract("model-cost", managedModel.<Map<String,?>>map(value->Map.of("providerSpendAuthority","ORIGINAL_RUN_MODEL_ATTEMPT_STORE",
                        "reportedUsageGate","cfa.model-run-budget/1","logicalResult","cfa.model-logical-result/1","costPolicyId",value.costPolicyId(),
                        "costImplementation",implementationValue(factory.getClass()))).orElseGet(()->Map.of("providerSpendAuthority", "EXTERNAL_PROVIDER_ACCOUNT",
                        "providerTokenBudget", "NOT_IMPLEMENTED_BY_THIS_READ_AUTHOR"))));
        Map<String, CredentialSlot> credentials = new TreeMap<>();
        credentials.put(MODEL_CREDENTIAL, new CredentialSlot(contract("model-credential", Map.of("kind", "HOST_RESOLVED_SECRET",
                "authorityId", m.credential().authorityId(), "logicalId", m.credential().logicalId())),
                m.providerId(), List.of(CredentialSlot.RequiredActions.MODEL_INFER)));
        Map<String, ResourceContract> resources = new TreeMap<>();
        int index = 0;
        for (Resource resource : description.resources().stream().sorted(Comparator.comparing(Resource::id)).toList()) {
            String slot = resourceCredentials.get(resource.id());
            var write = description.businessWrites().stream().filter(value -> value.resourceId().equals(resource.id())).findFirst();
            if (write.isPresent()) {
                OnlineResource target = resource.onlineTarget().orElseThrow();
                credentials.put(slot, new CredentialSlot(contract("resource-credential-" + index,
                        Map.of("kind", "HOST_RESOLVED_SECRET", "authorityId", target.credential().authorityId(),
                                "logicalId", target.credential().logicalId(), "access", "APPROVED_BUSINESS_WRITE_AND_ORIGINAL_RECEIPT")),
                        target.authorityId(), List.of(CredentialSlot.RequiredActions.TARGET_EXECUTE, CredentialSlot.RequiredActions.TARGET_RECONCILE)));
                resources.put(resource.id(), new BusinessResourceContract(impl(factory.getClass(), "cfa.managed-business-resource.v1"),
                        material("resource-" + index++, "cfa.business-resource/1",
                                json(Map.of("kind", "FIXED_BUSINESS_RECEIPT_TARGET", "target", onlineDeclaration(target),
                                        "resourceId", resource.id(), "description", resource.description(),
                                        "businessScope", write.orElseThrow().businessScope())), "application/json"),
                        slot, target.kind(), target.resourceId(), write.orElseThrow().businessScope()));
            } else if (resource.onlineTarget().isPresent()) {
                OnlineResource target = resource.onlineTarget().orElseThrow();
                credentials.put(slot, new CredentialSlot(contract("resource-credential-" + index,
                        Map.of("kind", "HOST_RESOLVED_SECRET", "authorityId", target.credential().authorityId(),
                                "logicalId", target.credential().logicalId(), "access", "CURRENT_BOUND_RESOURCE_READ")),
                        target.authorityId(), List.of(CredentialSlot.RequiredActions.READ_RESOURCE)));
                resources.put(resource.id(), new ReadResourceContract(impl(factory.getClass(), "cfa.managed-online-read-factory.v1"),
                        material("resource-" + index++, ManagedExecutionHost.ONLINE_READ_RESOURCE_SCHEMA,
                                json(Map.of("kind", "CURRENT_BOUND_ONLINE_RESOURCE", "target", onlineDeclaration(target),
                                        "resourceId", resource.id(), "description", resource.description(),
                                        "disclosure", "CURRENT_EXACT_TARGET_RESOURCE", "adoption", "CURRENT_RESOURCE_ACCESS")),
                                "application/json"), slot));
            } else {
                credentials.put(slot, new CredentialSlot(contract("resource-credential-" + index,
                        Map.of("kind", "RETAINED_RELEASE_CONTENT_NO_SECRET", "access", "CURRENT_SESSION_OWNER_READ")),
                        "published-definition", List.of(CredentialSlot.RequiredActions.READ_RESOURCE)));
                resources.put(resource.id(), new ReadResourceContract(impl(factory.getClass(), "cfa.managed-read-factory.v1"),
                        contract("resource-" + index++, Map.of("kind", "IMMUTABLE_PUBLISHED_DEFINITION",
                                "definitionRef", definition.content().digest(), "resourceId", resource.id(),
                                "description", resource.description(), "disclosure", "COMPLETE_RESOURCE_TO_CURRENT_SESSION_OWNER")), slot));
            }
        }
        Map<String, ToolBinding> tools = new TreeMap<>();
        index = 0;
        for (ReadTool tool : description.tools()) {
            String id = "tool-" + index++;
            ToolInputContract.JsonSchema input = (ToolInputContract.JsonSchema) tool.spec().inputContract();
            tools.put(tool.spec().name(), new ReadToolBinding(contract(id + "-semantics", Map.of("name", tool.spec().name(),
                    "description", tool.spec().description(), "writeAuthority", "NONE", "factoryProducedHandler", true,
                    "timeoutMillis", Long.toString(tool.timeout().toMillis()), "inputDialect", input.dialect().uri(),
                    "outputDialect", tool.spec().outputSchemaDialect().uri())),
                    impl(factory.getClass(), "cfa.managed-read-tool.v1"), impl(ApplicationPublication.class, "cfa.managed-read-prepare.v1"),
                    material(id + "-input", "cfa.managed-read." + id + "-input/v1", input.schema().getBytes(StandardCharsets.UTF_8), "application/json"),
                    material(id + "-output", "cfa.managed-read." + id + "-output/v1",
                            tool.spec().outputJsonSchema().orElseThrow().getBytes(StandardCharsets.UTF_8), "application/json"),
                    tool.resourceId(), resourceCredentials.get(tool.resourceId()),
                    contract(id + "-read", Map.of("resource", resource(description, tool.resourceId()).onlineTarget().isPresent()
                            ? "CURRENT_BOUND_ONLINE_RESOURCE" : "IMMUTABLE_PUBLISHED_DEFINITION", "writeAuthority", "NONE")),
                    new ReadRecovery(1)));
        }
        for (BusinessWrite tool : description.businessWrites()) {
            String id = "business-tool-" + index++;
            ToolInputContract.JsonSchema input = (ToolInputContract.JsonSchema) tool.spec().inputContract();
            tools.put(tool.spec().name(), new BusinessToolBinding(contract(id + "-semantics", Map.of(
                    "name", tool.spec().name(), "description", tool.spec().description(),
                    "timeoutMillis", Long.toString(tool.timeout().toMillis()), "inputDialect", input.dialect().uri(),
                    "outputDialect", tool.spec().outputSchemaDialect().uri(), "approval", "EXACT_PREPARED_OPERATION",
                    "identity", "ORIGINAL_BUSINESS_REQUEST", "unknown", "QUERY_ORIGINAL_RECEIPT_ONLY")),
                    impl(tool.implementation(), "cfa.managed-business-execute.v1"),
                    impl(tool.implementation(), "cfa.managed-business-identify.v1"),
                    impl(tool.implementation(), "cfa.managed-business-query.v1"),
                    material(id + "-input", "cfa.managed-business." + id + "-input/v1", input.schema().getBytes(StandardCharsets.UTF_8), "application/json"),
                    material(id + "-output", "cfa.managed-business." + id + "-output/v1", tool.spec().outputJsonSchema().orElseThrow().getBytes(StandardCharsets.UTF_8), "application/json"),
                    tool.resourceId(), resourceCredentials.get(tool.resourceId())));
        }
        if(childGraph){
            var collect=DurableChildCollectBinding.tool();var spec=collect.spec();var input=(ToolInputContract.JsonSchema)spec.inputContract();
            credentials.put(CHILD_CREDENTIAL,new CredentialSlot(contract("child-credential",Map.of(
                    "kind","CURRENT_ORIGINAL_CHILD_AUTHORITY_NO_SECRET","parentPermission","READ_AND_SUBMIT_CHILD",
                    "childPermission","CURRENT_TARGET_OWNER_READ","authority","ORIGINAL_WORK_LINK_GOAL_AND_NATIVE_WAIT")),
                    "original-child-source",List.of(CredentialSlot.RequiredActions.READ_RESOURCE)));
            resources.put(DurableChildCollectBinding.RESOURCE,new ReadResourceContract(impl(DurableChildCollectBinding.class,"cfa.child-collect.v1"),
                    contract("child-resource",Map.of("kind","CURRENT_ORIGINAL_CHILD_DELIVERY","resourceId",DurableChildCollectBinding.RESOURCE,
                            "source","EXACT_TERMINAL_CHILD_TURN_OUTPUTS_AND_EFFECTS","authorization","CURRENT_PARENT_AND_TARGET_AUTHORITY",
                            "retention","ORIGINAL_IMMUTABLE_DELIVERY","selection","COLLECTION_IS_NOT_STEP_ADOPTION")),CHILD_CREDENTIAL));
            tools.put(DurableChildCollectBinding.NAME,new ReadToolBinding(contract("child-tool",Map.of("name",spec.name(),
                    "description",spec.description(),"writeAuthority","NONE","execution","ORIGINAL_NATIVE_COLLECT_WAIT",
                    "timeoutMillis",Long.toString(collect.timeout().toMillis()),"inputDialect",input.dialect().uri(),
                    "outputDialect",spec.outputSchemaDialect().uri())),impl(DurableChildCollectBinding.class,"cfa.child-collect.v1"),
                    impl(DurableChildCollectBinding.class,"cfa.child-collect-prepare.v1"),
                    material("child-input","cfa.child-collect-input/1",input.schema().getBytes(StandardCharsets.UTF_8),"application/json"),
                    material("child-output","cfa.child-delivery-schema/1",spec.outputJsonSchema().orElseThrow(ApplicationPublication::invalid).getBytes(StandardCharsets.UTF_8),"application/json"),
                    DurableChildCollectBinding.RESOURCE,CHILD_CREDENTIAL,contract("child-read",Map.of(
                            "resource","CURRENT_ORIGINAL_CHILD_DELIVERY","writeAuthority","NONE","deadline","ORIGINAL_PARENT_DEADLINE",
                            "result","ORIGINAL_TOOL_OBSERVATION_AND_SELECTION_RECEIPTS","retry","NO_NEW_WORK_OR_DEADLINE")),new ReadRecovery(1)));
        }
        Optional<PolicyBinding> skillBinding = Optional.empty();
        Optional<SkillMaterials> skillMaterials = Optional.empty();
        if (skills.isPresent()) {
            SkillPublicationInputs inputs = skills.orElseThrow();
            if (!actual.artifact(SkillLoader.class).content().digest().equals(inputs.review().subject().loaderArtifactRef())) throw invalid();
            SchemaContent snapshot = skillMaterial("skill-snapshot", SkillSnapshot.SCHEMA,
                    inputs.snapshot().manifest().bytes(), SkillSnapshotCodec.class);
            SchemaContent reviewPolicy = skillMaterial("skill-review-policy", SkillMaterials.REVIEW_POLICY_SCHEMA,
                    SkillReviewCodec.policy(inputs.reviewPolicy()).bytes(), SkillReviewCodec.class);
            SchemaContent review = skillMaterial("skill-review", SkillReview.SCHEMA,
                    SkillReviewCodec.review(inputs.review()).bytes(), SkillReviewCodec.class);
            List<Blob> chunks = inputs.snapshot().content().values().stream()
                    .map(bytes -> blob(bytes,"application/octet-stream")).toList();
            Map<String,SkillReview.EvidenceRef> evidenceRefs = new TreeMap<>();
            inputs.review().findings().forEach(f -> f.evidence().forEach(e -> evidenceRefs.put(e.digest(),e)));
            Map<String,byte[]> evidence = inputs.evidence();
            List<Blob> proof = evidenceRefs.values().stream().map(e -> blob(evidence.get(e.digest()),e.mediaType())).toList();
            skillBinding = Optional.of(new PolicyBinding(impl(SkillLoader.class,SkillPublicationInputs.LOADER_ABI),snapshot));
            skillMaterials = Optional.of(new SkillMaterials(chunks,reviewPolicy,review,proof));
        }
        Policies policies = new Policies(policy("step", Map.of("harness", "AgentHarness.default")),
                new PolicyBinding(impl(ApplicationPublication.class, "cfa.managed-read-context.v1"), defaults),
                policy("approval", description.businessWrites().isEmpty() ? Map.of("kind", "REJECT_NON_READ", "respond", false)
                        : Map.of("kind", "APPROVE_EXACT_BUSINESS_OPERATION", "respond", true, "unknown", "QUERY_ORIGINAL_PERMANENT_RECEIPT")),
                policy("finalization", Map.of("harness", "AgentHarness.default")), skillBinding, Optional.empty(), skillMaterials);
        SchemaContent process = material("tbbpm", "compileflow.tbbpm.xml", processBytes(contextGraph,childGraph), "application/xml");
        SchemaContent recovery = contract("runtime-recovery", Map.of("kind", "CF_DURABLE_EFFECT_RECEIPTS",
                "frameSchema", "4", "providerUnknown", managedModel.isPresent()?"ORIGINAL_ACCOUNTED_RESPONSE_RECONCILIATION":"MANUAL", "readUnknown", "MANUAL"));
        register("submit-request", "cfa.submit-request/1");
        register("step-context", "cfa.durable-materialization-observation/1");
        register("conversation", "cfa.durable-effective-conversation/1");
        register("provider-options", "cfa.durable-provider-options/1");
        if (!description.businessWrites().isEmpty()) {
            register("respond-request", "cfa.respond-request/1");
            register("business-final-input", PostgresManagedBusinessRuntime.INPUT_SCHEMA);
        }
        ReleaseManifest release = new ReleaseManifest(definition,
                new ExecutionArtifacts(actual.classpath(), impl(ManagedServiceMain.class, "cfa.managed-main.v1"), platform(environment)),
                Map.of(MODEL, model), tools, policies, codecs,
                new RuntimeContract("cfa.session.v1", "cf.durable.v1", process, List.copyOf(codecs.keySet()), recovery), resources, credentials);
        return PreparedRelease.of(release, closure);
    }

    static Opened open(PreparedRelease prepared, ManagedApplicationFactory factory, OrderedRuntimeArtifacts actual,
            Credentials hostCredentials, ScopeContext scope) {
        actual.requireMatches(prepared.manifest());
        byte[] original = definition(prepared, factory);
        Description expected = describe(factory, original);
        Optional<SkillPublicationInputs> retainedSkills = skills(prepared);
        PreparedRelease recreated = new ApplicationPublication(factory, expected, actual, retainedSkills,
                contextGraph(prepared),childrenGraph(prepared),managed(factory,original,isManaged(prepared))).author(original);
        if (!Arrays.equals(recreated.manifest().bytes(), prepared.manifest().bytes())) throw invalid();
        Credential only = expected.model().credential();
        Credentials restricted = restrictCredentials(credentials(expected), hostCredentials);
        RestoredSkillPublication restored = retainedSkills.map(RestoredSkillPublication::open).orElse(null);
        Instance instance = null;
        try {
            instance = Objects.requireNonNull(factory.open(original.clone(), restricted));
            Optional<ManagedModel> managed=managed(factory,original,isManaged(prepared));
            Agent agent = instance.agent();
            Set<String> onlineNames = expected.tools().stream()
                    .filter(tool -> resource(expected, tool.resourceId()).onlineTarget().isPresent())
                    .map(tool -> tool.spec().name()).collect(java.util.stream.Collectors.toSet());
            if (!instance.onlineReaders().keySet().equals(onlineNames)) throw invalid();
            Set<String> businessNames = expected.businessWrites().stream().map(value -> value.spec().name()).collect(java.util.stream.Collectors.toSet());
            if (!instance.businessAdapters().keySet().equals(businessNames)) throw invalid();
            for (var declared : expected.businessWrites())
                if (instance.businessAdapters().get(declared.spec().name()).getClass() != declared.implementation()) throw invalid();
            ReleaseManifest release = prepared.manifest();
            String implementation = actual.artifact(factory.getClass()).content().digest().substring(7);
            String modelArtifact=actual.artifact(expected.model().implementation()).content().digest().substring(7);
            final DurableModelBinding model;
            if(managed.isPresent()){
                model=instance.modelBinding().orElseThrow(ApplicationPublication::invalid);
                verifyManagedAgent(expected,managed.orElseThrow(),agent,model,modelArtifact);
            }else{
                if(instance.modelBinding().isPresent())throw invalid();
                verifyAgent(expected,agent);
                model=DurableModelBinding.agentDefault(agent,modelArtifact).withResponseWindow(expected.model().responseWindow());
            }
            if(childrenGraph(prepared))agent=augmentChildren(expected,agent);
            List<DurableToolBinding> tools = new ArrayList<>();
            for (Tool tool : agent.tools()) {
                if(childrenGraph(prepared)&&tool==DurableChildCollectBinding.tool())tools.add(DurableChildCollectBinding.create(agent,
                        actual.artifact(DurableChildCollectBinding.class).content().digest().substring(7)));
                else if (businessNames.contains(tool.spec().name())) tools.add(ManagedBusinessBinding.create(
                        new ResolvedTool(ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version()), tool),
                        actual.artifact(instance.businessAdapters().get(tool.spec().name()).getClass()).content().digest().substring(7),
                        instance.businessAdapters().get(tool.spec().name())));
                else tools.add(DurableToolBinding.manual(new ResolvedTool(ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version()), tool),
                        implementation, (invocation, attempt) -> {
                            if (onlineNames.contains(tool.spec().name()))
                                throw new IllegalStateException("Online READ requires original Managed authority");
                            return invoke(tool, invocation, attempt.deadline());
                        }));
            }
            String policyDigest = EvidenceDigests.sha256(json(Map.of("implementationRef",
                    actual.artifact(ApplicationPublication.class).content().digest(), "releaseRef", release.digest(),
                    "policy", businessNames.isEmpty() ? "STATIC_READ_ONLY" : "EXACT_BUSINESS_APPROVAL")));
            DurableAgentHostPolicy policy = new DurableAgentHostPolicy(Optional.of(context -> CompletableFuture.completedFuture(
                    context.tool().effectKind() == EffectKind.READ_ONLY ? DurableToolAdmissionDecision.accept()
                            : businessNames.contains(context.tool().spec().name())
                                    ? DurableToolAdmissionDecision.requireApproval("business.approval_required", "Approval of the exact original business operation is required", "exact-business-operation")
                                    : DurableToolAdmissionDecision.reject("tool.undeclared", "Tool is outside the original publication"))),
                    Optional.empty(), policyDigest);
            AgentHarness.Builder harness = AgentHarness.builder();
            if (restored != null) harness.contextContributor(restored.contributor());
            DurableAgentDeployment draft = new DurableAgentDeployment(agent, harness.build(), implementation,
                    List.of(model), tools, policy);
            var m = expected.model();
            var modelSlot = release.credentialSlots().get(MODEL_CREDENTIAL);
            ResolvedModelBinding resolvedModel = new ResolvedModelBinding(MODEL, m.endpoint().toASCIIString(), m.endpointAuthorityId(),
                    m.accountId(), MODEL_CREDENTIAL, new CredentialRef(only.authorityId(), only.logicalId()),
                    modelSlot.resolverContract().content().digest(), modelSlot.audience());
            Map<String, ResourceBinding> resourceBindings = new TreeMap<>();
            List<EffectDisclosure.OwnerReadGrant> grants = new ArrayList<>();
            Map<String, ExecutionRegistration.ToolRoute> routes = new TreeMap<>();
            for (Resource resource : expected.resources()) {
                ResourceContract declaredResource = release.resourceContracts().get(resource.id());
                String credentialSlot = declaredResource instanceof BusinessResourceContract business ? business.credentialSlot()
                        : ((ReadResourceContract) declaredResource).credentialSlot();
                var slot = release.credentialSlots().get(credentialSlot);
                if (resource.onlineTarget().isPresent()) {
                    var target = resource.onlineTarget().orElseThrow();
                    resourceBindings.put(resource.id(), new ResourceBinding(resource.id(), target.authorityId(), scope.tenantId(),
                            scope.applicationId(), target.accountId(), target.namespace(), credentialSlot,
                            new CredentialRef(target.credential().authorityId(), target.credential().logicalId()),
                            slot.resolverContract().content().digest(), slot.audience()));
                } else {
                    resourceBindings.put(resource.id(), new ResourceBinding(resource.id(), scope.authorityId(), scope.tenantId(),
                            scope.applicationId(), "published-definition", release.digest().substring(7), credentialSlot,
                            new CredentialRef("release-content", release.digest().substring(7)),
                            slot.resolverContract().content().digest(), slot.audience()));
                }
            }
            for (int i = 0; i < expected.tools().size(); i++) {
                DurableToolBinding tool = tools.get(i);
                ReadTool declaration = expected.tools().get(i);
                ReadResourceContract contract = (ReadResourceContract) release.resourceContracts().get(declaration.resourceId());
                routes.put(tool.toolName(), new ExecutionRegistration.ReadRoute(tool.toolName(), tool.tool().provider(),
                        "sha256:" + tool.implementationDigest(), declaration.resourceId()));
                if (resource(expected, declaration.resourceId()).onlineTarget().isEmpty())
                    grants.add(new EffectDisclosure.OwnerReadGrant(release, tool.toolName(), declaration.resourceId(),
                            contract.contract().content().digest(), contract.credentialSlot()));
            }
            for (int i = 0; i < expected.businessWrites().size(); i++) {
                var declared = expected.businessWrites().get(i);
                var tool = tools.get(expected.tools().size() + i);
                routes.put(tool.toolName(), new ExecutionRegistration.BusinessRoute(tool.toolName(), tool.tool().provider(),
                        "sha256:" + tool.implementationDigest(), declared.resourceId()));
            }
            if(childrenGraph(prepared)){
                var collect=tools.get(tools.size()-1);if(!DurableChildCollectBinding.isCollect(collect))throw invalid();
                var contract=(ReadResourceContract)release.resourceContracts().get(DurableChildCollectBinding.RESOURCE);
                var slot=release.credentialSlots().get(contract.credentialSlot());
                resourceBindings.put(DurableChildCollectBinding.RESOURCE,new ResourceBinding(DurableChildCollectBinding.RESOURCE,
                        scope.authorityId(),scope.tenantId(),scope.applicationId(),"current-child-authority",release.digest().substring(7),
                        contract.credentialSlot(),new CredentialRef("current-child-authority",release.digest().substring(7)),
                        slot.resolverContract().content().digest(),slot.audience()));
                routes.put(collect.toolName(),new ExecutionRegistration.ReadRoute(collect.toolName(),collect.tool().provider(),
                        "sha256:"+collect.implementationDigest(),DurableChildCollectBinding.RESOURCE));
                grants.add(new EffectDisclosure.OwnerReadGrant(release,collect.toolName(),DurableChildCollectBinding.RESOURCE,
                        contract.contract().content().digest(),contract.credentialSlot()));
            }
            ExecutionRegistration registration = new ExecutionRegistration(release.digest(), resourceBindings, Map.of(MODEL, resolvedModel),
                    release.policies().context().configuration(), Map.of(MODEL, new ExecutionRegistration.ModelRoute(
                            model.model().provider(), model.model().modelId(), "sha256:" + model.implementationDigest())), routes);
            DurableAgentDeployment deployment = draft.withExecutionRegistration(registration);
            PublishedRelease published = PublishedRelease.of(prepared, deployment);
            return new Opened(instance, published, List.copyOf(grants), restored, expected, scope, deployment);
        } catch (RuntimeException | Error failure) {
            if (instance != null) try { instance.close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            if (restored != null) try { restored.close(); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    static Credentials restrictCredentials(Credential only, Credentials hostCredentials) {
        return restrictCredentials(Set.of(Objects.requireNonNull(only)), hostCredentials);
    }

    static Credentials restrictCredentials(Set<Credential> declared, Credentials hostCredentials) {
        Set<Credential> exact = Set.copyOf(declared); Objects.requireNonNull(hostCredentials);
        return reference -> {
            if (reference == null || !exact.contains(reference)) throw invalid();
            return Objects.requireNonNull(hostCredentials.resolve(reference));
        };
    }

    static Set<Credential> credentials(Description description) {
        Set<Credential> result = new HashSet<>(); result.add(description.model().credential());
        description.resources().forEach(resource -> resource.onlineTarget().ifPresent(target -> result.add(target.credential())));
        return Set.copyOf(result);
    }

    static boolean hasOnline(Description description) {
        return description.resources().stream().anyMatch(resource -> resource.onlineTarget().isPresent());
    }

    static Resource resource(Description description, String id) {
        return description.resources().stream().filter(value -> value.id().equals(id)).findFirst()
                .orElseThrow(ApplicationPublication::invalid);
    }

    static void verifyAgent(Description expected, Agent actual) {
        verifyAgent(expected,actual,actual.model().getClass());
    }
    static void requireChildDescription(Description description){
        if(description.tools().size()>=16||description.resources().size()>=16
                ||description.tools().stream().anyMatch(t->DurableChildCollectBinding.reserved(t.spec().name()))
                ||description.resources().stream().anyMatch(r->DurableChildCollectBinding.RESOURCE.equals(r.id())))throw invalid();
    }
    static Agent augmentChildren(Description expected,Agent original){
        requireChildDescription(expected);verifyAgent(expected,original);
        var tools=new ArrayList<>(original.tools());tools.add(DurableChildCollectBinding.tool());
        var builder=Agent.builder().id(original.id().value()).version(original.version()).instructions(original.instructions())
                .model(original.model()).modelOptions(original.modelOptions()).metadata(original.metadata()).tools(tools);
        original.outputSchema().ifPresent(builder::outputSchema);return builder.build();
    }
    private List<String> resourceIds(){
        var ids=new ArrayList<>(description.resources().stream().map(Resource::id).toList());
        if(childGraph)ids.add(DurableChildCollectBinding.RESOURCE);return ids.stream().sorted().toList();
    }
    static void verifyManagedAgent(Description expected,ManagedModel declared,Agent actual,DurableModelBinding binding,String artifact){
        var factory=ManagedAccountedModels.bindingContract(binding);
        if(factory.isEmpty()||actual.model()!=binding.model().model()||!binding.implementationDigest().equals(artifact)
                ||!binding.model().provider().equals(ContributionIdentity.of("harness.agent-model:"+actual.id().value(),actual.version()))
                ||!binding.model().attemptPolicy().orElseThrow().equals(declared.policy())
                ||!binding.recoveryPlan().equals(declared.recoveryPlan())
                ||!binding.effectiveResponseWindow().orElseThrow().equals(expected.model().responseWindow()))throw invalid();
        verifyAgent(expected,actual,ManagedAccountedModels.providerImplementation(binding));
    }
    private static void verifyAgent(Description expected, Agent actual,Class<? extends AgentModel> providerType) {
        var model = expected.model();
        if (!expected.agentId().equals(actual.id().value()) || !expected.version().equals(actual.version())
                || !expected.instructions().equals(actual.instructions()) || !expected.metadata().equals(actual.metadata())
                || !expected.modelOptions().equals(actual.modelOptions()) || !expected.outputSchema().equals(actual.outputSchema())
                || providerType != model.implementation() || !model.runtimeId().equals(actual.modelId())
                || !model.runtimeId().equals(actual.model().id()) || !model.capabilities().equals(actual.modelCapabilities())
                || !model.capabilities().equals(actual.model().capabilities()) || expected.tools().size() + expected.businessWrites().size() != actual.tools().size()) throw invalid();
        for (int i = 0; i < expected.tools().size(); i++) {
            ReadTool declared = expected.tools().get(i); Tool tool = actual.tools().get(i);
            if (!declared.spec().equals(tool.spec()) || !declared.timeout().equals(tool.timeout())
                    || tool.effectKind() != EffectKind.READ_ONLY || tool.completesRun()) throw invalid();
        }
        for (int i = 0; i < expected.businessWrites().size(); i++) {
            var declared = expected.businessWrites().get(i); var tool = actual.tools().get(expected.tools().size() + i);
            if (!declared.spec().equals(tool.spec()) || !declared.timeout().equals(tool.timeout())
                    || tool.effectKind() != EffectKind.WRITE || tool.completesRun()) throw invalid();
        }
    }

    private static ToolResult invoke(Tool tool, ToolInvocation invocation, Instant deadline) {
        AtomicBoolean cancelled = new AtomicBoolean();
        Thread owner = Thread.currentThread();
        if (!Instant.now().isBefore(deadline) || owner.isInterrupted())
            throw new ToolExecutionException(ToolFailureKind.UNKNOWN, "read.deadline", "Read attempt deadline elapsed");
        CompletionStage<ToolResult> stage = tool.handler().execute(invocation,
                new ToolExecutionContext(deadline, () -> cancelled.get() || owner.isInterrupted()));
        CompletableFuture<ToolResult> future = Objects.requireNonNull(stage).toCompletableFuture();
        try {
            // A completed authoritative result wins even when the deadline elapsed after invocation.
            if (future.isDone()) return Objects.requireNonNull(future.get());
            long nanos = Duration.between(Instant.now(), deadline).toNanos();
            if (nanos <= 0) throw new TimeoutException();
            return Objects.requireNonNull(future.get(nanos, TimeUnit.NANOSECONDS));
        } catch (InterruptedException interrupted) {
            cancelled.set(true); future.cancel(true); owner.interrupt();
            throw new ToolExecutionException(ToolFailureKind.UNKNOWN, "read.interrupted", "Read attempt was interrupted");
        } catch (TimeoutException timeout) {
            cancelled.set(true); future.cancel(true);
            throw new ToolExecutionException(ToolFailureKind.UNKNOWN, "read.timeout", "Read attempt outcome is unknown");
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof ToolExecutionException known) throw known;
            throw new ToolExecutionException(ToolFailureKind.UNKNOWN, "read.failed", "Read attempt outcome is unknown");
        }
    }

    private static Description describe(ManagedApplicationFactory factory, byte[] original) {
        Objects.requireNonNull(factory);
        String schema = factory.definitionSchema();
        if (schema == null || schema.isBlank() || schema.length() > 256) throw invalid();
        return Objects.requireNonNull(factory.describe(original.clone()));
    }
    private static byte[] original(byte[] input) {
        Objects.requireNonNull(input);
        if (input.length == 0 || input.length > MAX_DEFINITION_BYTES) throw invalid();
        return input.clone();
    }
    private static String string(RawJsonValue value) {
        if (!(value instanceof RawJsonValue.StringValue text)) throw invalid();
        return text.value();
    }
    record Opened(Instance instance, PublishedRelease publication, List<EffectDisclosure.OwnerReadGrant> grants,
                  RestoredSkillPublication restored, Description description, ScopeContext scope,
                  DurableAgentDeployment deployment) implements AutoCloseable {
        @Override public void close() throws Exception {
            Exception failure = null;
            try { instance.close(); } catch(Exception e) { failure=e; }
            // A failed application close does not prove its readers stopped; keep its owned package for retry.
            if(failure == null && restored != null) restored.close();
            if(failure != null) throw failure;
        }
    }
    private SchemaContent skillMaterial(String id,String schema,byte[] bytes,Class<?> codecType) {
        CodecDescriptor codec = new CodecDescriptor(schema,1,CodecDescriptor.Encoding.EXACT_BYTES,blob(json(Map.of("type","object")),"application/json"),
                impl(codecType,"cfa.skill-material-codec.v1"),impl(codecType,"cfa.skill-material-codec.v1"),
                actual.classpath().stream().map(ArtifactReference::artifactId).sorted().toList());
        if(codecs.putIfAbsent(id,codec)!=null) throw invalid();
        return new SchemaContent(schema,1,id,blob(bytes,"application/json"));
    }
    private SchemaContent contract(String id, Map<String, ?> values) {
        return material(id, "cfa.managed-read." + id + "/v1", json(values), "application/json");
    }
    private SchemaContent material(String id, String schema, byte[] bytes, String media) {
        register(id, schema); return new SchemaContent(schema, 1, id, blob(bytes, media));
    }
    private void register(String id, String schema) {
        CodecDescriptor codec = new CodecDescriptor(schema, 1, CodecDescriptor.Encoding.EXACT_BYTES,
                blob(json(schema.equals("compileflow.tbbpm.xml") ? Map.of("syntax", "TBBPM_XML", "readerContract", "compileflow-tbbpm-parser")
                        : Map.of("type", "object")), "application/json"),
                impl(ApplicationPublication.class, "cfa.managed-read-content.v1"), impl(ApplicationPublication.class, "cfa.managed-read-content.v1"),
                actual.classpath().stream().map(ArtifactReference::artifactId).sorted().toList());
        CodecDescriptor previous = codecs.putIfAbsent(id, codec);
        if (previous != null && !previous.equals(codec)) throw invalid();
    }
    private Blob blob(byte[] bytes, String media) {
        String ref = "sha256:" + EvidenceDigests.sha256(bytes);
        byte[] previous = closure.putIfAbsent(ref, bytes.clone());
        if (previous != null && !Arrays.equals(previous, bytes)) throw invalid();
        return new Blob(ref, bytes.length, media);
    }
    private ImplementationDescriptor impl(Class<?> type, String abi) { return actual.implementation(type, abi); }
    private Map<String, String> implementationValue(Class<?> type) {
        return Map.of("artifactRef", actual.artifact(type).content().digest(), "class", type.getName(), "abi", "cfa.managed-read-factory.v1");
    }
    private PolicyBinding policy(String id, Map<String, ?> values) {
        return new PolicyBinding(impl(ApplicationPublication.class, "cfa.managed-read-policy.v1"), contract(id, values));
    }
    static byte[] json(Map<String, ?> values) { return InternalMaterialCodec.encode(values, 4_194_304).bytes(); }
    private static String optionsJson(Map<String, Object> value) { return JsonMapper.builder().build().writeValueAsString(sorted(value)); }
    private static Object sorted(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new TreeMap<>(); map.forEach((key, member) -> out.put((String) key, sorted(member))); return out;
        }
        if (value instanceof List<?> list) return list.stream().map(ApplicationPublication::sorted).toList();
        return value;
    }
    private Map<String,Object> managedFactoryIdentity(){
        var type=ManagedAccountedModels.class;
        return Map.of("artifactRef",actual.artifact(type).content().digest(),"class",type.getName(),"abi","cfa.managed-accounted-binding/1");
    }
    static Map<String,Object> managedDeclaration(ManagedModel declared){
        var policy=declared.policy();var recovery=declared.recoveryPlan();
        var nativePlan=new TreeMap<String,Object>();nativePlan.put("mode",recovery.mode().name());
        nativePlan.put("maxAttempts",Integer.toString(recovery.maxAttempts()));nativePlan.put("maxReconcileAttempts",Integer.toString(recovery.maxReconcileAttempts()));
        nativePlan.put("recoveryDelay",recovery.recoveryDelay().toString());
        if(recovery.maxRecoveryDuration()!=null)nativePlan.put("maxRecoveryDuration",recovery.maxRecoveryDuration().toString());
        return Map.of("schema","cfa.managed-read-accounting/1","costPolicyId",declared.costPolicyId(),"policy",Map.of(
                "identity",policy.identity(),"costMode",policy.costMode().name(),"generationOnly",policy.generationOnly(),
                "responseWindow",policy.responseWindow().toString(),"maxAttempts",Integer.toString(policy.maxAttempts()),
                "retryableFailureCodes",policy.retryableFailureCodes().stream().sorted().toList()),"nativeRecovery",nativePlan);
    }

    private static Map<String, Object> declaration(Description d) {
        var m = d.model(); Map<String, Object> out = new TreeMap<>();
        out.put("agentId", d.agentId()); out.put("version", d.version()); out.put("instructions", d.instructions());
        out.put("metadata", d.metadata()); out.put("modelOptionsJson", optionsJson(d.modelOptions()));
        out.put("model", Map.of("providerId", m.providerId(), "runtimeId", m.runtimeId(), "providerModelId", m.providerModelId(),
                "class", m.implementation().getName(), "endpoint", m.endpoint().toASCIIString(), "endpointAuthorityId", m.endpointAuthorityId(),
                "accountId", m.accountId(), "credential", Map.of("authorityId", m.credential().authorityId(), "logicalId", m.credential().logicalId()),
                "responseWindowMillis", Long.toString(m.responseWindow().toMillis()), "capabilities",
                Map.of("toolCalling", m.capabilities().toolCalling(), "structuredOutput", m.capabilities().structuredOutput())));
        out.put("resources", d.resources().stream().map(r -> {
            Map<String,Object> value = new TreeMap<>(); value.put("id", r.id()); value.put("description", r.description());
            r.onlineTarget().ifPresent(target -> value.put("onlineTarget", onlineDeclaration(target))); return value;
        }).toList());
        out.put("tools", d.tools().stream().map(t -> {
            var input = (ToolInputContract.JsonSchema) t.spec().inputContract();
            return Map.of("name", t.spec().name(), "description", t.spec().description(), "inputSchema", input.schema(),
                    "inputDialect", input.dialect().uri(), "outputSchema", t.spec().outputJsonSchema().orElseThrow(),
                    "outputDialect", t.spec().outputSchemaDialect().uri(), "effect", "READ_ONLY",
                    "timeoutMillis", Long.toString(t.timeout().toMillis()), "resourceId", t.resourceId(), "completesRun", false);
        }).toList());
        out.put("businessWrites", d.businessWrites().stream().map(t -> {
            var input = (ToolInputContract.JsonSchema) t.spec().inputContract();
            Map<String,Object> value = new TreeMap<>();
            value.put("name", t.spec().name()); value.put("description", t.spec().description());
            value.put("inputSchema", input.schema()); value.put("inputDialect", input.dialect().uri());
            value.put("outputSchema", t.spec().outputJsonSchema().orElseThrow()); value.put("outputDialect", t.spec().outputSchemaDialect().uri());
            value.put("effect", "WRITE"); value.put("timeoutMillis", Long.toString(t.timeout().toMillis()));
            value.put("resourceId", t.resourceId()); value.put("businessScope", t.businessScope());
            value.put("implementation", t.implementation().getName()); value.put("recovery", "QUERY_ORIGINAL_PERMANENT_RECEIPT");
            return value;
        }).toList());
        d.outputSchema().ifPresent(s -> out.put("outputSchema", Map.of("name", s.name(), "description", s.description(), "schema", s.schema(), "dialect", s.dialect().uri())));
        return out;
    }
    static Map<String,Object> onlineDeclaration(OnlineResource target) {
        return Map.of("kind", target.kind(), "authorityId", target.authorityId(), "accountId", target.accountId(),
                "namespace", target.namespace(), "resourceId", target.resourceId(),
                "credential", Map.of("authorityId", target.credential().authorityId(), "logicalId", target.credential().logicalId()));
    }

    private static PlatformRequirements platform(SchemaContent environment) {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT), arch = System.getProperty("os.arch");
        PlatformRequirements.OsFamily family = os.contains("mac") ? PlatformRequirements.OsFamily.MACOS : os.contains("linux") ? PlatformRequirements.OsFamily.LINUX
                : os.contains("win") ? PlatformRequirements.OsFamily.WINDOWS : null;
        PlatformRequirements.Architecture architecture = Set.of("aarch64", "arm64").contains(arch) ? PlatformRequirements.Architecture.AARCH64
                : Set.of("amd64", "x86_64").contains(arch) ? PlatformRequirements.Architecture.X86_64 : null;
        if (Runtime.version().feature() < 21 || family == null || architecture == null) throw invalid();
        return new PlatformRequirements(21, family, architecture, PlatformRequirements.JavaCompatibility.MINIMUM_FEATURE_WITH_QUALIFIED_RUNTIME,
                List.of(), environment);
    }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("Application does not match its exact Managed publication"); }
}
