package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class RecoveryControlProjectionTest {
    @Test
    void retainsOnlyTheCurrentExactRecoveryControlAndCompactsEarlierAttempts() {
        AgentMessage first = recovery("recovery-first", "OLD CONTROL\n" + "objective ".repeat(1_000));
        AgentMessage orphanOne = recovery("recovery-orphan-one", "DUPLICATE ONE");
        AgentMessage orphanTwo = recovery("recovery-orphan-two", "DUPLICATE TWO");
        AgentMessage latest = recovery("recovery-latest", "当前恢复控制：后续使用简体中文");
        List<AgentMessage> canonical = List.of(AgentMessage.system(MessageId.of("system"), "system"),
                AgentMessage.user(MessageId.of("objective"), "original objective"), first,
                AgentMessage.assistant(MessageId.of("attempt-work"), "inspected workspace", List.of()), orphanOne,
                orphanTwo, latest);

        List<AgentMessage> projected = project(canonical);

        assertThat(projected).hasSize(5);
        assertThat(projected)
            .extracting(message -> message.id().value())
            .containsExactly("system", "objective", "recovery-first", "attempt-work", "recovery-latest");
        assertThat(projected.get(2).requireTextOnly())
            .contains("Earlier automatic recovery attempt")
            .doesNotContain("objective objective");
        assertThat(projected.get(2).metadata()).containsEntry(RecoveryControlProjection.COMPACTED_METADATA, "true");
        assertThat(projected.get(4)).isSameAs(latest);
        assertThat(first.requireTextOnly()).startsWith("OLD CONTROL");
        assertThat(canonical).hasSize(7);
    }

    @Test
    void compactsTheLastRecoveryControlAfterARealUserFollowUp() {
        AgentMessage recovery = recovery("recovery", "repeated full task brief");
        AgentMessage followUp = AgentMessage.user(MessageId.of("follow-up"), "只修复界面状态");
        List<AgentMessage> projected = project(List.of(AgentMessage.system(MessageId.of("system"), "system"),
                AgentMessage.user(MessageId.of("objective"), "original objective"), recovery,
                AgentMessage.assistant(MessageId.of("work"), "work completed", List.of()), followUp));

        assertThat(projected).hasSize(5);
        assertThat(projected.get(2).metadata()).containsEntry(RecoveryControlProjection.COMPACTED_METADATA, "true");
        assertThat(projected.get(4)).isSameAs(followUp);
    }

    private static AgentMessage recovery(String id, String text) {
        return AgentMessage
            .builder(MessageId.of(id), MessageRole.USER)
            .text(text)
            .metadata(Map.of(AppProtocol.AUTOMATIC_RECOVERY_CONTROL_METADATA, "true"))
            .build();
    }

    private static List<AgentMessage> project(List<AgentMessage> messages) {
        HarnessStepContext context = HarnessStepContext
            .builder(AgentId.of("test-agent"), RunId.of("test-run"), TurnId.of("test-turn"),
                    Instant.parse("2026-08-29T00:00:00Z"))
            .conversation(messages)
            .build();
        return new RecoveryControlProjection().project(messages, context).toCompletableFuture().join();
    }
}
