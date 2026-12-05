package io.github.ohyusu.longo.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ContentPayloadExactnessTest {
    @ParameterizedTest
    @ValueSource(strings = {" \n{\"amount\":9007199254740993.01}\r\n ", "\t1e400\n", " -0 ",
            "{\\\"x\\\":" + "\\\"\\\\u0061\\\"}",
            "{\"x\":\"a\"}", "\n null \t"})
    void structuredJsonIsExactTextIncludingFormattingAndBusinessNumberLexemes(String raw) {
        ToolResultPayload payload = ToolResultPayload.structured("presentation", raw);
        assertThat(payload.structuredJson()).contains(raw);
        assertThat(payload.requireTextOnly()).isEqualTo("presentation");
    }

    @Test
    void nonblankChecksDoNotStoreTrimmedCopies() {
        ResourceDescriptor.Embedded named =
                ResourceDescriptor.embedded("application/octet-stream", new byte[0], Optional.of("  report.bin \t"));
        assertThat(named.name()).contains("  report.bin \t");
        assertThatThrownBy(() -> ResourceDescriptor.embedded("application/octet-stream", new byte[0],
                Optional.of(" \t\n")))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ToolResultPayload.structured("text", " \t\n")).isInstanceOf(
                IllegalArgumentException.class);
    }

    @Test
    void providerIdentitiesKeepSpacesAndOnlyRejectEmptyValues() {
        ResourceDescriptor.ProviderOwned exact =
                new ResourceDescriptor.ProviderOwned(" provider ", " resource ", "application/pdf", Optional.empty());
        assertThat(exact.providerId()).isEqualTo(" provider ");
        assertThat(exact.resourceId()).isEqualTo(" resource ");
        ResourceDescriptor.ProviderOwned blank =
                new ResourceDescriptor.ProviderOwned(" \t", "\n ", "application/pdf", Optional.empty());
        assertThat(blank.providerId()).isEqualTo(" \t");
        assertThat(blank.resourceId()).isEqualTo("\n ");
        assertThatThrownBy(() -> new ResourceDescriptor.ProviderOwned("", "id", "application/pdf", Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResourceDescriptor.ProviderOwned("id", "", "application/pdf", Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void originalLengthIsValidatedBeforeWhitespaceCanHideOversizeValues() {
        assertThatThrownBy(() -> ResourceDescriptor.embedded("application/octet-stream", new byte[0],
                Optional.of(" " + "x".repeat(1024))))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResourceDescriptor.ProviderOwned(" " + "x".repeat(256), "id", "application/pdf",
                Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ToolResultPayload.structured("", " " + "x".repeat(4_194_304)))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void toolOwnedResourcesAndPartsKeepTheirExistingAuthorityAndOwnershipBoundaries() {
        ResourceDescriptor.ProviderOwned provider =
                new ResourceDescriptor.ProviderOwned("provider", "id", "application/pdf", Optional.empty());
        assertThatThrownBy(() -> new ToolResultPayload.Resource(provider)).isInstanceOf(IllegalArgumentException.class);
        List<ToolResultPayload.Part> parts =
                new ArrayList<>(List.of(new ToolResultPayload.Text("a"), new ToolResultPayload.Text("b")));
        ToolResultPayload payload = ToolResultPayload.of(parts, Optional.of(" {\"n\":1.0} "));
        parts.clear();
        assertThat(payload.parts()).hasSize(2);
        assertThat(payload.requireTextOnly()).isEqualTo("ab");
        assertThat(payload.structuredJson()).contains(" {\"n\":1.0} ");
        assertThatThrownBy(() -> payload.parts().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> ToolResultPayload.of(List.of(), Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void oversizedToolPartsAreRejectedBeforeCopyingOrReadingElements() {
        List<ToolResultPayload.Part> oversized = new AbstractList<>() {
            @Override
            public int size() {
                return Integer.MAX_VALUE;
            }

            @Override
            public ToolResultPayload.Part get(int index) {
                throw new AssertionError("Oversized Tool parts must be rejected before reading elements");
            }

            @Override
            public Object[] toArray() {
                throw new AssertionError("Oversized Tool parts must be rejected before allocating an array");
            }

            @Override
            public <T> T[] toArray(T[] target) {
                throw new AssertionError("Oversized Tool parts must be rejected before copying");
            }
        };
        assertThatThrownBy(() -> ToolResultPayload.of(oversized, Optional.empty()))
            .isInstanceOf(IllegalArgumentException.class);
    }
}
