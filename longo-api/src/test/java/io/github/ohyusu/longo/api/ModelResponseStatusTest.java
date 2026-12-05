package io.github.ohyusu.longo.api;

import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ModelResponseStatusTest {
    @Test
    void mapsOnlyKnownCompleteReasonsToComplete() {
        assertThat(ModelResponseStatus.fromFinishReason("stop")).isEqualTo(ModelResponseStatus.COMPLETE);
        assertThat(ModelResponseStatus.fromFinishReason("tool_calls")).isEqualTo(ModelResponseStatus.COMPLETE);
        assertThat(ModelResponseStatus.fromFinishReason("MAX_TOKENS")).isEqualTo(ModelResponseStatus.INCOMPLETE);
        assertThat(ModelResponseStatus.fromFinishReason("content-filter")).isEqualTo(ModelResponseStatus.REJECTED);
        assertThat(ModelResponseStatus.fromFinishReason("future_reason")).isEqualTo(ModelResponseStatus.UNKNOWN);
        assertThat(ModelResponseStatus.fromFinishReason(" ")).isEqualTo(ModelResponseStatus.UNKNOWN);
    }
}
