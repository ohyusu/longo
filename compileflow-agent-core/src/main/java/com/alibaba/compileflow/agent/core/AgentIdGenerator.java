package com.alibaba.compileflow.agent.core;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;

import java.util.UUID;

/** Injectable identity source for deterministic tests and distributed runners. */
public interface AgentIdGenerator {

    /** @return the default collision-resistant identity source */
    static AgentIdGenerator uuid() {
        return new AgentIdGenerator() {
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

            @Override
            public String newApprovalId() {
                return "approval_" + UUID.randomUUID();
            }
        };
    }

    /** @return a new run identity */
    RunId newRunId();

    /**
     * Creates a turn identity owned by a run.
     *
     * @param runId owning run
     * @param turnNumber one-based provider turn number
     * @return new turn identity
     */
    TurnId newTurnId(RunId runId, int turnNumber);

    /** @return a new message identity */
    MessageId newMessageId();

    /** @return a new event identity */
    String newEventId();

    /** @return a new approval identity */
    String newApprovalId();
}
