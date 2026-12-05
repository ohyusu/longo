package io.github.ohyusu.longo.appserver.task;

import io.github.ohyusu.longo.governance.approval.ApprovalProvider;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.Objects;
import java.util.Optional;

/**
 * Complete, immutable Host input for opening one admitted code task.
 */
public record CodeTaskRequest(ApprovalProvider approvals, CodeQuestionProvider questions, Optional<SessionId> sessionId,
        CodeRunIntent intent, CodeApprovalPolicy approvalPolicy, CodeCollaborationMode collaborationMode) {
    public CodeTaskRequest {
        Objects.requireNonNull(approvals, "approvals");
        Objects.requireNonNull(questions, "questions");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(intent, "intent");
        Objects.requireNonNull(approvalPolicy, "approvalPolicy");
        Objects.requireNonNull(collaborationMode, "collaborationMode");
        if (intent != CodeRunIntent.NORMAL && collaborationMode != CodeCollaborationMode.DEFAULT) {
            throw new IllegalArgumentException("Recovery runs must use the default collaboration mode");
        }
    }

    public CodeTaskRequest(ApprovalProvider approvals, CodeQuestionProvider questions, Optional<SessionId> sessionId,
            CodeRunIntent intent, CodeApprovalPolicy approvalPolicy) {
        this(approvals, questions, sessionId, intent, approvalPolicy, CodeCollaborationMode.DEFAULT);
    }

    public static CodeTaskRequest normal(ApprovalProvider approvals) {
        return new CodeTaskRequest(approvals, CodeQuestionProvider.unavailable(), Optional.empty(), CodeRunIntent.NORMAL,
                CodeApprovalPolicy.REQUEST_APPROVAL, CodeCollaborationMode.DEFAULT);
    }

    public static CodeTaskRequest normal(ApprovalProvider approvals, SessionId sessionId) {
        return forSession(approvals, sessionId, CodeRunIntent.NORMAL);
    }

    public static CodeTaskRequest forSession(ApprovalProvider approvals, SessionId sessionId, CodeRunIntent intent) {
        return new CodeTaskRequest(approvals, CodeQuestionProvider.unavailable(), Optional.of(sessionId), intent,
                CodeApprovalPolicy.REQUEST_APPROVAL, CodeCollaborationMode.DEFAULT);
    }
}
