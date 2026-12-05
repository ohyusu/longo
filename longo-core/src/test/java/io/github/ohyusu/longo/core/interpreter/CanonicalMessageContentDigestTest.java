package io.github.ohyusu.longo.core.interpreter;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class CanonicalMessageContentDigestTest {
    @Test
    void bindsContentOrderResourceAuthorityAndExactBytes() {
        ResourceDescriptor embedded = ResourceDescriptor.embedded("image/png", new byte[] {1, 2, 3});
        ResourceDescriptor reference = new ResourceDescriptor.Reference(URI.create("https://example.invalid/a.png"),
                "image/png", Optional.of(Instant.parse("2026-09-01T00:00:00Z")), Optional.of("a.png"));
        List<MessageContent> content =
                List.of(MessageContent.text("before"), MessageContent.resource(embedded), MessageContent.text("after"));

        CanonicalMessageContentDigest.Evidence evidence = CanonicalMessageContentDigest.capture(content);

        assertThat(evidence.parts()).isEqualTo(3);
        assertThat(evidence.textCharacters()).isEqualTo(11);
        assertThat(evidence.resources()).isEqualTo(1);
        assertThat(evidence.sha256()).matches("[0-9a-f]{64}");
        assertThat(CanonicalMessageContentDigest
            .capture(List.of(MessageContent.resource(embedded), MessageContent.text("before"),
                    MessageContent.text("after")))
            .sha256())
            .isNotEqualTo(evidence.sha256());
        assertThat(CanonicalMessageContentDigest
            .capture(List.of(MessageContent.text("before"), MessageContent.resource(reference),
                    MessageContent.text("after")))
            .sha256())
            .isNotEqualTo(evidence.sha256());
        assertThat(CanonicalMessageContentDigest
            .capture(List.of(MessageContent.text("before"),
                    MessageContent.resource(ResourceDescriptor.embedded("image/png", new byte[] {1, 2, 4})),
                    MessageContent.text("after")))
            .sha256())
            .isNotEqualTo(evidence.sha256());
    }
}
