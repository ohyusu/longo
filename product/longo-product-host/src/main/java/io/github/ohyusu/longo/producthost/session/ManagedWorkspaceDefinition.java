package io.github.ohyusu.longo.producthost.session;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.tool.*;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.code.execution.CommandTool;
import io.github.ohyusu.longo.code.workspace.WorkspaceTools;
import io.github.ohyusu.longo.durable.*;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.durable.binding.*;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.postgres.PostgresManagedWorkspaceRuntime;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.producthost.provider.ProductModelOptionsContributor;
import io.github.ohyusu.longo.service.ManagedServiceMain;
import io.github.ohyusu.longo.service.application.release.*;
import com.alibaba.compileflow.durable.api.effect.EffectRecoveryPlan;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/** Fixed first-party prepared file and command definition over the original Managed runtime. @hidden */
public final class ManagedWorkspaceDefinition {
    public static final String AGENT_ID = "managed-workspace";
    public static final String MODEL_BINDING = "coding-model";
    public static final String MODEL_CREDENTIAL = "coding-model-credential";
    public static final String RESOURCE = "workspace";
    public static final String RUNTIME_ENVIRONMENT_SCHEMA = "cfa.workspace-runtime-environment/1";
    public static final String RUNTIME_ENVIRONMENT_CODEC = "runtime-environment";
    public static final String DEFAULTS_SCHEMA = "cfa.workspace-session-defaults/1";
    private static final String FILE_OUTPUT = """
            {"type":"object","additionalProperties":false,"required":["preparedCallRef","occurrenceDigest","journalState","payloadDigest"],
             "properties":{"preparedCallRef":{"type":"string"},"occurrenceDigest":{"type":"string"},
             "journalState":{"type":"string"},"payloadDigest":{"type":"string"}}}
            """;
    private ManagedWorkspaceDefinition() {}

    /** Preparation only: measures existing installed JARs and creates immutable content; starts no model/tool/runtime. */
    public static PreparedRelease prepare(ManagedWorkspaceReleaseSpec spec, OrderedRuntimeArtifacts actual,
            Class<? extends AgentModel> modelImplementation) {
        return new Author(actual).prepare(Objects.requireNonNull(spec), Objects.requireNonNull(modelImplementation));
    }

    static List<Tool> tools(ManagedWorkspaceReleaseSpec spec) {
        List<Tool> tools = new ArrayList<>(WorkspaceTools.readOnlyDeclarations());
        tools.add(Tool.builder("write_file").description("Propose an exact UTF-8 file replacement for approval. "
                        + "Use the current full-file SHA-256, or absent for a new file. Approval applies only to these exact bytes.")
                .effect(EffectKind.WRITE).timeout(Duration.ofMillis(spec.toolTimeoutMillis()))
                .inputSchema(ManagedWorkspaceFileAdapter.INPUT_SCHEMA).outputSchema(FILE_OUTPUT)
                .synchronous((invocation, context) -> { throw new IllegalStateException("Registered prepared file executor required"); }).build());
        if (spec.commandsEnabled()) tools.add(CommandTool.preparedDeclaration(spec.shellEnabled(), Duration.ofMillis(spec.toolTimeoutMillis())));
        return List.copyOf(tools);
    }

    static DurableAgentDeployment deployment(ManagedWorkspaceReleaseSpec spec, AgentModel model,
            OrderedRuntimeArtifacts actual, PostgresManagedWorkspaceRuntime runtime) {
        Objects.requireNonNull(runtime);
        if (!spec.model().modelId().equals(model.id())) throw new IllegalArgumentException("Published model identity differs");
        var agent = Agent.builder().id(AGENT_ID).version(spec.definitionVersion()).instructions(spec.instructions())
                .model(model).tools(tools(spec)).build();
        String implementation = actual.artifact(ManagedWorkspaceDefinition.class).content().digest().substring(7);
        var provider = ContributionIdentity.of("harness.agent:" + agent.id().value(), agent.version());
        var bindings = tools(spec).stream().map(tool -> {
            var resolved = new ResolvedTool(provider, tool);
            if (tool.effectKind() == EffectKind.READ_ONLY) return DurableToolBinding.manual(resolved,
                    actual.artifact(ManagedWorkspaceReadAdapter.class).content().digest().substring(7),
                    runtime.readExecutor());
            return DurableToolBinding.reconcile(resolved,
                    actual.artifact(tool.spec().name().equals("write_file") ? ManagedWorkspaceFileAdapter.class : ManagedWorkspaceCommandAdapter.class)
                            .content().digest().substring(7),
                    EffectRecoveryPlan.reconcile(1, 3, Duration.ofSeconds(2), Duration.ofMillis(spec.toolTimeoutMillis())), runtime, runtime);
        }).toList();
        String policy = EvidenceDigests.sha256(spec.bytes());
        var admission = new DurableAgentHostPolicy(Optional.of(context -> CompletableFuture.completedFuture(
                context.tool().effectKind() == EffectKind.READ_ONLY ? DurableToolAdmissionDecision.accept()
                        : DurableToolAdmissionDecision.requireApproval("workspace.approval", "Approve the exact proposed Workspace operation",
                        "approval", Instant.now().plusMillis(spec.approvalWindowMillis()).truncatedTo(ChronoUnit.MILLIS)))), Optional.empty(), policy);
        var harness = AgentHarness.builder().modelOptionsContributor(
                ProductModelOptionsContributor.published(spec.model().providerId(), spec.model().options())).build();
        return new DurableAgentDeployment(agent, harness, implementation,
                List.of(DurableModelBinding.agentDefault(agent, actual.artifact(model.getClass()).content().digest().substring(7))
                        .withResponseWindow(Duration.ofMillis(spec.model().responseWindowMillis()))), bindings, admission);
    }

    /** Declared exact-byte codec. Schema owners retain responsibility for decoding each typed material. */
    public static byte[] readExactMaterial(byte[] bytes, boolean json) {
        if (bytes.length > 16 * 1024 * 1024) throw new IllegalArgumentException("Workspace material exceeds bound");
        if (json) StrictJsonReader.read(bytes, 16 * 1024 * 1024); return bytes.clone();
    }

    private static final class Author {
        private final OrderedRuntimeArtifacts actual;
        private final Map<String, byte[]> content = new TreeMap<>();
        private final Map<String, CodecDescriptor> codecs = new TreeMap<>();
        Author(OrderedRuntimeArtifacts actual) { this.actual = Objects.requireNonNull(actual); content.putAll(actual.closure()); }
        PreparedRelease prepare(ManagedWorkspaceReleaseSpec spec, Class<? extends AgentModel> modelClass) {
            ProductModelOptionsContributor.published(spec.model().providerId(), spec.model().options());
            var definition = material("definition", ManagedWorkspaceReleaseSpec.SCHEMA, spec.bytes(), "application/json");
            var defaults = material("session-defaults", DEFAULTS_SCHEMA,
                    json(Map.of("schema", DEFAULTS_SCHEMA, "contextPolicy", "AgentHarness default", "modelBinding", MODEL_BINDING,
                            "resourceSlot", RESOURCE)), "application/json");
            var environment = contract("workspace-environment", Map.of("execution", "ORIGINAL_REGISTERED_WORKSPACE",
                    "database", "DEDICATED_SOURCE_POSTGRESQL", "qualification", "INDEPENDENT_CURRENT_REGISTRY"));
            var declaredModel = spec.model();
            var model = new ModelBinding(impl(modelClass, "cfa.agent-model.v1"), declaredModel.providerId(), declaredModel.modelId(),
                    contract("model-capability", Map.of("toolCalling", true)),
                    material("model-options", "cfa.workspace.model-options/2",
                            json(Map.of("providerModelId", declaredModel.providerModelId(), "options", declaredModel.options(),
                                    "responseWindowMillis", Long.toString(declaredModel.responseWindowMillis()), "automaticAttempts", "1")), "application/json"),
                    contract("model-endpoint", Map.of("endpointUri", declaredModel.endpointUri(), "endpointAuthorityId", declaredModel.endpointAuthorityId(),
                            "accountId", declaredModel.accountId())), MODEL_CREDENTIAL,
                    contract("model-recovery", Map.of("kind", "MANUAL", "retryUnknown", false)),
                    contract("model-cost", Map.of("authority", "PROVIDER_ACCOUNT", "modelVersionAssurance", "MUTABLE_SELECTOR")));
            Map<String, ToolBinding> bindings = new TreeMap<>();
            for (var tool : tools(spec)) {
                if (tool.effectKind() == EffectKind.READ_ONLY) {
                    String id = tool.spec().name();
                    bindings.put(id, new ReadToolBinding(
                            contract(id + "-contract", Map.of("tool", id, "description", tool.spec().description(), "authority", "ORIGINAL_SESSION_CURRENT_WORKSPACE_READ")),
                            impl(ManagedWorkspaceReadAdapter.class, "cfa.workspace-read.v1"),
                            impl(PostgresManagedWorkspaceRuntime.class, "cfa.workspace-read-origin.v1"),
                            material(id + "-input-schema", "cfa.workspace-" + id + "-input/1",
                                    ((ToolInputContract.JsonSchema) tool.spec().inputContract()).schema().getBytes(StandardCharsets.UTF_8), "application/json"),
                            material(id + "-output-schema", "cfa.workspace-" + id + "-output/1",
                                    tool.spec().outputJsonSchema().orElseThrow().getBytes(StandardCharsets.UTF_8), "application/json"),
                            ManagedWorkspaceReadAdapter.RESOURCE, ManagedWorkspaceReadAdapter.CREDENTIAL,
                            contract(id + "-read", Map.of("scope", "ORIGINAL_SESSION_WORKSPACE", "writeAuthority", "NONE",
                                    "observation", "NATIVE_RUN_EFFECT_ATTEMPT_EXACT_INPUT", "timeoutMillis", Long.toString(tool.timeout().toMillis()))), new ReadRecovery(1)));
                    continue;
                }
                boolean command = tool.spec().name().equals("run_command");
                Class<?> type = command ? ManagedWorkspaceCommandAdapter.class : ManagedWorkspaceFileAdapter.class;
                String id = command ? "command" : "file";
                bindings.put(tool.spec().name(), new WorkspaceToolBinding(command ? WorkspaceToolBinding.Operation.COMMAND : WorkspaceToolBinding.Operation.MUTATION,
                        contract(id + "-contract", Map.of("tool", tool.spec().name(), "description", tool.spec().description(), "approval", "EXACT_PREPARED_OPERATION")),
                        impl(type, "cfa.workspace-execute.v1"), impl(type, "cfa.workspace-prepare.v1"), impl(type, "cfa.workspace-observe.v1"),
                        material(id + "-input-schema", "cfa.workspace-" + id + "-schema/1",
                                ((ToolInputContract.JsonSchema) tool.spec().inputContract()).schema().getBytes(StandardCharsets.UTF_8), "application/json"),
                        material(id + "-output-schema", "cfa.workspace-" + id + "-output-schema/1",
                                tool.spec().outputJsonSchema().orElseThrow().getBytes(StandardCharsets.UTF_8), "application/json"), RESOURCE));
            }
            var policyImplementation = impl(ManagedWorkspaceDefinition.class, "cfa.workspace-policy.v1");
            var policies = new Policies(new PolicyBinding(impl(ProductModelOptionsContributor.class, "cfa.product-model-options.v1"),
                    contract("step-policy", Map.of("implementation", "AgentHarness", "providerOptions", "EXACT_PUBLISHED_OPTIONS"))),
                    new PolicyBinding(policyImplementation, defaults),
                    new PolicyBinding(policyImplementation, contract("approval-policy", Map.of("kind", "ALL_WORKSPACE_WRITES", "windowMillis", Long.toString(spec.approvalWindowMillis())))),
                    new PolicyBinding(policyImplementation, contract("finalization-policy", Map.of("implementation", "AgentHarness default"))), Optional.empty(), Optional.empty());
            SchemaContent process;
            try (var stream = DurableAgentProcess.class.getClassLoader().getResourceAsStream("META-INF/longo/processes/durable-agent.tbbpm.xml")) {
                if (stream == null) throw new IllegalStateException("Original CF process unavailable");
                process = material("tbbpm", "compileflow.tbbpm.xml", stream.readAllBytes(), "application/xml");
            } catch (IOException unavailable) { throw new IllegalStateException("Original CF process unavailable", unavailable); }
            var recovery = contract("runtime-recovery", Map.of("kind", "ORIGINAL_CF_RECEIPTS", "writeUnknown", "OBSERVE_ORIGINAL_ATTEMPT",
                    "dispatchAttempts", "1", "reconcileAttempts", "3", "reconcileDelayMillis", "2000"));
            register("submit-request", "cfa.submit-request/1"); register("respond-request", "cfa.respond-request/1");
            register("step-context", "cfa.durable-materialization-observation/1"); register("conversation", "cfa.durable-effective-conversation/1");
            register("provider-options", "cfa.durable-provider-options/1"); register("file-input", PostgresManagedWorkspaceRuntime.TOOL_INPUT_SCHEMA);
            register(RUNTIME_ENVIRONMENT_CODEC, RUNTIME_ENVIRONMENT_SCHEMA);
            if (spec.commandsEnabled()) {
                register("command-input", PostgresManagedWorkspaceRuntime.COMMAND_INPUT_SCHEMA);
                register(ManagedWorkspaceCommandAdapter.ENVIRONMENT_CODEC, PreparedWorkspaceCommand.CommandSpecification.ENVIRONMENT_SCHEMA);
                register(ManagedWorkspaceCommandAdapter.RUNNER_CODEC, PreparedWorkspaceCommand.CommandSpecification.RUNNER_SCHEMA);
            }
            var resource = new WorkspaceResourceContract(impl(WorkspaceExecutionResources.class, "cfa.workspace-resource.v1"),
                    contract("workspace-resource", Map.of("source", Map.of("authorityId", spec.source().authorityId(), "tenantId", spec.source().tenantId(),
                            "applicationId", spec.source().applicationId()), "authority", "ORIGINAL_CREATE_PLAN", "currentPermission", "EXPLICIT_HOST_REGISTRATION")),
                    spec.executionDomainRef());
            var credential = new CredentialSlot(contract("model-credential", Map.of("credential", Map.of("authorityId", declaredModel.credential().authorityId(),
                    "logicalId", declaredModel.credential().logicalId()), "kind", "HOST_RESOLVED_SECRET")), declaredModel.providerId(), List.of(CredentialSlot.RequiredActions.MODEL_INFER));
            var readCredential = new CredentialSlot(contract("workspace-read-access", Map.of(
                    "kind", "CURRENT_ORIGINAL_SESSION_WORKSPACE_READ_NO_SECRET", "access", "CURRENT_OWNER_AND_WORKSPACE_READ",
                    "authorityId", spec.source().authorityId(), "logicalId", ManagedWorkspaceReadAdapter.LOGICAL_ACCESS)),
                    ManagedWorkspaceReadAdapter.AUDIENCE, List.of(CredentialSlot.RequiredActions.READ_RESOURCE));
            var readResource = new ReadResourceContract(impl(ManagedWorkspaceReadAdapter.class, "cfa.workspace-read-resource.v1"),
                    contract("workspace-read-resource", Map.of("scope", "ORIGINAL_SESSION_WORKSPACE",
                            "sourceAuthority", spec.source().authorityId(), "sourceTenant", spec.source().tenantId(), "sourceApplication", spec.source().applicationId(),
                            "executionDomainRef", spec.executionDomainRef(), "disclosure", "CURRENT_OWNER_AND_CURRENT_WORKSPACE_READ",
                            "sessionOwnerDoesNotGrantWorkspacePermission", true)), ManagedWorkspaceReadAdapter.CREDENTIAL);
            var release = new ReleaseManifest(definition, new ExecutionArtifacts(actual.classpath(), impl(ManagedServiceMain.class, "cfa.managed-main.v1"), platform(environment)),
                    Map.of(MODEL_BINDING, model), bindings, policies, codecs,
                    new RuntimeContract("cfa.session.v1", "cf.durable.v1", process, List.copyOf(codecs.keySet()), recovery),
                    Map.of(RESOURCE, resource, ManagedWorkspaceReadAdapter.RESOURCE, readResource),
                    Map.of(MODEL_CREDENTIAL, credential, ManagedWorkspaceReadAdapter.CREDENTIAL, readCredential));
            return PreparedRelease.of(release, content);
        }
        private SchemaContent contract(String id, Map<String, ?> value) { return material(id, "cfa.workspace." + id + "/1", json(value), "application/json"); }
        private SchemaContent material(String id, String schema, byte[] bytes, String mediaType) {
            register(id, schema); return new SchemaContent(schema, 1, id, blob(bytes, mediaType));
        }
        private void register(String id, String schema) {
            var codec = new CodecDescriptor(schema, 1, CodecDescriptor.Encoding.EXACT_BYTES,
                    blob(json(schema.equals("compileflow.tbbpm.xml") ? Map.of("syntax", "TBBPM_XML") : Map.of("type", "object")), "application/json"),
                    impl(ManagedWorkspaceDefinition.class, "cfa.workspace-exact-content.v1"), impl(ManagedWorkspaceDefinition.class, "cfa.workspace-exact-content.v1"),
                    actual.classpath().stream().map(ArtifactReference::artifactId).sorted().toList());
            var previous = codecs.putIfAbsent(id, codec); if (previous != null && !previous.equals(codec)) throw new IllegalStateException("Conflicting Workspace codec");
        }
        private Blob blob(byte[] bytes, String mediaType) {
            String ref = "sha256:" + EvidenceDigests.sha256(bytes); content.putIfAbsent(ref, bytes.clone()); return new Blob(ref, bytes.length, mediaType);
        }
        private ImplementationDescriptor impl(Class<?> type, String abi) { return actual.implementation(type, abi); }
    }
    private static byte[] json(Map<String, ?> value) { return InternalMaterialCodec.encode(value, 1_048_576).bytes(); }
    private static PlatformRequirements platform(SchemaContent environment) {
        String os = System.getProperty("os.name").toLowerCase(Locale.ROOT), arch = System.getProperty("os.arch").toLowerCase(Locale.ROOT);
        var family = os.contains("mac") ? PlatformRequirements.OsFamily.MACOS : os.contains("linux") ? PlatformRequirements.OsFamily.LINUX : os.contains("windows") ? PlatformRequirements.OsFamily.WINDOWS : null;
        var architecture = Set.of("arm64", "aarch64").contains(arch) ? PlatformRequirements.Architecture.AARCH64 : Set.of("amd64", "x86_64").contains(arch) ? PlatformRequirements.Architecture.X86_64 : null;
        if (Runtime.version().feature() < 21 || family == null || architecture == null) throw new IllegalStateException("Unsupported Workspace JVM platform");
        return new PlatformRequirements(21, family, architecture, PlatformRequirements.JavaCompatibility.MINIMUM_FEATURE_WITH_QUALIFIED_RUNTIME, List.of(), environment);
    }
}
