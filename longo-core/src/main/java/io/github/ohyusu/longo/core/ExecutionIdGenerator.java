package io.github.ohyusu.longo.core;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import java.util.UUID;

/**
 * Injectable identity source for deterministic tests and distributed runners.
 */
public interface ExecutionIdGenerator {
    /**
     * {@return the default collision-resistant identity source}
     */
    static ExecutionIdGenerator uuid() {
        return new ExecutionIdGenerator() {
            @Override
            public RunId newRunId() {
                return RunId.of("run_" + UUID.randomUUID());
            }

            @Override
            public TurnId newTurnId(RunId runId, int turnNumber) {
                return TurnId.of(runId.value() + "_turn_" + turnNumber);
            }

            @Override
            public MessageId newMessageId() {
                return MessageId.of("msg_" + UUID.randomUUID());
            }

            @Override
            public String newEventId() {
                return "evt_" + UUID.randomUUID();
            }
        };
    }

    /**
     * {@return a new run identity}
     */
    RunId newRunId();

    /**
     * Creates a turn identity owned by a run.
     *
     * @param runId owning run
     * @param turnNumber one-based provider turn number
     * @return new turn identity
     */
    TurnId newTurnId(RunId runId, int turnNumber);

    /**
     * {@return a new message identity}
     */
    MessageId newMessageId();

    /**
     * {@return a new event identity}
     */
    String newEventId();
}
