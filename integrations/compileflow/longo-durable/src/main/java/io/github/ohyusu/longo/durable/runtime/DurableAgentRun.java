package io.github.ohyusu.longo.durable.runtime;

import io.github.ohyusu.longo.api.identity.RunId;
import com.alibaba.compileflow.durable.api.run.ProcessRun;
import java.util.Objects;

/**
 * Agent identity plus the authoritative sanitized Durable Process view.
 */
public record DurableAgentRun(RunId id, ProcessRun process) {
    /**
     * Validates the single shared Agent/Process identity scalar.
     *
     * @param id Agent view of the run identity
     * @param process authoritative Durable Process view
     */
    public DurableAgentRun {
        id = Objects.requireNonNull(id, "id");
        process = Objects.requireNonNull(process, "process");
        if (!id.value().equals(process.runId().value())) {
            throw new IllegalArgumentException("Agent and Process run identities must share one scalar");
        }
    }
}
