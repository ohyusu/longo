package io.github.ohyusu.longo.api;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.model.ModelCallOccurrence;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolResult;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class RuntimeEvidenceBoundaryTest {
    @Test
    void innerCarriersDoNotRenderContentOrIncrementalData() {
        String marker = "private-sentinel";
        for (Object item : List.of(MessageContent.text(marker), ToolInput.json(marker), ToolInput.freeForm(marker),
                ToolResult.success(marker).payload().parts().get(0), new ModelStreamEvent.OutputTextDelta(marker),
                new ModelStreamEvent.ToolCallDelta(0, marker, marker, marker, true),
                new ModelStreamEvent.ProviderEvent(marker, Map.of("key", marker)))) {
            assertThat(item.toString()).doesNotContain(marker);
        }
    }

    @Test
    void identicalAttemptNumbersCannotSettleADifferentCall() {
        var left = new ModelCallOccurrence();
        var right = new ModelCallOccurrence();
        var a = left.beginAttempt();
        var b = right.beginAttempt();
        right.settleKnown(a, false);
        right.settleKnown(new ModelCallOccurrence.Attempt(b.number()), false);
        assertThat(right.snapshot().phase()).isEqualTo(ModelCallOccurrence.Phase.IN_FLIGHT);
        right.settleUnknown(b);
        assertThat(right.snapshot().phase()).isEqualTo(ModelCallOccurrence.Phase.SETTLED_UNKNOWN);
    }
}
