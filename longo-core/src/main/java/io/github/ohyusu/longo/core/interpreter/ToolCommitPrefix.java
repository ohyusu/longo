package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.message.AgentMessage;

/**
 * Only an acknowledged prefix of a batch may advance the journal.
 * Results from siblings already dispatched still belong in the Run result.
 */
final class ToolCommitPrefix {
    private final CausalCommitter committer;
    private RuntimeException failure;

    ToolCommitPrefix(CausalCommitter committer) {
        this.committer = committer;
    }

    RuntimeException append(AgentMessage message, RuntimeException toolFailure) {
        if (failure != null) {
            return toolFailure;
        }
        try {
            committer.commitToolResult(message);
        } catch (RuntimeException rejected) {
            failure = rejected;
            if (toolFailure == null) {
                return rejected;
            }
            if (toolFailure != rejected) {
                toolFailure.addSuppressed(rejected);
            }
        }
        return toolFailure;
    }

    boolean outcomeUnknown() {
        return failure instanceof CausalCommitException commit && commit.outcomeUnknown();
    }
}
