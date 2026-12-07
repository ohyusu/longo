package io.github.ohyusu.longo.api;

import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.tool.ToolInputContract;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ContentAlgebraContractTest {
    private static final Instant EXPIRY = Instant.parse("2026-08-24T12:00:00Z");

    @Test
    void grammarDefinitionsPreserveLiteralWhitespace() {
        for (String definition : List.of(" foo ", " ", "\nfoo\n", "foo")) {
            var contract = ToolInputContract.grammar(ToolInputContract.GrammarSyntax.REGEX,
                    definition);
            assertThat(contract.grammar().orElseThrow().definition()).isEqualTo(definition);
        }
        assertThatThrownBy(() -> ToolInputContract.grammar(ToolInputContract.GrammarSyntax.REGEX,
                ""))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void preservesOrderedProductionContentAndDistinctResourceIdentities() {
        ResourceDescriptor.Embedded embedded = ResourceDescriptor.embedded("image/png", new byte[] {1, 2, 3});
        ResourceDescriptor.Reference reference = new ResourceDescriptor.Reference(URI.create(
                        "https://assets.example.test/input.pdf"), "application/pdf", Optional.of(EXPIRY),
                Optional.of("input.pdf"));
        ResourceDescriptor.ProviderOwned provider =
                new ResourceDescriptor.ProviderOwned("openai", "file_123", "application/pdf", Optional.empty());
        List<MessageContent> content = List.of(MessageContent.text("before"), MessageContent.resource(embedded),
                MessageContent.text("after"), MessageContent.resource(reference), MessageContent.resource(provider));

        AgentMessage message = AgentMessage.user(MessageId.of("message_1"), content);

        assertThat(message.content()).containsExactlyElementsOf(content);
        assertThat(List.of(embedded, reference, provider)).doesNotHaveDuplicates();
        assertThatThrownBy(message::requireTextOnly).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void embeddedByteLengthDoesNotWeakenResourceOwnership() {
        byte[] original = new byte[] {1, 2, 3};
        var resource = ResourceDescriptor.embedded("application/octet-stream", original);
        original[0] = 9;
        byte[] copy = resource.data();
        copy[1] = 9;
        assertThat(resource.byteLength()).isEqualTo(3);
        assertThat(resource.data()).containsExactly(1, 2, 3);
        assertThat(ResourceDescriptor.embedded("application/octet-stream", new byte[0]).byteLength()).isZero();
    }

    @Test
    void rejectsAbsentContentAndKeepsEmptyTextDistinctFromResourceContent() {
        AgentMessage empty = AgentMessage.user(MessageId.of("empty"), "");
        AgentMessage resource = AgentMessage.user(MessageId.of("resource"),
                List.of(MessageContent.resource(ResourceDescriptor.embedded("image/png", new byte[] {1}))));

        assertThatThrownBy(() -> AgentMessage
            .builder(MessageId.of("absent"), MessageRole.USER)
            .build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("content or Tool calls");
        assertThat(empty.content()).containsExactly(MessageContent.text(""));
        assertThat(resource.content()).isNotEqualTo(empty.content());
    }

    @Test
    void toolResultResourcesRemainNarrowAndBounded() {
        ResourceDescriptor.Reference reference = new ResourceDescriptor.Reference(URI.create(
                        "https://assets.example.test/result.png"), "image/png", Optional.empty(), Optional.empty());
        ToolResultPayload payload = ToolResultPayload.of(List.of(new ToolResultPayload.Text("thumbnail"),
                        new ToolResultPayload.Resource(reference)), Optional.empty());

        assertThat(payload.parts()).hasSize(2);
        assertThatThrownBy(payload::requireTextOnly).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new ToolResultPayload.Resource(
                new ResourceDescriptor.ProviderOwned("openai", "file_1", "image/png", Optional.empty())))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Provider-owned");
        assertThatThrownBy(() -> ResourceDescriptor.embedded("application/octet-stream",
                new byte[16 * 1_024 * 1_024 + 1]))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("16777216");
    }

    @Test
    void referenceIsOnlyAnAbsoluteLocatorAndMakesNoByteIdentityClaim() {
        ResourceDescriptor.Reference reference = new ResourceDescriptor.Reference(URI.create(
                        "https://assets.example.test/current"), "application/octet-stream", Optional.empty(),
                Optional.empty());

        assertThat(reference.uri()).hasToString("https://assets.example.test/current");
        assertThatThrownBy(() -> new ResourceDescriptor.Reference(URI.create("relative/file"), "application/pdf",
                Optional.empty(), Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("absolute");
    }
}
