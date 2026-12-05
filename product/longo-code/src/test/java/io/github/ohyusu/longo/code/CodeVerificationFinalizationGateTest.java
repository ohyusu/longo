package io.github.ohyusu.longo.code;

import io.github.ohyusu.longo.api.message.MessageRole;
import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CodeVerificationFinalizationGateTest {
    @Test
    void continuationBudgetIsBoundToItsExactReasonAndCurrentUserBoundary() {
        AgentMessage user = AgentMessage.user(MessageId.of("user"), "Do the task");
        AgentMessage continuation = AgentMessage
            .builder(MessageId.of("continuation"), MessageRole.SYSTEM)
            .text("Run a relevant check")
            .metadata(Map.of("runtime.input.kind", "finalization-continuation", "finalization.reason-code",
                    CodeVerificationFinalizationGate.REASON_CODE))
            .build();

        assertThat(CodeVerificationFinalizationGate.alreadyContinued(List.of(user, continuation))).isTrue();
        assertThat(CodeVerificationFinalizationGate.alreadyContinued(List.of(continuation, user))).isFalse();
        assertThat(CodeVerificationFinalizationGate.alreadyContinued(List.of(user))).isFalse();
        AgentMessage otherContinuation = AgentMessage
            .builder(MessageId.of("other-continuation"), MessageRole.SYSTEM)
            .text("Other continuation")
            .metadata(Map.of("runtime.input.kind", "finalization-continuation", "finalization.reason-code", "other"))
            .build();
        assertThat(CodeVerificationFinalizationGate.alreadyContinued(List.of(user, otherContinuation))).isFalse();
    }

    @Test
    void recognizesAnExplicitVerificationLimitationWithoutAnotherModelTurn() {
        assertThat(CodeVerificationFinalizationGate.reportsVerificationGap("The change remains unverified")).isTrue();
        assertThat(CodeVerificationFinalizationGate.reportsVerificationGap("修改已完成，但尚未验证")).isTrue();
        assertThat(CodeVerificationFinalizationGate.reportsVerificationGap("Implemented and tested")).isFalse();
    }
}
