package com.alibaba.compileflow.agent.core;

import com.alibaba.compileflow.agent.api.event.AgentEvent;
import com.alibaba.compileflow.agent.api.event.EventCode;
import com.alibaba.compileflow.agent.api.identity.RunId;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunEventEmitterTest {

    @Test
    void boundsRetainedEventCharactersAndPreservesTerminalCapacity() {
        ReplayEventPublisher<AgentEvent> publisher =
                new ReplayEventPublisher<>(Runnable::run);
        RunEventEmitter emitter = new RunEventEmitter(
                RunId.of("run_1"),
                Clock.systemUTC(),
                AgentIdGenerator.uuid(),
                publisher,
                100,
                1);
        Map<String, String> largeAttributes =
                Map.of("payload", "x".repeat(8_192));

        for (int index = 0; index < 6; index++) {
            emitter.emit(EventCode.of("test.progress"), largeAttributes);
        }

        assertThatThrownBy(() -> emitter.emit(
                EventCode.of("test.progress"), largeAttributes))
                .isInstanceOf(RunStop.class)
                .satisfies(failure -> assertThat(((RunStop) failure)
                        .reasonCode()).isEqualTo("budget.events"));

        AgentEvent terminal = emitter.emitTerminal(
                EventCode.of("test.completed"),
                Map.of("termination", "COMPLETED"));
        assertThat(terminal.sequence()).isEqualTo(7);
        assertThat(terminal.code().value()).isEqualTo("test.completed");
    }
}
