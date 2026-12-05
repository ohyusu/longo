package io.github.ohyusu.longo.appserver.protocol;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.util.List;
import org.junit.jupiter.api.Test;

class WorkspaceRevertProtocolContractTest {
    private static final String OPERATION = "11111111-1111-1111-1111-111111111111";
    private static final String OTHER = "22222222-2222-2222-2222-222222222222";

    @Test
    void previewCannotProjectTheReceiptOfAnotherSessionOrRun() {
        for (var receipt : List.of(receipt(OPERATION, "other-session", "run"),
                receipt(OPERATION, "session", "other-run"))) {
            assertThatThrownBy(() -> new AppProtocol.WorkspaceRevertPreviewResult(
                    AppProtocol.WorkspaceRevertPreviewOutcome.ALREADY_REVERTED, "session", "run", "",
                    List.of(), List.of(), List.of(receipt), "", ""))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void settledResultCannotAcknowledgeAnotherOriginalOperationSessionOrRun() {
        for (var outcome : List.of(AppProtocol.WorkspaceRevertOutcome.REVERTED,
                AppProtocol.WorkspaceRevertOutcome.ALREADY_REVERTED)) {
            for (var receipt : List.of(receipt(OTHER, "session", "run"),
                    receipt(OPERATION, "other-session", "run"), receipt(OPERATION, "session", "other-run"))) {
                assertThatThrownBy(() -> new AppProtocol.WorkspaceRevertResult(outcome, OPERATION, "session", "run",
                        List.of(receipt), "", "")).isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    private AppProtocol.WorkspaceRevertReceipt receipt(String operation, String session, String run) {
        return new AppProtocol.WorkspaceRevertReceipt(operation, session, run, 1, "2026-11-18T00:00:00Z");
    }
}
