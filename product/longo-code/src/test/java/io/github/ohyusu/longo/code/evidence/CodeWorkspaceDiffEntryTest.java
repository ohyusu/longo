package io.github.ohyusu.longo.code.evidence;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CodeWorkspaceDiffEntryTest {
    @Test
    void exposesStableProductCodesWithoutDiscardingAuthoritativeEvidence() {
        for (String code : List.of(CodeWorkspaceDiffEntry.OPENING_CONTENT_UNAVAILABLE,
                CodeWorkspaceDiffEntry.CURRENT_CONTENT_UNAVAILABLE, CodeWorkspaceDiffEntry.LINE_BUDGET_EXCEEDED,
                CodeWorkspaceDiffEntry.ARTIFACT_RETENTION_FAILED, CodeWorkspaceDiffEntry.DIFF_UNAVAILABLE)) {
            CodeWorkspaceDiffEntry entry = unavailable(code, "An explanation independent of the stable code");
            assertThat(entry.unavailableReasonCode()).isEqualTo(code);
            assertThat(entry.unavailableReason()).isEqualTo("An explanation independent of the stable code");
        }
    }

    @Test
    void rejectsReasonsOutsideTheProductDomain() {
        assertThatThrownBy(() -> unavailable("code.not-a-diff-reason", "An explanation"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> unavailable("", "An explanation"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    private static CodeWorkspaceDiffEntry unavailable(String code, String explanation) {
        return new CodeWorkspaceDiffEntry("src/Main.java", "a".repeat(64), "b".repeat(64), -1, -1, "", "", 0, false,
                code, explanation);
    }
}
