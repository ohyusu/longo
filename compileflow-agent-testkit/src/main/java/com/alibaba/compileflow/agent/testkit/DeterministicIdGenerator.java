package com.alibaba.compileflow.agent.testkit;

import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.core.AgentIdGenerator;

import java.util.concurrent.atomic.AtomicLong;

/** Monotonic, reproducible identities for conformance and snapshot tests. */
public final class DeterministicIdGenerator implements AgentIdGenerator {

    private final AtomicLong runs = new AtomicLong();
    private final AtomicLong messages = new AtomicLong();
    private final AtomicLong events = new AtomicLong();
    private final AtomicLong approvals = new AtomicLong();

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

    @Override
    public String newApprovalId() {
        return "approval_" + approvals.incrementAndGet();
    }
}
