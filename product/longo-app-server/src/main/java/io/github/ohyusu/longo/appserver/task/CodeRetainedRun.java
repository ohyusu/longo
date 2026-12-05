package io.github.ohyusu.longo.appserver.task;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.code.CodeAgentRun;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.Objects;

/**
 * A Host-restored observation of the original Run, never a new admission.
 */
public record CodeRetainedRun(SessionId sessionId, MessageId inputId, CodeRunIntent intent, CodeTask task,
        CodeAgentRun run) {
    public CodeRetainedRun {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(inputId, "inputId");
        Objects.requireNonNull(intent, "intent");
        Objects.requireNonNull(task, "task");
        Objects.requireNonNull(run, "run");
    }
}
