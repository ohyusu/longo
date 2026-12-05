package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.core.ExecutionIdGenerator;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.EventCode;
import io.github.ohyusu.longo.api.identity.RunId;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.util.Map;
import java.util.List;
import java.util.ArrayList;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.model.ModelUsage;
import static org.assertj.core.api.Assertions.assertThat;

class RunEventEmitterTest {
    @Test
    void boundsRetainedEventCharactersAndPreservesTerminalCapacity() {
        ReplayEventPublisher<AgentEvent> publisher = new ReplayEventPublisher<>(Runnable::run);
        RunEventEmitter emitter =
                new RunEventEmitter(RunId.of("run_1"), Clock.systemUTC(), ExecutionIdGenerator.uuid(), publisher, 100, 1);
        Map<String, String> largeAttributes =
                Map.of("payload-1", "x".repeat(8_000), "payload-2", "x".repeat(8_000), "payload-3", "x".repeat(8_000));

        for (int index = 0; index < 6; index++) {
            emitter.emit(EventCode.of("test.progress"), largeAttributes);
        }

        emitter.emit(EventCode.of("test.progress"), largeAttributes);

        AgentEvent terminal = emitter.emitTerminal(EventCode.of("test.completed"), Map.of("termination", "COMPLETED"));
        assertThat(terminal.sequence()).isEqualTo(7);
        assertThat(terminal.code().value()).isEqualTo("test.completed");
        assertThat(terminal.attributes()).containsEntry("eventProjectionComplete", "false");
    }

    @Test
    void publishesFrozenCallUsageOnlyOnceBeforeTheTerminalEvent() {
        var publisher = new ReplayEventPublisher<AgentEvent>(Runnable::run);
        var emitter = new RunEventEmitter(RunId.of("usage-once"), Clock.systemUTC(),
                ExecutionIdGenerator.uuid(), publisher, 8, 100);
        var observations = List.of(new RunModelCallScope.CallUsage(TurnId.of("original-call"), true, false,
                ModelUsage.tokens(7, 3), 12, false));
        emitter.emitModelUsage(observations);
        emitter.emitModelUsage(observations);
        AgentEvent terminal = emitter.emitTerminal(EventCode.of("run.completed"), Map.of());
        assertThat(terminal.sequence()).isEqualTo(2);
        assertThat(terminal.attributes()).containsEntry("eventProjectionComplete", "true");
    }

    @Test
    void omittedCallUsageMarksTheProjectionIncompleteAndPreservesTheTerminalSlot() {
        var publisher = new ReplayEventPublisher<AgentEvent>(Runnable::run);
        var emitter = new RunEventEmitter(RunId.of("usage-bounded"), Clock.systemUTC(),
                ExecutionIdGenerator.uuid(), publisher, 8, 100);
        var observations = new ArrayList<RunModelCallScope.CallUsage>();
        for (int index = 0; index < 9; index++) observations.add(new RunModelCallScope.CallUsage(
                TurnId.of("call-" + index), true, false, ModelUsage.tokens(1, 1), 1, false));
        emitter.emitModelUsage(observations);
        AgentEvent terminal = emitter.emitTerminal(EventCode.of("run.completed"), Map.of("logicalModelCalls", "9"));
        assertThat(terminal.sequence()).isEqualTo(8);
        assertThat(terminal.attributes()).containsEntry("eventProjectionComplete", "false")
                .containsEntry("logicalModelCalls", "9");
    }
}
