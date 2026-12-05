package io.github.ohyusu.longo.harness.session;

import java.util.LinkedHashMap;
import io.github.ohyusu.longo.api.RunLimits;
import java.util.function.Supplier;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.api.runtime.CancellationToken;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.core.interpreter.CausalCommitException;
import io.github.ohyusu.longo.core.interpreter.CausalCommitter;
import io.github.ohyusu.longo.core.interpreter.ToolDispatchPlan;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * One-run optimistic Session projection implementing the fixed causal boundary.
 */
final class SessionCausalCommitter implements CausalCommitter {
    private static final int MAX_REPAIR_TAIL = RunLimits.MAX_INPUT_MESSAGES + 1;
    private static final String DISPATCHABLE_CALLS = "toolDispatchableCalls";
    private static final String PARALLEL_LINKS = "toolParallelLinks";
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(100L);
    private final SessionId sessionId;
    private final SessionStore store;
    private final RunId runId;
    private final Instant deadline;
    private final CancellationToken cancellation;
    private final Clock clock;
    private final SessionBoundaryInvoker boundaries;
    private final List<AgentMessage> summarySourcePrefix;
    private final long monotonicDeadlineNanos;
    private long version;

    SessionCausalCommitter(SessionId sessionId, SessionStore store, RunId runId, Instant deadline,
            CancellationToken cancellation, Clock clock, SessionBoundaryInvoker boundaries,
            List<AgentMessage> summarySourcePrefix) {
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
        this.store = Objects.requireNonNull(store, "store");
        this.runId = Objects.requireNonNull(runId, "runId");
        this.deadline = Objects.requireNonNull(deadline, "deadline");
        this.cancellation = Objects.requireNonNull(cancellation, "cancellation");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.boundaries = Objects.requireNonNull(boundaries, "boundaries");
        this.summarySourcePrefix = List.copyOf(summarySourcePrefix);
        if (this.summarySourcePrefix.size() >= RunLimits.MAX_INPUT_MESSAGES)
            throw new IllegalArgumentException("Summary source exceeds the causal history bound");
        validateClosed(this.summarySourcePrefix);
        this.monotonicDeadlineNanos = monotonicDeadline(Duration.between(clock.instant(), deadline));
    }

    @Override
    public List<AgentMessage> loadPrior(int defaultHistoryLimit, int sourceHistoryLimit) {
        if (defaultHistoryLimit < 0 || sourceHistoryLimit < defaultHistoryLimit
                || sourceHistoryLimit > RunLimits.MAX_INPUT_MESSAGES) {
            throw new IllegalArgumentException("Invalid ordinary or source history bound");
        }
        SessionHead head = awaitRead(() -> store.head(sessionId), "session.load-head");
        requireHead(head);
        version = head.version();
        if (version == 0) {
            if (!summarySourcePrefix.isEmpty())
                throw known("context.source-prefix-changed", "Original Summary source is unavailable", null);
            return List.of();
        }
        int inspectionSize = (int) Math.min(version, MAX_REPAIR_TAIL);
        long first = version - inspectionSize + 1L;
        SessionCursor cursor = new SessionCursor(sessionId, version, first);
        SessionPage page = awaitRead(() -> store.page(cursor, inspectionSize), "session.load-tail");
        requirePage(page, cursor, inspectionSize);
        List<SessionEntry> entries = page.entries();
        repairUnresolvedTail(entries, first == 1L);
        if (summarySourcePrefix.isEmpty()) return causalSuffix(entries, defaultHistoryLimit, first == 1L);
        return summarySuffix(causalSuffix(entries, sourceHistoryLimit, first == 1L));
    }

    private List<AgentMessage> summarySuffix(List<AgentMessage> current) {
        // causalSuffix validates all loaded identities and Tool pairs before selection.
        // Locate in current canonical facts; retained source content is never spliced back in.
        int start = -1;
        MessageId first = summarySourcePrefix.get(0).id();
        for (int index = 0; index < current.size(); index++) {
            if (!current.get(index).id().equals(first)) continue;
            if (start >= 0)
                throw known("context.source-prefix-changed", "Summary source window is ambiguous", null);
            start = index;
        }
        if (start < 0 || summarySourcePrefix.size() > current.size() - start
                || !current.subList(start, start + summarySourcePrefix.size()).equals(summarySourcePrefix)) {
            throw known("context.source-prefix-changed", "Original Summary source window is unavailable", null);
        }
        return List.copyOf(current.subList(start, current.size()));
    }

    @Override
    public void commitInput(List<AgentMessage> messages) {
        append(messages, "input");
    }

    @Override
    public void commitToolIntent(AgentMessage message, ToolDispatchPlan dispatchPlan) {
        Objects.requireNonNull(dispatchPlan, "dispatchPlan");
        if (dispatchPlan.size() != message.toolCalls().size()) {
            throw known("session.invalid-dispatch-plan", "Tool dispatch plan does not match the committed Tool intent",
                    null);
        }
        append(List.of(message), "tool-intent",
                Map.of(DISPATCHABLE_CALLS, dispatchPlan.dispatchableCalls(), PARALLEL_LINKS,
                        dispatchPlan.parallelLinks()));
    }

    @Override
    public void commitToolResult(AgentMessage message) {
        append(List.of(message), "tool-result");
    }

    @Override
    public void commitFinal(AgentMessage message) {
        append(List.of(message), "final");
    }

    @Override
    public void commitContinuation(AgentMessage candidate, AgentMessage feedback) {
        append(List.of(candidate, feedback), "finalization-continuation");
    }

    private void append(List<AgentMessage> messages, String boundary) {
        append(messages, boundary, Map.of());
    }

    private void append(List<AgentMessage> messages, String boundary, Map<String, String> boundaryMetadata) {
        List<AgentMessage> exact = List.copyOf(messages);
        if (exact.isEmpty()) {
            return;
        }
        List<SessionEntry> entries = entries(exact, boundary, boundaryMetadata);
        SessionBoundaryInvoker.Invocation<SessionCommit> invocation;
        try {
            cancellation.throwIfCancellationRequested();
            invocation = boundaries.invoke(() -> store.append(sessionId, version, entries));
        } catch (AgentCancellationException cancelled) {
            throw cancelled;
        } catch (SessionAppendRejectedException rejected) {
            throw known(rejected.reasonCode(), rejected.getMessage(), rejected);
        } catch (RuntimeException notDispatched) {
            throw known("session.append-not-dispatched", "Session append was not dispatched", notDispatched);
        }
        SessionCommit commit;
        try {
            commit = await(invocation);
        } catch (AgentCancellationException cancelled) {
            if (!invocation.possiblyStarted()) {
                throw cancelled;
            }
            throw unknown("session.append-outcome-unknown", "Session append may have started before cancellation",
                    cancelled);
        } catch (RuntimeException failure) {
            Throwable cause = unwrap(failure);
            if (cause instanceof SessionConflictException conflict) {
                throw known("session.version-conflict", conflict.getMessage(), conflict);
            }
            if (cause instanceof SessionAppendRejectedException rejected) {
                throw known(rejected.reasonCode(), rejected.getMessage(), rejected);
            }
            if (!invocation.possiblyStarted()) {
                throw known("session.append-not-dispatched", "Session append was not dispatched", cause);
            }
            throw unknown("session.append-outcome-unknown", "Session append outcome is unknown", cause);
        }
        requireCommit(commit, entries.size());
        version = commit.head().version();
    }

    private void repairUnresolvedTail(List<SessionEntry> tail, boolean completeHistory) {
        int intentIndex = -1;
        for (int index = tail.size() - 1; index >= 0; index--) {
            AgentMessage candidate = tail.get(index).message();
            if (candidate.role() == MessageRole.ASSISTANT && !candidate.toolCalls().isEmpty()) {
                intentIndex = index;
                break;
            }
            if (candidate.role() != MessageRole.TOOL) {
                return;
            }
        }
        if (intentIndex < 0) {
            return;
        }
        SessionEntry intentEntry = tail.get(intentIndex);
        AgentMessage intent = intentEntry.message();
        int settled = tail.size() - intentIndex - 1;
        int comparable = Math.min(settled, intent.toolCalls().size());
        for (int index = 0; index < comparable; index++) {
            AgentMessage result = tail.get(intentIndex + index + 1).message();
            if (result.role() != MessageRole.TOOL || result.inResponseTo().isEmpty()
                    || !result.inResponseTo().orElseThrow().equals(intent.toolCalls().get(index).id())) {
                throw known("session.invalid-transcript", "Persisted Session contains an out-of-order Tool result", null);
            }
        }
        if (settled >= intent.toolCalls().size()) {
            return;
        }
        ToolDispatchPlan dispatchPlan = persistedDispatchPlan(intentEntry, intent.toolCalls().size());
        int uncertainEnd = dispatchPlan.mayDispatch(settled) ? dispatchPlan.groupEnd(settled) : settled;
        List<AgentMessage> repairs = new ArrayList<>();
        for (int index = settled; index < intent.toolCalls().size(); index++) {
            ToolCall call = intent.toolCalls().get(index);
            boolean outcomeUnknown = index < uncertainEnd;
            ToolResult result = outcomeUnknown
                    ? ToolResult.unknown("TOOL_OUTCOME_UNKNOWN",
                            "Tool outcome is unknown because the prior run stopped after its dispatch group was admitted.")
                    : ToolResult.terminalFailure("TOOL_NOT_STARTED",
                            "Tool was not started because the prior dispatch group did not durably settle.");
            repairs.add(AgentMessage.tool(MessageId.of("session_repair_" + UUID.randomUUID()), call.id(),
                    result.payload(), ToolResultFact.from(call.toolName(), result), Map.of()));
        }
        // Validate the proposed closed tail before recovery adds authoritative facts.
        // Neither malformed settled results nor an invalid earlier prefix authorize a repair.
        List<SessionEntry> repairedTail = new ArrayList<>(tail);
        repairedTail.addAll(entries(repairs, "recovery-interrupted", Map.of()));
        causalSuffix(repairedTail, 0, completeHistory);
        append(repairs, "recovery-interrupted");
        String explanation = uncertainEnd > settled
                ? "Every unresolved call in the admitted dispatch group was closed as UNKNOWN and later groups as "
                + "NOT_STARTED; explicit reconciliation is required for the unknown occurrence"
                : "The non-dispatched Tool tail was closed as NOT_STARTED; retry the task to continue";
        throw known("session.unresolved-tool-outcome", explanation, null);
    }

    private ToolDispatchPlan persistedDispatchPlan(SessionEntry intent, int callCount) {
        if (!"tool-intent".equals(intent.metadata().get("causalBoundary"))) {
            throw known("session.invalid-transcript",
                    "Unresolved Tool calls do not have a committed Tool-intent boundary", null);
        }
        String dispatchable = intent.metadata().get(DISPATCHABLE_CALLS);
        String parallel = intent.metadata().get(PARALLEL_LINKS);
        if (dispatchable == null || parallel == null) {
            // A proposal does not prove admission or dispatch order. Only the
            // runtime plan can justify UNKNOWN versus NOT_STARTED recovery.
            throw known("session.invalid-transcript", "Persisted Session contains an incomplete Tool dispatch plan",
                    null);
        }
        try {
            ToolDispatchPlan plan = new ToolDispatchPlan(dispatchable, parallel);
            if (plan.size() != callCount) {
                throw new IllegalArgumentException("Tool dispatch plan call count does not match its intent");
            }
            return plan;
        } catch (IllegalArgumentException invalid) {
            throw known("session.invalid-transcript", "Persisted Session contains an invalid Tool dispatch plan",
                    invalid);
        }
    }

    /** Validates the whole loaded journal before selecting one Provider history suffix. */
    static List<AgentMessage> causalSuffix(List<SessionEntry> entries, int maxMessages, boolean completeHistory) {
        if (entries.isEmpty()) {
            return List.of();
        }
        List<AgentMessage> tail = entries.stream().map(SessionEntry::message).toList();
        Set<MessageId> messageIds = new HashSet<>();
        for (AgentMessage message : tail) {
            if (!messageIds.add(message.id())) {
                throw known("session.invalid-transcript", "Persisted Session contains a duplicate message ID", null);
            }
            if (message.role() == MessageRole.SYSTEM || message.role() == MessageRole.CONTEXT) {
                throw known("session.invalid-transcript", "Persisted Session contains a non-causal message role", null);
            }
        }
        int loadedStart = 0;
        if (!completeHistory) {
            while (loadedStart < tail.size() && tail.get(loadedStart).role() == MessageRole.TOOL) {
                loadedStart++;
            }
        }
        List<AgentMessage> closedTail = tail.subList(loadedStart, tail.size());
        validateDeclaredToolCalls(entries.subList(loadedStart, entries.size()));
        try {
            return AgentTranscript.closedHistorySuffix(closedTail, maxMessages);
        } catch (IllegalArgumentException invalid) {
            throw known("session.invalid-transcript", "Persisted Session tail is not a closed causal transcript",
                    invalid);
        }
    }

    private static void validateDeclaredToolCalls(List<SessionEntry> entries) {
        Map<RunId, Set<ToolCallId>> callsByRun = new HashMap<>();
        for (SessionEntry entry : entries) {
            AgentMessage message = entry.message();
            if (message.toolCalls().isEmpty()) {
                continue;
            }
            // The declaring ASSISTANT owns the occurrence. A recovery TOOL may be
            // committed by another Run while still closing that original declaration.
            Set<ToolCallId> runCalls = callsByRun.computeIfAbsent(entry.runId(), ignored -> new HashSet<>());
            for (ToolCall call : message.toolCalls()) {
                if (!runCalls.add(call.id())) {
                    throw known("session.invalid-transcript", "Persisted Run contains a duplicate Tool call ID", null);
                }
            }
        }
    }

    private void validateClosed(List<AgentMessage> messages) {
        if (messages.isEmpty()) {
            return;
        }
        List<AgentMessage> transcript = new ArrayList<>(messages.size() + 1);
        transcript.add(AgentMessage.system(MessageId.of("session_projection_" + UUID.randomUUID()), "projection"));
        transcript.addAll(messages);
        try {
            AgentTranscript.persisted(transcript);
        } catch (IllegalArgumentException invalid) {
            throw known("session.invalid-transcript", "Persisted Session tail is not a closed causal transcript",
                    invalid);
        }
    }

    private List<SessionEntry> entries(List<AgentMessage> messages, String boundary,
            Map<String, String> boundaryMetadata) {
        List<SessionEntry> entries = new ArrayList<>(messages.size());
        long sequence = version;
        Instant now = clock.instant();
        Map<String, String> metadata = new LinkedHashMap<>(boundaryMetadata);
        metadata.put("causalBoundary", boundary);
        for (AgentMessage message : messages) {
            try {
                sequence = Math.addExact(sequence, 1L);
            } catch (ArithmeticException overflow) {
                throw known("session.version-overflow", "Session version cannot be incremented", overflow);
            }
            entries.add(new SessionEntry(sequence, runId, message, now, metadata));
        }
        return List.copyOf(entries);
    }

    private <T> T awaitRead(Supplier<? extends CompletionStage<T>> operation, String reasonCode) {
        SessionBoundaryInvoker.Invocation<T> invocation;
        try {
            cancellation.throwIfCancellationRequested();
            invocation = boundaries.invoke(operation);
            return await(invocation);
        } catch (AgentCancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException failure) {
            throw known(reasonCode, "Session read failed", unwrap(failure));
        }
    }

    private <T> T await(SessionBoundaryInvoker.Invocation<T> invocation) {
        var future = invocation.stage().toCompletableFuture();
        while (true) {
            // A later stop cannot rewrite an outcome already accepted by this invocation.
            if (future.isDone()) {
                return future.join();
            }
            if (cancellation.isCancellationRequested()) {
                return cancelOrObserve(invocation,
                        new AgentCancellationException("Agent run was cancelled at a Session boundary"));
            }
            long remaining = monotonicDeadlineNanos - System.nanoTime();
            if (remaining <= 0L) {
                return cancelOrObserve(invocation,
                        new CompletionException(new TimeoutException("Session boundary exceeded the run deadline")));
            }
            try {
                return future.get(Math.min(POLL_NANOS, remaining), TimeUnit.NANOSECONDS);
            } catch (TimeoutException poll) {
                // Recheck the original result before cancellation and the absolute deadline.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return cancelOrObserve(invocation, new CompletionException(interrupted));
            } catch (ExecutionException failed) {
                throw new CompletionException(failed.getCause());
            }
        }
    }

    private static <T> T cancelOrObserve(SessionBoundaryInvoker.Invocation<T> invocation, RuntimeException stop) {
        invocation.cancel();
        var future = invocation.stage().toCompletableFuture();
        // Completion may have won between the stop observation and the cancellation attempt.
        if (future.isDone() && !future.isCancelled()) {
            return future.join();
        }
        throw stop;
    }

    private static long monotonicDeadline(Duration remaining) {
        if (remaining.isZero() || remaining.isNegative()) {
            return System.nanoTime();
        }
        long nanos;
        try {
            nanos = remaining.toNanos();
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
        long now = System.nanoTime();
        try {
            return Math.addExact(now, nanos);
        } catch (ArithmeticException overflow) {
            return Long.MAX_VALUE;
        }
    }

    private void requireHead(SessionHead head) {
        if (head == null || !head.sessionId().equals(sessionId)) {
            throw known("session.invalid-head", "SessionStore returned a head for a different Session", null);
        }
    }

    private void requirePage(SessionPage page, SessionCursor cursor, int expectedMaximum) {
        long available = cursor.snapshotVersion() - cursor.nextSequence() + 1L;
        int expectedCount = (int) Math.min(available, expectedMaximum);
        if (page == null || !page.cursor().equals(cursor) || page.entries().size() != expectedCount
                || page.nextCursor().isPresent()) {
            throw known("session.invalid-page", "SessionStore returned an inconsistent bounded tail", null);
        }
    }

    private void requireCommit(SessionCommit commit, int count) {
        long expected;
        try {
            expected = Math.addExact(version, count);
        } catch (ArithmeticException overflow) {
            throw unknown("session.append-outcome-unknown", "Committed Session version cannot be represented", overflow);
        }
        if (commit == null || !commit.head().sessionId().equals(sessionId) || commit.previousVersion() != version
                || commit.appendedEntryCount() != count || commit.head().version() != expected) {
            throw unknown("session.append-invalid-proof", "Session append returned an invalid commit proof", null);
        }
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable current = failure;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private static CausalCommitException known(String reasonCode, String message, Throwable cause) {
        return new CausalCommitException(reasonCode, false, Objects.requireNonNullElse(message, reasonCode), cause);
    }

    private static CausalCommitException unknown(String reasonCode, String message, Throwable cause) {
        return new CausalCommitException(reasonCode, true, message, cause);
    }
}
