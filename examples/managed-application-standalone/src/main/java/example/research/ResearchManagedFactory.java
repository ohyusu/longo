package example.research;

import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.deepseek.DeepSeekChatCompletionsModel;
import io.github.ohyusu.longo.service.application.ManagedApplicationFactory;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Thin Managed adapter; ResearchAgent owns all shared business and provider behavior. */
public final class ResearchManagedFactory implements ManagedApplicationFactory {
    @Override public String definitionSchema() { return ResearchSpec.SCHEMA; }

    @Override public Description describe(byte[] originalDefinition) {
        ResearchSpec spec = ResearchSpec.read(originalDefinition);
        ResearchSpec.Model model = spec.model();
        return new Description(ResearchAgent.AGENT_ID, spec.definitionVersion(), spec.instructions(),
                new Model("deepseek", ResearchAgent.modelRuntimeId(spec), model.modelId(),
                        DeepSeekChatCompletionsModel.class, URI.create(model.endpointUri()), model.endpointAuthorityId(),
                        model.accountId(), new Credential(model.credentialAuthorityId(), model.credentialLogicalId()),
                        Duration.ofMillis(spec.modelResponseWindowMillis()), ModelCapabilities.toolCallingModel()),
                List.of(new ReadTool(ResearchAgent.searchSpec(), Duration.ofMillis(spec.toolTimeoutMillis()), ResearchAgent.RESOURCE_ID),
                        new ReadTool(ResearchAgent.readSpec(), Duration.ofMillis(spec.toolTimeoutMillis()), ResearchAgent.RESOURCE_ID)),
                List.of(new Resource(ResearchAgent.RESOURCE_ID,
                        "Complete immutable source catalog in this published Research definition; source URLs are citations, never fetched.")),
                Map.of(), Map.of(), Optional.empty());
    }

    @Override public Instance open(byte[] originalDefinition, Credentials credentials) {
        ResearchSpec spec = ResearchSpec.read(originalDefinition);
        var model = spec.model();
        ResearchAgent actual = ResearchAgent.open(spec,
                credentials.resolve(new Credential(model.credentialAuthorityId(), model.credentialLogicalId())));
        return new Instance(actual.agent(), actual);
    }
}
