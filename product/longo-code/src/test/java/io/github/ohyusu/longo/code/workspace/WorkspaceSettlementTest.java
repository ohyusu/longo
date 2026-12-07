package io.github.ohyusu.longo.code.workspace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkspaceSettlementTest {
    @TempDir
    Path root;

    @Test
    void unresolvedCommandDispatchCannotBeMistakenForSafeResourceSettlement() throws Exception {
        try (CodeWorkspace workspace = CodeWorkspace.open(root)) {
            synchronized (workspace.mutationLock()) {
                workspace.commandDispatchStarted();
            }
            assertThatThrownBy(workspace::requireMutationOpen)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("settlement is unconfirmed");
            workspace.stopMutationAdmission();
            assertThatThrownBy(workspace::awaitMutationSettlement)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ownership must be retained");
            // Only positive settlement evidence can clear the condition.
            workspace.commandSettlementConfirmed();
            assertThatCode(workspace::awaitMutationSettlement).doesNotThrowAnyException();
        }
    }

    @Test
    void stoppingMutationsPreservesTheWorkspaceForTerminalEvidence() throws Exception {
        try (CodeWorkspace workspace = CodeWorkspace.open(root)) {
            workspace.stopMutationAdmission();
            assertThatThrownBy(workspace::requireMutationOpen)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("no longer admits mutations");
            assertThatCode(workspace::settledProductSnapshot).doesNotThrowAnyException();
            assertThatCode(workspace::awaitMutationSettlement).doesNotThrowAnyException();
        }
    }
}
