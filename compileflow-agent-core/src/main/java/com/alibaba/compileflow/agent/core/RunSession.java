package com.alibaba.compileflow.agent.core;

import com.alibaba.compileflow.agent.api.event.AgentEventCodes;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.SessionId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.runtime.AgentCancellationException;
import com.alibaba.compileflow.agent.api.runtime.RunTermination;
import com.alibaba.compileflow.agent.api.session.SessionConflictException;
import com.alibaba.compileflow.agent.api.session.SessionAppendRejectedException;
import com.alibaba.compileflow.agent.api.session.SessionEntry;
import com.alibaba.compileflow.agent.api.session.SessionSnapshot;
import com.alibaba.compileflow.agent.api.session.SessionStore;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeoutException;

/** Maintains optimistic append state for one run's optional session. */
final class RunSession {

    private final SessionId sessionId;
    private final SessionStore store;
    private final RunId runId;
    private final Clock clock;
    private final RunEventEmitter events;
    private final CompletionStage<?> cancellationSignal;
    private long version;

    RunSession(
            SessionId sessionId,
            SessionStore store,
            RunId runId,
            Clock clock,
            RunEventEmitter events,
            CompletionStage<?> cancellationSignal) {
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
        this.store = Objects.requireNonNull(store, "store");
        this.runId = Objects.requireNonNull(runId, "runId");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.events = Objects.requireNonNull(events, "events");
        this.cancellationSignal = Objects.requireNonNull(
                cancellationSignal, "cancellationSignal");
    }

    List<AgentMessage> load(Instant deadline) {
        try {
            SessionSnapshot snapshot = BoundaryAwaiter.await(
                    store.load(sessionId),
                    deadline,
                    clock,
                    cancellationSignal);
            validateSnapshot(snapshot, "load");
            version = snapshot.version();
            return snapshot.entries().stream()
                    .map(SessionEntry::message)
                    .toList();
        } catch (TimeoutException timeout) {
            emitLoadFailed("session.load-timeout");
            throw new RunStop(
                    RunTermination.SESSION_FAILURE,
                    "session.load-timeout",
                    "Session load exceeded the run deadline");
        } catch (AgentCancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException failure) {
            emitLoadFailed("session.load-failed");
            throw new RunStop(
                    RunTermination.SESSION_FAILURE,
                    "session.load-failed",
                    "Session load failed: " + safeMessage(failure));
        }
    }

    void append(List<AgentMessage> messages, Instant deadline) {
        if (messages.isEmpty()) {
            return;
        }
        List<SessionEntry> entries = new ArrayList<>(messages.size());
        long sequence = version;
        for (AgentMessage message : messages) {
            try {
                sequence = Math.addExact(sequence, 1L);
            } catch (ArithmeticException overflow) {
                throw new RunStop(
                        RunTermination.SESSION_FAILURE,
                        "session.version-overflow",
                        "Session version cannot be incremented");
            }
            entries.add(new SessionEntry(
                    sequence,
                    runId,
                    message,
                    clock.instant(),
                    Map.of()));
        }
        if (cancellationSignal.toCompletableFuture().isDone()) {
            throw new AgentCancellationException(
                    "Agent run was cancelled before session append dispatch");
        }
        try {
            SessionSnapshot snapshot = BoundaryAwaiter.await(
                    store.append(sessionId, version, entries),
                    deadline,
                    clock,
                    cancellationSignal);
            validateSnapshot(snapshot, "append");
            long expectedVersion;
            try {
                expectedVersion = Math.addExact(
                        version, entries.size());
            } catch (ArithmeticException overflow) {
                throw new IllegalStateException(
                        "Session version overflowed after append", overflow);
            }
            if (snapshot.version() != expectedVersion) {
                throw new IllegalStateException(
                        "Session append returned version "
                                + snapshot.version() + " instead of "
                                + expectedVersion);
            }
            version = snapshot.version();
            events.emit(
                    AgentEventCodes.SESSION_APPENDED,
                    Map.of(
                            "sessionId", sessionId.value(),
                            "entryCount", Integer.toString(entries.size()),
                            "version", Long.toString(version)));
        } catch (TimeoutException timeout) {
            throw appendOutcomeUnknown(
                    "session.append-timeout-outcome-unknown",
                    "Session append timed out; commit outcome is unknown");
        } catch (AgentCancellationException cancelled) {
            throw appendOutcomeUnknown(
                    "session.append-cancelled-outcome-unknown",
                    "Session append was cancelled after dispatch; commit outcome is unknown");
        } catch (SessionConflictException conflict) {
            events.emit(
                    AgentEventCodes.SESSION_LOAD_FAILED,
                    Map.of(
                            "sessionId", sessionId.value(),
                            "reasonCode", "session.version-conflict"));
            throw new RunStop(
                    RunTermination.SESSION_FAILURE,
                    "session.version-conflict",
                    safeMessage(conflict));
        } catch (SessionAppendRejectedException rejected) {
            events.emit(
                    AgentEventCodes.SESSION_APPEND_REJECTED,
                    Map.of(
                            "sessionId", sessionId.value(),
                            "reasonCode", rejected.reasonCode()));
            throw new RunStop(
                    RunTermination.SESSION_FAILURE,
                    rejected.reasonCode(),
                    safeMessage(rejected));
        } catch (RunStop knownRuntimeStop) {
            // The append and returned snapshot were already proven. An event
            // budget failure after that point must not be relabeled as an
            // unknown session commit.
            throw knownRuntimeStop;
        } catch (RuntimeException failure) {
            throw appendOutcomeUnknown(
                    "session.append-outcome-unknown",
                    "Session append failed after dispatch; commit outcome is unknown: "
                            + safeMessage(failure));
        }
    }

    private void emitLoadFailed(String reasonCode) {
        events.emit(
                AgentEventCodes.SESSION_LOAD_FAILED,
                Map.of(
                        "sessionId", sessionId.value(),
                        "reasonCode", reasonCode));
    }

    private void validateSnapshot(
            SessionSnapshot snapshot, String operation) {
        Objects.requireNonNull(snapshot, "session " + operation + " snapshot");
        if (!snapshot.sessionId().equals(sessionId)) {
            throw new IllegalArgumentException(
                    "Session " + operation + " returned a different session ID");
        }
        long expectedSequence = 1L;
        for (SessionEntry entry : snapshot.entries()) {
            if (entry.sequence() != expectedSequence) {
                throw new IllegalArgumentException(
                        "Session " + operation
                                + " returned a non-contiguous sequence at "
                                + expectedSequence);
            }
            expectedSequence++;
        }
    }

    private RunStop appendOutcomeUnknown(String reasonCode, String message) {
        try {
            events.emit(
                    AgentEventCodes.SESSION_APPEND_OUTCOME_UNKNOWN,
                    Map.of(
                            "sessionId", sessionId.value(),
                            "reasonCode", reasonCode));
        } catch (RunStop eventBudgetExhausted) {
            // Never let observability pressure hide an uncertain commit.
            // The reserved terminal event still carries this reason code.
        }
        return new RunStop(
                RunTermination.SESSION_OUTCOME_UNKNOWN,
                reasonCode,
                message);
    }

    private static String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return failure.getClass().getSimpleName();
        }
        return message.length() <= 2_048
                ? message
                : message.substring(0, 2_048);
    }
}
