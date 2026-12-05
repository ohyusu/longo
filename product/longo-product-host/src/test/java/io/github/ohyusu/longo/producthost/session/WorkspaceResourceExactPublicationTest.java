package io.github.ohyusu.longo.producthost.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.ohyusu.longo.producthost.statefile.OwnerPrivateStateFiles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class WorkspaceResourceExactPublicationTest {
    @TempDir
    Path root;

    @Test
    void reconfirmsDocumentsAboveTheResourcePlanBound() throws Exception {
        Path target = root.resolve("receipt.json");
        byte[] expected = document("original");

        WorkspaceResourcePreparation.writeExact(target, expected);
        WorkspaceResourcePreparation.writeExact(target, expected);

        assertThat(Files.readAllBytes(target)).isEqualTo(expected);
    }

    @Test
    void resumesTheOriginalLargeStagedDocument() throws Exception {
        Path target = root.resolve("receipt.json");
        Path temporary = root.resolve("receipt.json.preparing");
        byte[] expected = document("original");
        Files.write(temporary, expected);
        OwnerPrivateStateFiles.ownerOnlyFile(temporary);

        WorkspaceResourcePreparation.writeExact(target, expected);

        assertThat(Files.readAllBytes(target)).isEqualTo(expected);
        assertThat(temporary).doesNotExist();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void conflictingLargeDocumentsRemainUntouched(boolean published) throws Exception {
        Path target = root.resolve("receipt.json");
        Path original = published ? target : root.resolve("receipt.json.preparing");
        byte[] expected = document("original");
        Files.write(original, expected);
        OwnerPrivateStateFiles.ownerOnlyFile(original);

        assertThatThrownBy(() -> WorkspaceResourcePreparation.writeExact(target, document("different")))
                .isInstanceOf(IllegalStateException.class);
        assertThat(Files.readAllBytes(original)).isEqualTo(expected);
        if (!published) assertThat(target).doesNotExist();
    }

    private static byte[] document(String marker) {
        return ("{\"payload\":\"" + "x".repeat(WorkspaceResourcePlan.MAX_DOCUMENT_BYTES)
                + "\",\"marker\":\"" + marker + "\"}").getBytes(StandardCharsets.UTF_8);
    }
}
