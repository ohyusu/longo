package com.alibaba.compileflow.agent.api.session;

import com.alibaba.compileflow.agent.api.identity.SessionId;

import java.util.List;
import java.util.concurrent.CompletionStage;

/** Append-only, optimistic-concurrency store for conversation history. */
public interface SessionStore {

    /**
     * Loads a consistent conversation snapshot.
     *
     * @param sessionId conversation identity
     * @return snapshot stage
     */
    CompletionStage<SessionSnapshot> load(SessionId sessionId);

    /**
     * Atomically appends contiguous entries using optimistic concurrency.
     *
     * @param sessionId conversation identity
     * @param expectedVersion version observed by the caller
     * @param entries contiguous entries to append
     * @return committed snapshot stage
     */
    CompletionStage<SessionSnapshot> append(
            SessionId sessionId,
            long expectedVersion,
            List<SessionEntry> entries);
}
