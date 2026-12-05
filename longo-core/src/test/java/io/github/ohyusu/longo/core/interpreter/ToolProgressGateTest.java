package io.github.ohyusu.longo.core.interpreter;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.ToolProgress;
import io.github.ohyusu.longo.core.ExecutionIdGenerator;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;

class ToolProgressGateTest {
    @Test
    void boundsValidatesAndSealsDisposableProgress() {
        ReplayEventPublisher<AgentEvent> publisher = new ReplayEventPublisher<>(Runnable::run);
        List<AgentEvent> observed = subscribe(publisher);
        RunEventEmitter emitter = new RunEventEmitter(RunId.of("run_1"), Clock.systemUTC(), ExecutionIdGenerator.uuid(),
                publisher, 1_024, 1_000_000);
        ToolProgressGate gate = new ToolProgressGate(emitter, TurnId.of("turn_1"), ToolCallId.of("call_1"));

        gate.accept(new ToolProgress("command.output", Map.of("stdoutBytes", "1")));
        gate.accept(new ToolProgress("INVALID", Map.of()));
        gate.accept(new ToolProgress("command.output", Map.of("payload", "x".repeat(2_049))));
        for (int index = 0; index < 200; index++) {
            gate.accept(new ToolProgress("command.output", Map.of("stdoutBytes", Integer.toString(index + 2))));
        }
        gate.close();
        gate.accept(new ToolProgress("command.output", Map.of("stdoutBytes", "late")));

        assertThat(observed).hasSize(ToolProgressGate.MAX_EVENTS);
        assertThat(observed).allSatisfy(event -> {
            assertThat(event.code()).isEqualTo(AgentEventCodes.TOOL_PROGRESS);
            assertThat(event.turnId()).contains(TurnId.of("turn_1"));
            assertThat(event.toolCallId()).contains(ToolCallId.of("call_1"));
            assertThat(event.attributes()).containsEntry("progressKind", "command.output");
        });
        assertThat(observed.get(0).attributes()).containsEntry("stdoutBytes", "1");
        assertThat(observed.get(observed.size() - 1).attributes()).doesNotContainValue("late");
    }

    @Test
    void disposableProgressCannotMakeAuthoritativeProjectionIncomplete() {
        ReplayEventPublisher<AgentEvent> publisher = new ReplayEventPublisher<>(Runnable::run);
        RunEventEmitter emitter =
                new RunEventEmitter(RunId.of("run_2"), Clock.systemUTC(), ExecutionIdGenerator.uuid(), publisher, 8, 1);
        ToolProgressGate gate = new ToolProgressGate(emitter, TurnId.of("turn_2"), ToolCallId.of("call_2"));

        for (int index = 0; index < 20; index++) {
            gate.accept(new ToolProgress("command.output", Map.of("stdoutBytes", Integer.toString(index))));
        }
        for (int index = 0; index < 5; index++) {
            emitter.emit(AgentEventCodes.TOOL_STARTED, TurnId.of("turn_2"), ToolCallId.of("call_2"), Map.of());
        }
        AgentEvent terminal = emitter.emitTerminal(AgentEventCodes.RUN_COMPLETED, Map.of());

        assertThat(terminal.attributes()).containsEntry("eventProjectionComplete", "true");
    }

    private static List<AgentEvent> subscribe(ReplayEventPublisher<AgentEvent> publisher) {
        List<AgentEvent> events = new ArrayList<>();
        publisher.subscribe(new Flow.Subscriber<>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(AgentEvent item) {
                events.add(item);
            }

            @Override
            public void onError(Throwable throwable) {}

            @Override
            public void onComplete() {}
        });
        return events;
    }
}
