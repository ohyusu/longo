package io.github.ohyusu.longo.core.causal;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultPayload;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ToolResultSemanticsTest {
    @Test
    void diagnosticTruncationPreservesUnicodeAndDoesNotChangeTheObservedPayload() {
        String observed = "x".repeat(2047) + "\uD83D\uDE00" + "remaining evidence";
        ToolResult result = ToolResult.terminalFailure("STOP", observed);
        var decision = (ToolResultSemantics.Stop) ToolResultSemantics.classify(result, true);
        assertThat(decision.reason()).isEqualTo("x".repeat(2047));
        assertThat(result.requireTextOnly()).isEqualTo(observed);
    }

    @Test
    void resourceOnlyUnknownHasABoundedDiagnosticAndRetainsItsPriorityOverCompletion() {
        var payload = ToolResultPayload.of(List.of(
                        new ToolResultPayload.Resource(ResourceDescriptor.embedded("image/png", new byte[] {1}))),
                Optional.empty());
        ToolResult result =
                ToolResult.of(ToolResult.Outcome.UNKNOWN, ToolResult.Disposition.STOP, payload, "UNKNOWN_WRITE",
                        Map.of());
        var decision = (ToolResultSemantics.Stop) ToolResultSemantics.classify(result, true);
        assertThat(decision.termination()).isEqualTo(RunTermination.TOOL_OUTCOME_UNKNOWN);
        assertThat(decision.reasonCode()).isEqualTo("UNKNOWN_WRITE");
        assertThat(decision.reason()).isNotBlank().hasSizeLessThanOrEqualTo(2048);
        assertThat(result.payload()).isSameAs(payload);
    }

    @Test
    void completionLimitAppliesToAllTextPartsTogetherBeforeConstructingTheFinalMessage() {
        String maximum = "x".repeat(4_194_304);
        ToolResult accepted = ToolResult.success(maximum);
        assertThat(ToolResultSemantics.classify(accepted, true)).isEqualTo(new ToolResultSemantics.Complete(maximum));
        var payload = ToolResultPayload.of(List.of(new ToolResultPayload.Text(maximum), new ToolResultPayload.Text("x")),
                Optional.empty());
        ToolResult oversized =
                ToolResult.of(ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, payload, "", Map.of());
        var stopped = (ToolResultSemantics.Stop) ToolResultSemantics.classify(oversized, true);
        assertThat(stopped.reasonCode()).isEqualTo("TOOL_COMPLETION_TOO_LARGE");
        assertThat(oversized.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        assertThat(oversized.payload()).isSameAs(payload);
    }
}
