package io.github.ohyusu.longo.testkit;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.core.ExecutionIdGenerator;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Monotonic, reproducible identities for conformance and snapshot tests.
 */
public final class DeterministicExecutionIdGenerator implements ExecutionIdGenerator {
    private final AtomicLong runs = new AtomicLong();
    private final AtomicLong messages = new AtomicLong();
    private final AtomicLong events = new AtomicLong();

    @Override
    public RunId newRunId() {
        return RunId.of("run_" + runs.incrementAndGet());
    }

    @Override
    public TurnId newTurnId(RunId runId, int turnNumber) {
        return TurnId.of(runId.value() + "_turn_" + turnNumber);
    }

    @Override
    public MessageId newMessageId() {
        return MessageId.of("msg_" + messages.incrementAndGet());
    }

    @Override
    public String newEventId() {
        return "evt_" + events.incrementAndGet();
    }
}
