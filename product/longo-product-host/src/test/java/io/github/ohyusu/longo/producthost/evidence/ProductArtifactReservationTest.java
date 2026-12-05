package io.github.ohyusu.longo.producthost.evidence;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductArtifactReservationTest {
    private static final Instant NOW = Instant.parse("2026-11-18T00:00:00Z");
    private static final byte[] CONTENT = "ok".getBytes(StandardCharsets.UTF_8);
    @TempDir Path temporary;

    @Test
    void theLastObjectSlotIsReservedAcrossChunksAndStoreReopen() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path state = temporary.resolve("state/ui.json");
        ProductArtifactIngressStore store = store(workspace, state, NOW);
        String digest = sha256();
        List<AppProtocol.ProductArtifactStageResult> retained = new ArrayList<>();
        for (int index = 0; index < 255; index++) {
            retained.add(store.stage(stage("", "retained-" + index, digest, 0, CONTENT)));
        }
        AppProtocol.ProductArtifactStageResult last = store.stage(stage("", "last", digest, 0, new byte[] {'o'}));
        assertThat(last.complete()).isFalse();
        assertThat(last.receivedBytes()).isEqualTo(1);

        ProductArtifactIngressStore reopened = store(workspace, state, NOW.plusSeconds(1));
        assertThatThrownBy(() -> reopened.stage(stage("", "overflow", digest, 0, new byte[] {'o'})))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("quota");

        // Existing accepted uploads can finish even when every final object slot is reserved.
        AppProtocol.ProductArtifactStageResult completed = reopened.stage(
                stage(last.uploadId(), "last", digest, 1, new byte[] {'k'}));
        assertReadable(reopened, completed, digest);
        assertThatThrownBy(() -> reopened.stage(stage("", "still-full", digest, 0, CONTENT)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("quota");
        assertThat(reopened.delete(new AppProtocol.ProductArtifactDeleteParams(retained.get(0).artifactUri())).deleted())
                .isTrue();
        assertReadable(reopened, reopened.stage(stage("", "replacement", digest, 0, CONTENT)), digest);
    }

    @Test
    void activeUploadCapacityAndExpiryRemainIndependentOfRetainedObjects() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace"));
        Path state = temporary.resolve("state/ui.json");
        ProductArtifactIngressStore store = store(workspace, state, NOW);
        String digest = sha256();
        List<AppProtocol.ProductArtifactStageResult> pending = new ArrayList<>();
        for (int index = 0; index < 16; index++) {
            pending.add(store.stage(stage("", "pending-" + index, digest, 0, new byte[] {'o'})));
        }
        assertThatThrownBy(() -> store.stage(stage("", "overflow", digest, 0, new byte[] {'o'})))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("quota");
        AppProtocol.ProductArtifactStageResult completed = store.stage(
                stage(pending.get(0).uploadId(), "pending-0", digest, 1, new byte[] {'k'}));
        assertReadable(store, completed, digest);
        assertThat(store.stage(stage("", "new-slot", digest, 0, new byte[] {'o'})).complete()).isFalse();

        ProductArtifactIngressStore expired = store(workspace, state, NOW.plusSeconds(7_200));
        assertReadable(expired, expired.stage(stage("", "after-expiry", digest, 0, CONTENT)), digest);
        assertReadable(expired, completed, digest);
        assertThatThrownBy(() -> expired.stage(
                stage(pending.get(1).uploadId(), "pending-1", digest, 1, new byte[] {'k'})))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("absent or expired");
    }

    private static ProductArtifactIngressStore store(Path workspace, Path state, Instant now) {
        return new ProductArtifactIngressStore(state, workspace, Clock.fixed(now, ZoneOffset.UTC));
    }

    private static AppProtocol.ProductArtifactStageParams stage(
            String uploadId, String label, String digest, long offset, byte[] chunk) {
        return new AppProtocol.ProductArtifactStageParams(uploadId, "report", AppProtocol.ProductArtifactScope.WORKSPACE,
                "", label, "text/plain", CONTENT.length, digest, offset, Base64.getEncoder().encodeToString(chunk));
    }

    private static void assertReadable(ProductArtifactIngressStore store, AppProtocol.ProductArtifactStageResult result,
            String digest) {
        assertThat(result.complete()).isTrue();
        AppProtocol.ProductArtifactPageResult page = store.read(
                new AppProtocol.ProductArtifactReadParams(result.artifactUri(), 0, CONTENT.length)).orElseThrow();
        assertThat(Base64.getDecoder().decode(page.data())).isEqualTo(CONTENT);
        assertThat(page.sha256()).isEqualTo(digest);
        assertThat(page.endOfArtifact()).isTrue();
    }

    private static String sha256() throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(CONTENT));
    }
}
