package io.github.ohyusu.longo.appserver.session;

import io.github.ohyusu.longo.harness.session.SessionId;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * One project-scoped persisted coding-session summary exposed by a host.
 */
public record CodeSessionSummary(SessionId sessionId, String title, Instant updatedAt, long messageCount,
        String provider, String model, String reasoningEffort, int maxOutputTokens, CodeSessionCompletion completion,
        CodeSessionContinuation continuation, Optional<SessionId> forkedFromSessionId, long forkedFromVersion,
        CodeTaskOutcome taskOutcome, CodeExecutionEnvironmentKind executionEnvironment) {
    /**
     * Validates a bounded, non-empty session summary.
     *
     * @param sessionId persisted conversation identity
     * @param title bounded human-recognizable task title
     * @param updatedAt last committed session-data modification time
     * @param messageCount committed journal-entry count
     * @param provider Session-bound Provider identity
     * @param model Session-bound model identity
     * @param reasoningEffort optional Provider reasoning mode
     * @param maxOutputTokens Session-bound response token ceiling
     * @param completion shape of the latest committed Session entry
     * @param continuation Java-authoritative next continuation action
     * @param forkedFromSessionId immutable parent identity, when branched
     * @param forkedFromVersion exact parent snapshot version copied
     * @param taskOutcome product disposition of the latest terminal task
     */
    public CodeSessionSummary {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        title = Objects.requireNonNull(title, "title").trim();
        if (title.isEmpty() || title.length() > 160) {
            throw new IllegalArgumentException("title must contain 1-160 characters");
        }
        if (title
            .codePoints()
            .anyMatch(value -> (value >= Character.MIN_SURROGATE && value <= Character.MAX_SURROGATE)
                    || Character.isISOControl(value) || Character.getType(value) == Character.FORMAT)) {
            throw new IllegalArgumentException("title must not contain control or format characters");
        }
        updatedAt = Objects.requireNonNull(updatedAt, "updatedAt");
        if (messageCount < 1) {
            throw new IllegalArgumentException("messageCount must be positive");
        }
        provider = displayText(provider, "provider", 64, false);
        model = displayText(model, "model", 256, false);
        reasoningEffort = displayText(reasoningEffort, "reasoningEffort", 64, true);
        if (maxOutputTokens < 1 || maxOutputTokens > 1_000_000) {
            throw new IllegalArgumentException("maxOutputTokens must be in [1, 1000000]");
        }
        completion = Objects.requireNonNull(completion, "completion");
        continuation = Objects.requireNonNull(continuation, "continuation");
        taskOutcome = Objects.requireNonNull(taskOutcome, "taskOutcome");
        executionEnvironment = Objects.requireNonNull(executionEnvironment, "executionEnvironment");
        if ((completion == CodeSessionCompletion.COMPLETED) != (continuation == CodeSessionContinuation.NORMAL)) {
            throw new IllegalArgumentException(
                    "completed Sessions require NORMAL continuation; incomplete Sessions require recovery");
        }
        forkedFromSessionId = Objects.requireNonNull(forkedFromSessionId, "forkedFromSessionId");
        if (forkedFromSessionId.isPresent()) {
            if (forkedFromSessionId.orElseThrow().equals(sessionId)) {
                throw new IllegalArgumentException("a session cannot be forked from itself");
            }
            if (forkedFromVersion < 1 || forkedFromVersion > messageCount) {
                throw new IllegalArgumentException("forkedFromVersion must identify copied history");
            }
        } else if (forkedFromVersion != 0) {
            throw new IllegalArgumentException("root sessions must have forkedFromVersion zero");
        }
    }

    /**
     * Returns the same persisted Session facts with an evidence-backed latest task projection.
     */
    public CodeSessionSummary withTaskOutcome(CodeTaskOutcome outcome) {
        return withTaskOutcome(outcome, false);
    }

    /**
     * Preserves Session completion when an unknown Product disposition follows
     * a known completed Runtime. Uncertain delivery alone does not require
     * replaying the completed conversation turn.
     *
     * @param outcome evidence-backed latest Product disposition
     * @param runtimeCompleted whether matching retained evidence confirms Runtime completion
     */
    public CodeSessionSummary withTaskOutcome(CodeTaskOutcome outcome, boolean runtimeCompleted) {
        CodeSessionCompletion projectedCompletion = completion;
        CodeSessionContinuation projectedContinuation = continuation;
        if (outcome == CodeTaskOutcome.INCOMPLETE || outcome == CodeTaskOutcome.CANCELLED
                || (outcome == CodeTaskOutcome.UNKNOWN && !runtimeCompleted)) {
            /*
             * A streamed Assistant prefix is a valid committed message and can
             * therefore look structurally complete after an abrupt Host exit.
             * Version-bound Product run evidence is stronger than that tail
             * heuristic: partial work and unknown effects must remain
             * explicitly recoverable.
             */
            projectedCompletion = CodeSessionCompletion.INCOMPLETE;
            projectedContinuation = CodeSessionContinuation.RECOVERY_REQUIRED;
        }
        return new CodeSessionSummary(sessionId, title, updatedAt, messageCount, provider, model, reasoningEffort,
                maxOutputTokens, projectedCompletion, projectedContinuation, forkedFromSessionId, forkedFromVersion,
                outcome, executionEnvironment);
    }

    private static String displayText(String value, String name, int maximum, boolean optional) {
        String result = Objects.requireNonNull(value, name).trim();
        if ((!optional && result.isEmpty()) || result.length() > maximum
                || result
                    .codePoints()
                    .anyMatch(codePoint -> (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE)
                            || Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT)) {
            throw new IllegalArgumentException(name + " must be bounded and display-safe");
        }
        return result;
    }
}
