package io.github.ohyusu.longo.example.managed;

import io.github.ohyusu.longo.service.application.release.OrderedRuntimeArtifacts;
import io.github.ohyusu.longo.service.application.release.PreparedRelease;
import io.github.ohyusu.longo.durable.material.*;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import io.github.ohyusu.longo.openai.OpenAiResponsesModel;
import io.github.ohyusu.longo.service.ManagedServiceMain;
import java.io.IOException;
import java.util.*;

/**
 * Authors the ordinary source-only READ application, with no refund or target authority.
 */
public final class ReadReleaseAuthor extends ReleaseAuthoring {
    private ReadReleaseAuthor(OrderedRuntimeArtifacts actual) {
        super(actual);
    }

    public static PreparedRelease prepare(ReadReleaseSpec spec, OrderedRuntimeArtifacts actual) {
        return new ReadReleaseAuthor(actual).author(Objects.requireNonNull(spec));
    }

    private PreparedRelease author(ReadReleaseSpec spec) {
        SchemaContent definition = material("definition", ReadReleaseSpec.SCHEMA, spec.bytes(), "application/json");
        SchemaContent environment = contract("read-environment",
                Map.of("databaseContract", "DEDICATED_SOURCE_POSTGRESQL", "resource", "IMMUTABLE_RELEASE_DOCUMENTS",
                        "qualification", "CONTROLLED_PREVIEW_NOT_PRODUCTION", "time", "UTC_INSTANT", "locale", "ROOT"));
        SchemaContent defaults = material("session-defaults", ReadDefinition.SESSION_DEFAULTS_SCHEMA,
                json(Map.of("contextPolicy", "AgentHarness default", "modelBinding", ReadDefinition.MODEL_BINDING,
                        "resourceBindings", List.of(ReadDefinition.RESOURCE))), "application/json");
        ModelBinding model = new ModelBinding(impl(OpenAiResponsesModel.class, "cfa.agent-model.v1"), "openai",
                spec.model().modelId(),
                contract("read-model-capability",
                        Map.of("toolCalling", true, "responseTransport", "NON_STREAMING_RESPONSES")),
                contract("read-model-options",
                        Map.of("responseWindowMillis", Long.toString(spec.modelResponseWindowMillis()), "sdkRetries",
                                "0", "streaming", false, "promptCacheKeyEnabled", false)),
                contract("read-model-endpoint",
                        Map.of("endpointUri", spec.model().endpointUri(), "endpointAuthorityId",
                                spec.model().endpointAuthorityId(), "accountId", spec.model().accountId())),
                ReadDefinition.MODEL_CREDENTIAL,
                contract("read-model-recovery", Map.of("kind", "MANUAL", "automaticAttempts", "1")),
                contract("read-model-cost",
                        Map.of("providerSpendAuthority", "EXTERNAL_PROVIDER_ACCOUNT", "providerTokenBudget",
                                "NOT_IMPLEMENTED_BY_THIS_REFERENCE_APP")));
        SchemaContent resourceContract = contract("read-document-resource",
                Map.of("kind", "IMMUTABLE_RELEASE_DOCUMENTS", "definitionRef", definition.content().digest(), "selector",
                        "EXACT_DOCUMENT_ID", "disclosure",
                        "CURRENT_SESSION_OWNER_READ_GOVERNS_COMPLETE_PUBLISHED_CATALOG"));
        ReadToolBinding tool = new ReadToolBinding(contract("read-document-tool",
                        Map.of("operation", ReadDefinition.TOOL, "writeAuthority", "NONE")),
                impl(ReadDefinition.class, "cfa.documents-read.v1"),
                impl(ReadDefinition.class, "cfa.documents-prepare.v1"),
                material("document-input", "cfa.example.document-input/v1", ReadDefinition.inputSchemaBytes(),
                        "application/json"),
                material("document-output", "cfa.example.document-output/v1", ReadDefinition.outputSchemaBytes(),
                        "application/json"), ReadDefinition.RESOURCE, ReadDefinition.RESOURCE_CREDENTIAL,
                contract("document-read-contract",
                        Map.of("input", "EXACT_DOCUMENT_ID", "output", "ORIGINAL_PUBLISHED_DOCUMENT", "filesystemLookup",
                                false, "networkLookup", false)), new ReadRecovery(1));
        Map<String, CredentialSlot> credentials = Map.of(ReadDefinition.MODEL_CREDENTIAL,
                new CredentialSlot(contract("read-model-credential",
                                Map.of("kind", "HOST_RESOLVED_SECRET", "credential",
                                        ReleaseSpecJson.credential(spec.model().credential()))),
                        ReadDefinition.MODEL_AUDIENCE, List.of(CredentialSlot.RequiredActions.MODEL_INFER)),
                ReadDefinition.RESOURCE_CREDENTIAL,
                new CredentialSlot(contract("read-document-credential",
                                Map.of("kind", "RETAINED_RELEASE_CONTENT_NO_SECRET", "access",
                                        "TRUSTED_DOMAIN_PUBLICATION")), ReadDefinition.RESOURCE_AUDIENCE,
                        List.of(CredentialSlot.RequiredActions.READ_RESOURCE)));
        Policies policies = new Policies(policy("read-step", Map.of("implementation", "AgentHarness default")),
                new PolicyBinding(impl(ReadDefinition.class, "cfa.read-policy.v1"), defaults),
                policy("read-approval", Map.of("kind", "REJECT_ALL_NON_READ_TOOLS", "respond", false)),
                policy("read-finalization", Map.of("implementation", "AgentHarness default")), Optional.empty(),
                Optional.empty());
        SchemaContent process;
        try (var input = DurableAgentProcess.class
            .getClassLoader()
            .getResourceAsStream("META-INF/longo/processes/durable-agent.tbbpm.xml")) {
            if (input == null) {
                throw new IllegalStateException("Bundled Longo Process is unavailable");
            }
            process = material("tbbpm", "compileflow.tbbpm.xml", input.readAllBytes(), "application/xml");
        } catch (IOException failure) {
            throw new IllegalStateException("Bundled Longo Process cannot be read");
        }
        SchemaContent recovery = contract("read-runtime-recovery",
                Map.of("kind", "CF_DURABLE_EFFECT_RECEIPTS", "frameSchema", "4", "providerUnknown", "MANUAL",
                        "readUnknown", "MANUAL"));
        register("submit-request", "cfa.submit-request/1");
        register("step-context", "cfa.durable-materialization-observation/1");
        register("conversation", "cfa.durable-effective-conversation/1");
        register("provider-options", "cfa.durable-provider-options/1");
        ReleaseManifest release = new ReleaseManifest(definition,
                new ExecutionArtifacts(actual.classpath(), impl(ManagedServiceMain.class, "cfa.managed-main.v1"),
                        platform(environment)), Map.of(ReadDefinition.MODEL_BINDING, model),
                Map.of(ReadDefinition.TOOL, tool), policies, Map.copyOf(codecs),
                new RuntimeContract("cfa.session.v1", "cf.durable.v1", process, List.copyOf(codecs.keySet()), recovery),
                Map.of(ReadDefinition.RESOURCE,
                        new ReadResourceContract(impl(ReadDefinition.class, "cfa.release-documents.v1"),
                                resourceContract, ReadDefinition.RESOURCE_CREDENTIAL)), credentials);
        MaterialJoins.release(release);
        return PreparedRelease.of(release, closure);
    }

    private PolicyBinding policy(String id, Map<String, ?> config) {
        return new PolicyBinding(impl(ReadDefinition.class, "cfa.read-policy.v1"), contract(id, config));
    }
}
