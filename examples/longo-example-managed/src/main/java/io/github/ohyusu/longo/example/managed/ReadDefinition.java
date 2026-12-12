package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import io.github.ohyusu.longo.service.application.release.PreparedRelease;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentHostPolicy;
import io.github.ohyusu.longo.durable.admission.DurableToolAdmissionDecision;
import io.github.ohyusu.longo.durable.binding.DurableModelBinding;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.session.EffectDisclosure;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.openai.OpenAiResponsesModel;
import io.github.ohyusu.longo.protocol.json.StrictJsonReader;
import io.github.ohyusu.longo.service.PublishedRelease;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * Source-only reference application. Documents are exact published data, never paths or remote locators.
 */
public final class ReadDefinition implements AutoCloseable {
    public static final String AGENT_ID = "managed-reader";
    public static final String MODEL_BINDING = "read-model";
    public static final String MODEL_CREDENTIAL = "model-slot";
    public static final String MODEL_AUDIENCE = "openai-responses";
    public static final String TOOL = "lookup_document";
    public static final String RESOURCE = "documents";
    public static final String RESOURCE_CREDENTIAL = "document-slot";
    public static final String RESOURCE_AUDIENCE = "release-documents";
    public static final String SESSION_DEFAULTS_SCHEMA = "cfa.example.read-session-defaults/v1";
    private final ModelResources resources;
    private final DurableAgentDeployment deployment;
    private final PublishedRelease publication;
    private final List<EffectDisclosure.OwnerReadGrant> disclosure;

    private ReadDefinition(ModelResources resources, DurableAgentDeployment deployment, PublishedRelease publication,
            List<EffectDisclosure.OwnerReadGrant> disclosure) {
        this.resources = resources;
        this.deployment = deployment;
        this.publication = publication;
        this.disclosure = List.copyOf(disclosure);
    }

    public static ReadDefinition open(PreparedRelease prepared, OrderedRuntimeArtifacts actual, String modelApiKey) {
        ReadReleaseSpec spec = ReadReleaseSpec.read(prepared.definitionBytes());
        actual.requireMatches(prepared.manifest());
        if (!Arrays.equals(ReadReleaseAuthor.prepare(spec, actual).manifest().bytes(), prepared.manifest().bytes())) {
            throw new IllegalArgumentException("READ publication differs from its actual definition and artifacts");
        }
        ModelResources resources = ModelResources.open(spec.model(), spec.modelResponseWindowMillis(),
                prepared.manifest().digest(), modelApiKey);
        try {
            ReleaseManifest release = prepared.manifest();
            Tool tool = Tool
                .builder(TOOL)
                .description("Read an immutable published document by its exact document ID")
                .effect(EffectKind.READ_ONLY)
                .timeout(Duration.ofMillis(spec.toolTimeoutMillis()))
                .inputSchema(new String(inputSchemaBytes(), StandardCharsets.UTF_8))
                .outputSchema(new String(outputSchemaBytes(), StandardCharsets.UTF_8))
                .synchronous((invocation, context) -> lookup(spec, invocation))
                .build();
            Agent agent = Agent
                .builder()
                .id(AGENT_ID)
                .version(spec.definitionVersion())
                .instructions(
                        spec.instructions() + "\nPublished document IDs: " + String.join(", ", spec
                                    .documents()
                                    .keySet()))
                .model(resources.model)
                .tool(tool)
                .build();
            String application = actual.artifact(ReadDefinition.class).content().digest().substring(7);
            DurableModelBinding model = DurableModelBinding
                .agentDefault(agent, actual.artifact(OpenAiResponsesModel.class).content().digest().substring(7))
                .withResponseWindow(Duration.ofMillis(spec.modelResponseWindowMillis()));
            DurableToolBinding read = DurableToolBinding.manual(new ResolvedTool(ContributionIdentity.of("harness.agent:"
                            + agent.id().value(), agent.version()), tool), application, (invocation, effect) -> lookup(spec,
                    invocation));
            String policyDigest = EvidenceDigests.sha256(InternalMaterialCodec
                .encode(Map.of("implementationRef", "sha256:" + application, "releaseRef", release.digest(), "policy",
                                "READ_ONLY"), 4096)
                .bytes());
            DurableAgentHostPolicy policy = new DurableAgentHostPolicy(Optional.of(context -> CompletableFuture.completedFuture(
                            context.tool().effectKind() == EffectKind.READ_ONLY
                            ? DurableToolAdmissionDecision.accept()
                            : DurableToolAdmissionDecision.reject("read-only.required",
                                    "Only declared READ tools are permitted"))), Optional.empty(), policyDigest);
            DurableAgentDeployment draft = new DurableAgentDeployment(agent, AgentHarness.builder().build(), application,
                    List.of(model), List.of(read), policy);
            var modelSlot = release.credentialSlots().get(MODEL_CREDENTIAL);
            ResolvedModelBinding modelResolution = new ResolvedModelBinding(MODEL_BINDING, spec.model().endpointUri(),
                    spec.model().endpointAuthorityId(), spec.model().accountId(), MODEL_CREDENTIAL,
                    spec.model().credential(), modelSlot.resolverContract().content().digest(), modelSlot.audience());
            var resourceSlot = release.credentialSlots().get(RESOURCE_CREDENTIAL);
            ResourceBinding resource = new ResourceBinding(RESOURCE, spec.source().authorityId(),
                    spec.source().tenantId(), spec.source().applicationId(), "published-documents", "release-documents",
                    RESOURCE_CREDENTIAL, new CredentialRef("release-content", release.digest().substring(7)),
                    resourceSlot.resolverContract().content().digest(), resourceSlot.audience());
            ExecutionRegistration registration = new ExecutionRegistration(release.digest(), Map.of(RESOURCE, resource),
                    Map.of(MODEL_BINDING, modelResolution), release.policies().context().configuration(),
                    Map.of(MODEL_BINDING,
                            new ExecutionRegistration.ModelRoute(model.model().provider(), model.model().modelId(),
                                    "sha256:" + model.implementationDigest())),
                    Map.of(TOOL,
                            new ExecutionRegistration.ReadRoute(read.toolName(), read.tool().provider(),
                                    "sha256:" + read.implementationDigest(), RESOURCE)));
            registration.validateRelease(release);
            DurableAgentDeployment deployment = draft.withExecutionRegistration(registration);
            PublishedRelease publication = PublishedRelease.of(release.bytes(), prepared.closure(), deployment);
            ReadResourceContract contract = (ReadResourceContract) release.resourceContracts().get(RESOURCE);
            return new ReadDefinition(resources, deployment, publication,
                    List.of(
                            new EffectDisclosure.OwnerReadGrant(release, TOOL, RESOURCE,
                                    contract.contract().content().digest(), RESOURCE_CREDENTIAL)));
        } catch (RuntimeException | Error failure) {
            try {
                resources.close();
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    public PublishedRelease publication() {
        return publication;
    }

    public DurableAgentDeployment deployment() {
        return deployment;
    }

    public List<EffectDisclosure.OwnerReadGrant> disclosureGrants() {
        return disclosure;
    }

    @Override
    public void close() {
        resources.close();
    }

    static ToolResult lookup(ReadReleaseSpec spec, ToolInvocation invocation) {
        if (!TOOL.equals(invocation.toolName())) {
            return ToolResult.failure("document.invalid-input", "Invalid document request");
        }
        try {
            var input = ReleaseSpecJson.object(StrictJsonReader
                        .read(invocation.input().raw().getBytes(StandardCharsets.UTF_8), 4096)
                        .root(), Set.of("documentId"));
            String id = ReleaseSpecJson.string(input, "documentId");
            ReadReleaseSpec.Document document = spec.documents().get(id);
            if (document == null) {
                return ToolResult.failure("document.not-found", "No document with that ID in this Release");
            }
            String result = new String(ReleaseAuthoring.json(Map.of("documentId", id, "title", document.title(), "text",
                            document.text())), StandardCharsets.UTF_8);
            return ToolResult.successStructured(result, result);
        } catch (IllegalArgumentException malformed) {
            return ToolResult.failure("document.invalid-input", "Invalid document request");
        }
    }

    public static byte[] inputSchemaBytes() {
        return ReleaseAuthoring.json(Map.of("type", "object", "additionalProperties", false, "required",
                List.of("documentId"), "properties",
                Map.of("documentId", Map.of("type", "string", "pattern", "^[A-Za-z0-9._~-]{1,128}$"))));
    }

    public static byte[] outputSchemaBytes() {
        return ReleaseAuthoring.json(Map.of("type", "object", "additionalProperties", false, "required",
                List.of("documentId", "title", "text"), "properties",
                Map.of("documentId", Map.of("type", "string"), "title", Map.of("type", "string"), "text",
                        Map.of("type", "string"))));
    }
}
