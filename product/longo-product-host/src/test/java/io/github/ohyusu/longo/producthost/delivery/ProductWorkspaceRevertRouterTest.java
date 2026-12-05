package io.github.ohyusu.longo.producthost.delivery;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.evidence.ProductDeliveryRecoveryStore;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.producthost.session.WorkspaceRunLeases;
import io.github.ohyusu.longo.producthost.session.ProductWorkspaceOccupancy;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProductWorkspaceRevertRouterTest {
    @TempDir
    Path temporary;

    @Test
    void allWorkspaceRevertEntrypointsRespectAnOfflineAdmissionFromAnotherCatalog() throws Exception {
        Path workspace = Files.createDirectory(temporary.resolve("workspace")).toRealPath();
        Path catalog = temporary.resolve("router-catalog");
        ProductSessionStore sessions = store(catalog, workspace);
        ProductSessionStore owner = store(temporary.resolve("owner-catalog"), workspace);
        ProductWorkspaceRevertRouter router = new ProductWorkspaceRevertRouter(ignored -> ProductExecutionEnvironment.local(
                        workspace), catalog, new ProductRunEvidenceStore(catalog, workspace),
                new ProductDeliveryRecoveryStore(catalog, workspace), sessions);
        var preview = new AppProtocol.WorkspaceRevertPreviewParams("session-revert", "run-revert");
        var operation = new AppProtocol.WorkspaceRevertParams(UUID.randomUUID().toString(), "session-revert",
                "run-revert", "0".repeat(64));
        UUID occurrence = UUID.randomUUID();
        try (var lease = WorkspaceRunLeases.acquireRunLease(workspace)) {
            lease.retainAdmission(
                    new ProductWorkspaceOccupancy.Admission(occurrence, workspace, temporary.resolve("owner-catalog"),
                            temporary.resolve("control"), "generation", "{}"));
        }
        try {
            assertThatThrownBy(() -> router.preview(preview))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("active in this workspace");
            assertThatThrownBy(() -> router.apply(operation))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("active in this workspace");
            assertThatThrownBy(() -> router.reconcile(operation))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("active in this workspace");
            assertThat(catalog.resolve("workspace-revert-v1")).doesNotExist();
        } finally {
            try (var lease = WorkspaceRunLeases.resumeRunLease(workspace, occurrence)) {
                lease.releaseAdmission(occurrence);
            }
        }
        assertThat(router.preview(preview).outcome()).isEqualTo(AppProtocol.WorkspaceRevertPreviewOutcome.UNAVAILABLE);
        WorkspaceRunLeases.acquireRunLease(workspace).close();
    }

    private static ProductSessionStore store(Path catalog, Path workspace) {
        return new ProductSessionStore(catalog, workspace,
                new ProductModelProfile(ProductHostConfiguration.Provider.DEEPSEEK, "fixture", "off", 1_024, ProductModelProfile.OutputBudgetMode.FIXED));
    }
}
