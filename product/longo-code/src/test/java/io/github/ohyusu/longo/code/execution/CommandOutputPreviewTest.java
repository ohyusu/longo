package io.github.ohyusu.longo.code.execution;

import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactKind;
import io.github.ohyusu.longo.code.workspace.ArtifactStore.ArtifactRef;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class CommandOutputPreviewTest {
    private static final ArtifactRef ARTIFACT = new ArtifactRef("a".repeat(32), ArtifactKind.COMMAND_OUTPUT,
            0, "b".repeat(64), Instant.EPOCH);

    @Test
    void malformedInteriorBytesDoNotDiscardAdjacentValidText() {
        assertThat(CommandOutputPreview.decodePrefix(new byte[] {'a', (byte) 0xff, 'b'})).isEqualTo("a�b");
        assertThat(CommandOutputPreview.decodeSuffix(new byte[] {'a', (byte) 0xff, 'b'})).isEqualTo("a�b");
    }

    @Test
    void incompleteCaptureWithoutAnOmissionPreservesACharacterSpanningTheHeadAndTail() {
        var preview = new CommandOutputPreview(2, 10);
        byte[] bytes = "a界b".getBytes(StandardCharsets.UTF_8);
        preview.append(bytes, 0, bytes.length);
        assertThat(preview.truncated()).isFalse();
        assertThat(preview.render(ARTIFACT, true)).startsWith("a界b\n")
                .contains("capture incomplete", ARTIFACT.uri()).doesNotContain("0 bytes omitted", "�");
    }

    @Test
    void omissionCountIncludesBothRemovedBoundaryFragments() {
        var preview = new CommandOutputPreview(2, 2);
        byte[] bytes = "a界x😀b".getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < bytes.length; i++) preview.append(bytes, i, 1);
        assertThat(preview.render(ARTIFACT, false)).startsWith("a\n").endsWith("\nb")
                .contains("8 bytes omitted").doesNotContain("�");
    }

    @Test
    void genuineMalformedBytesAtAnEdgeAreNotConfusedWithAnIncompleteCodePoint() {
        assertThat(CommandOutputPreview.decodePrefix(new byte[] {'a', (byte) 0xff})).isEqualTo("a�");
        assertThat(CommandOutputPreview.decodePrefix(new byte[] {'a', (byte) 0xe0, (byte) 0x80})).isEqualTo("a��");
        assertThat(CommandOutputPreview.decodeSuffix(new byte[] {(byte) 0xff, 'b'})).isEqualTo("�b");
    }

    @Test
    void removesSplitCodePointFragmentsWithoutLosingCompleteNeighbors() {
        byte[] bytes = "a😀b".getBytes(StandardCharsets.UTF_8);
        for (int i = 2; i <= 4; i++) {
            assertThat(CommandOutputPreview.decodePrefix(java.util.Arrays.copyOf(bytes, i))).isEqualTo("a");
            assertThat(CommandOutputPreview.decodeSuffix(java.util.Arrays.copyOfRange(bytes, i, bytes.length))).isEqualTo("b");
        }
        assertThat(CommandOutputPreview.decodePrefix(bytes)).isEqualTo("a😀b");
        assertThat(CommandOutputPreview.decodeSuffix(bytes)).isEqualTo("a😀b");
    }
}
