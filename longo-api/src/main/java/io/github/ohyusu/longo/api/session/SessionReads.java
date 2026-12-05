package io.github.ohyusu.longo.api.session;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Bounded blocking reads for application and command-line threads.
 *
 * <p>These helpers only observe the original Session authority. A timeout,
 * interruption or read failure never cancels a Turn, mutates a returned stage,
 * retries a command or closes the borrowed handle. Keep the original command
 * key and receipt for subsequent observation. Implementations of SessionHandle
 * must return their stages promptly and own any synchronous I/O deadlines;
 * this helper cannot preempt a method that blocks before returning its stage.</p>
 */
public final class SessionReads {
    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
    private static final int MAX_MATERIAL_BYTES = 16_777_216;

    private SessionReads() {
    }

    /**
     * Waits for terminal execution under one cumulative monotonic deadline.
     * The original response is returned unchanged: terminal execution does not
     * imply verified output, delivery, publication or known effect outcomes.
     *
     * @param session borrowed handle for the original Session
     * @param turn exact original Turn identity
     * @param timeout positive total observation budget
     * @return the authority's original terminal observation
     * @throws InterruptedException if the calling thread is interrupted
     * @throws ExecutionException if an authority read fails; no retry is made
     * @throws TimeoutException if the observation budget expires
     */
    public static TurnResponse awaitTerminal(SessionHandle session, TurnRef turn, Duration timeout)
            throws InterruptedException, ExecutionException, TimeoutException {
        requireSession(session, turn);
        Budget budget = new Budget(timeout);
        while (true) {
            budget.remaining();
            TurnResponse response = budget.await(session.turn(turn));
            if (!turn.equals(response.turn().turnRef())) {
                throw new IllegalStateException("Authority returned a different Turn");
            }
            if (response.turn().progress().state() == TurnView.Progress.State.TERMINAL) {
                return response;
            }
            TimeUnit.NANOSECONDS.sleep(Math.min(POLL_NANOS, budget.remaining()));
        }
    }

    /**
     * Reads message outputs at exactly the supplied observation's fixed cut,
     * using the default aggregate limits. Non-message outputs are counted but
     * their content is not fetched. The result retains each original output
     * identity and all message parts; it makes no final-answer or success claim.
     *
     * @param session borrowed handle for the original Session
     * @param observation original Turn observation, terminal or nonterminal
     * @param timeout positive cumulative budget for pages and material reads
     * @return immutable ordered message outputs
     * @throws InterruptedException if the calling thread is interrupted
     * @throws ExecutionException if an authority read fails; no retry is made
     * @throws TimeoutException if the observation budget expires
     */
    public static List<MessageOutput> messages(SessionHandle session, TurnResponse observation, Duration timeout)
            throws InterruptedException, ExecutionException, TimeoutException {
        return messages(session, observation, timeout, MessageReadLimits.defaults());
    }

    /**
     * Reads one fixed output collection with explicit aggregate bounds.
     *
     * <p>All page identities, counts, duplicate output IDs and advertised message
     * byte lengths are checked before any material is read. Each page retains
     * the protocol's maximum receive bound; maxMaterialBytes bounds total
     * declared message-material bytes, not decoded JVM heap or network overhead.
     * The authority remains responsible for authenticating actual material bytes
     * and current disclosure permission. Overflow fails without a partial result.</p>
     *
     * @param session borrowed handle for the original Session
     * @param observation original Turn observation, never refreshed during paging
     * @param timeout positive cumulative budget for the complete operation
     * @param limits page, output and message-material bounds
     * @return immutable ordered message outputs at the original cut
     * @throws InterruptedException if the calling thread is interrupted
     * @throws ExecutionException if an authority read fails; no retry is made
     * @throws TimeoutException if the observation budget expires
     */
    public static List<MessageOutput> messages(SessionHandle session, TurnResponse observation, Duration timeout,
            MessageReadLimits limits) throws InterruptedException, ExecutionException, TimeoutException {
        Objects.requireNonNull(observation, "observation");
        Objects.requireNonNull(limits, "limits");
        requireSession(session, observation.turn().turnRef());
        Budget budget = new Budget(timeout);
        long expectedCount = observation.turn().outputs().count();
        if (expectedCount > limits.maxOutputs()) {
            throw new IllegalArgumentException("Output collection exceeds the configured output limit");
        }
        List<OutputRef> messages = new ArrayList<>();
        Set<String> outputIds = new HashSet<>();
        Set<String> cursorTokens = new HashSet<>();
        OutputCursor cursor = OutputCursor.first(observation);
        long materialBytes = 0;
        int pageCount = 0;
        while (cursor != null) {
            if (pageCount++ >= limits.maxPages()) {
                throw new IllegalArgumentException("Output collection exceeds the configured page limit");
            }
            if (!cursorTokens.add(cursor.token())) {
                throw new IllegalStateException("Authority repeated an output cursor");
            }
            budget.remaining();
            OutputPage page = budget.await(session.outputs(cursor, PageReadLimits.maximum()));
            cursor.requirePage(page);
            for (OutputRef output : page.items()) {
                if (!outputIds.add(output.outputId())) {
                    throw new IllegalStateException("Authority repeated an output identity");
                }
                if (outputIds.size() > expectedCount) {
                    throw new IllegalStateException("Output count differs from the original observation");
                }
                if (output.kind() == OutputRef.Kind.MESSAGE) {
                    if (output.byteLength() > MAX_MATERIAL_BYTES
                            || output.byteLength() > limits.maxMaterialBytes() - materialBytes) {
                        throw new IllegalArgumentException("Message material exceeds the configured byte limit");
                    }
                    materialBytes += output.byteLength();
                    messages.add(output);
                }
            }
            cursor = cursor.next(page).orElse(null);
        }
        if (outputIds.size() != expectedCount) {
            throw new IllegalStateException("Output count differs from the original observation");
        }
        List<MessageOutput> result = new ArrayList<>();
        for (OutputRef output : messages) {
            PublicMaterialRef reference = PublicMaterialRef.from(output);
            budget.remaining();
            PublicContent content = budget.await(session.content(reference,
                    ContentReadOptions.of((int) Math.max(1, output.byteLength()))));
            if (!(content instanceof PublicContent.Message message)
                    || !sameReference(reference, message.reference())) {
                throw new IllegalStateException("Authority returned different message material");
            }
            result.add(new MessageOutput(output, message));
        }
        budget.remaining();
        return List.copyOf(result);
    }

    private static void requireSession(SessionHandle session, TurnRef turn) {
        Objects.requireNonNull(session, "session");
        Objects.requireNonNull(turn, "turn");
        if (!session.ref().equals(turn.sessionRef())) {
            throw new IllegalArgumentException("Turn belongs to a different Session");
        }
    }

    private static boolean sameReference(PublicMaterialRef expected, PublicMaterialRef actual) {
        return expected.kind() == actual.kind() && expected.digest().equals(actual.digest())
                && expected.expectedByteLength().equals(actual.expectedByteLength());
    }

    /**
     * Original output identity paired with its decoded message material.
     *
     * @param output original output descriptor
     * @param message decoded material with the exact original kind, digest and length
     */
    public record MessageOutput(OutputRef output, PublicContent.Message message) {
        /**
         * Validates the structural association; this constructor grants no disclosure authority.
         *
         * @param output original output descriptor
         * @param message decoded material with the exact original kind, digest and length
         */
        public MessageOutput {
            Objects.requireNonNull(output, "output");
            Objects.requireNonNull(message, "message");
            if (output.kind() != OutputRef.Kind.MESSAGE
                    || !sameReference(PublicMaterialRef.from(output), message.reference())) {
                throw new IllegalArgumentException("Message does not match its original output");
            }
        }
    }

    /**
     * Explicit bounds for one fixed message-output read.
     *
     * @param maxPages positive maximum number of complete pages
     * @param maxOutputs positive maximum count including non-message outputs
     * @param maxMaterialBytes positive aggregate declared message-material bytes
     */
    public record MessageReadLimits(int maxPages, int maxOutputs, long maxMaterialBytes) {
        /**
         * Rejects nonpositive receive bounds.
         *
         * @param maxPages positive maximum number of complete pages
         * @param maxOutputs positive maximum count including non-message outputs
         * @param maxMaterialBytes positive aggregate declared message-material bytes
         */
        public MessageReadLimits {
            if (maxPages < 1 || maxOutputs < 1 || maxMaterialBytes < 1) {
                throw new IllegalArgumentException("Message read limits must be positive");
            }
        }

        /** @return 64 pages, 1,000 outputs and 4 MiB of declared message material */
        public static MessageReadLimits defaults() {
            return new MessageReadLimits(64, 1_000, 4_194_304);
        }
    }

    private static final class Budget {
        private final long started = System.nanoTime();
        private final long nanos;

        Budget(Duration timeout) {
            Objects.requireNonNull(timeout, "timeout");
            if (timeout.isNegative() || timeout.isZero()) {
                throw new IllegalArgumentException("Observation timeout must be positive");
            }
            try {
                nanos = timeout.toNanos();
            } catch (ArithmeticException overflow) {
                throw new IllegalArgumentException("Observation timeout is too large", overflow);
            }
        }

        long remaining() throws InterruptedException, TimeoutException {
            if (Thread.interrupted()) {
                throw new InterruptedException("Observation interrupted; original work is unchanged");
            }
            long remaining = nanos - (System.nanoTime() - started);
            if (remaining <= 0) {
                throw new TimeoutException("Observation deadline elapsed; original work is unchanged");
            }
            return remaining;
        }

        <T> T await(CompletionStage<T> stage)
                throws InterruptedException, ExecutionException, TimeoutException {
            T result = Objects.requireNonNull(stage, "stage").toCompletableFuture().get(remaining(),
                    TimeUnit.NANOSECONDS);
            remaining();
            return Objects.requireNonNull(result, "Authority returned a null observation");
        }
    }
}
