package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class TaskCriterionEvidenceProjectionTest {
    private static final String COMMAND_DIGEST = "a".repeat(64);
    private static final String WORKSPACE_DIGEST = "b".repeat(64);

    @Test
    void verifiesOnlyExplicitBindingsFromTheExactTaskBriefRevision() {
        AppProtocol.TaskBriefReadResult brief = brief(3);
        AppProtocol.TaskCriterionEvidenceResult result = CodeRunEvidenceProjection.criterionEvidence(brief, evidence(3, true));

        assertThat(result.briefRevision()).isEqualTo(3);
        assertThat(result.runId()).isEqualTo("run-criterion");
        assertThat(result.criteria())
            .extracting(AppProtocol.TaskCriterionEvidence::status)
            .containsExactly(AppProtocol.TaskCriterionEvidenceStatus.VERIFIED,
                    AppProtocol.TaskCriterionEvidenceStatus.UNKNOWN);
        assertThat(result.criteria().get(0))
            .extracting(AppProtocol.TaskCriterionEvidence::reasonCode, AppProtocol.TaskCriterionEvidence::commandDigest,
                    AppProtocol.TaskCriterionEvidence::workspaceDigest)
            .containsExactly("criterion.current-verification", COMMAND_DIGEST, WORKSPACE_DIGEST);
        assertThat(result.criteria().get(1).reasonCode()).isEqualTo("criterion.unbound");
    }

    @Test
    void keepsStaleOrIncompleteRunEvidenceUnknown() {
        AppProtocol.TaskBriefReadResult brief = brief(3);

        assertThat(CodeRunEvidenceProjection.criterionEvidence(brief, evidence(2, true)).criteria().get(0).reasonCode())
            .isEqualTo("criterion.brief-revision-mismatch");
        assertThat(CodeRunEvidenceProjection.criterionEvidence(brief, evidence(3, false)).criteria().get(0).reasonCode())
            .isEqualTo("criterion.current-verification-unavailable");
    }

    private static AppProtocol.TaskBriefReadResult brief(long revision) {
        return new AppProtocol.TaskBriefReadResult("session-criterion", revision, "Keep the reviewed change correct",
                List.of(new AppProtocol.TaskBriefItem("checks", "The current project checks pass",
                                AppProtocol.TaskCriterionEvidenceBinding.CURRENT_VERIFICATION),
                        new AppProtocol.TaskBriefItem("semantic", "The behavior matches the product intent")),
                List.of(new AppProtocol.TaskBriefItem("scope", "Change only the selected file")), "2026-08-26T08:00:00Z");
    }

    private static AppProtocol.SessionRunEvidenceResult evidence(long briefRevision, boolean admitted) {
        Map<String, Object> verification = Map.of("admitted", admitted, "relation", "CURRENT", "scopeComplete", true,
                "evidenceComplete", true, "commandDigest", COMMAND_DIGEST, "workspaceDigest", WORKSPACE_DIGEST);
        AppProtocol.SessionRunEvidence item = new AppProtocol.SessionRunEvidence(4, "run-criterion",
                "2026-08-26T08:01:00Z", AppProtocol.SessionRunTerminalType.COMPLETED,
                Map.of("taskBriefRevision", briefRevision, "status", "COMPLETED", "verification", verification));
        return new AppProtocol.SessionRunEvidenceResult("session-criterion", true, 4, 5, List.of(item), false, 0);
    }
}
