package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.core.interpreter.RunControlInbox;
import io.github.ohyusu.longo.core.interpreter.RunModelCallScope;
import io.github.ohyusu.longo.core.interpreter.RunStepBinding;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.StepSourceResolver;
import io.github.ohyusu.longo.harness.step.ToolTextPreviewGroup;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.interpreter.AgentLoopRunner;
import io.github.ohyusu.longo.core.interpreter.RunStepMaterializer;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.step.HarnessStepMaterializer;
import io.github.ohyusu.longo.harness.session.input.InMemorySessionInputInbox;
import io.github.ohyusu.longo.harness.session.input.SessionInputInbox;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Harness runner that binds Session identity outside the Kernel request.
 * One instance is the lifecycle authority for one Session and admits at most
 * one active Agent Run; callers must not create competing authorities for the
 * same Store/Session pair.
 */
public final class SessionAgentRunner implements AgentRunner {
    private static final AtomicInteger THREAD_SEQUENCE = new AtomicInteger();
    private final SessionStore store;
    private final Clock clock;
    private final AgentLoopRunner loopRunner;
    private final SessionId sessionId;
    private final Optional<AgentHarness> harness;
    private final SessionInputInbox inputInbox;
    private final ExecutorService boundaryExecutor;
    private final SessionBoundaryInvoker boundaries;
    private final Object activeRunLock = new Object();
    private AgentRunHandle activeRun;
    private boolean startingRun;
    private boolean closed;

    /**
     * Creates an AgentRunner view bound to one Harness-owned Session.
     *
     * @param defaultSession persistent Session identity
     * @param store borrowed Session store
     * @param options shared runner bindings
     */
    public SessionAgentRunner(SessionId defaultSession, SessionStore store, AgentRunnerOptions options) {
        this(defaultSession, store, null, options, defaultInputInbox(options));
    }

    /**
     * Creates a Session-bound runner with per-step Harness materialization.
     *
     * @param defaultSession persistent Session identity
     * @param store borrowed Session store
     * @param harness borrowed typed Harness
     * @param options shared runner bindings
     */
    public SessionAgentRunner(SessionId defaultSession, SessionStore store, AgentHarness harness,
            AgentRunnerOptions options) {
        this(defaultSession, store, harness, options, defaultInputInbox(options));
    }

    /**
     * Creates a Session-bound runner with an explicit authoritative input inbox.
     *
     * @param defaultSession persistent Session identity
     * @param store borrowed append-only Session store
     * @param harness borrowed typed Harness, or {@code null}
     * @param options process-local Kernel bindings
     * @param inputInbox borrowed retained-input authority
     */
    public SessionAgentRunner(SessionId defaultSession, SessionStore store, AgentHarness harness,
            AgentRunnerOptions options, SessionInputInbox inputInbox) {
        this.store = Objects.requireNonNull(store, "store");
        AgentRunnerOptions exact = Objects.requireNonNull(options, "options");
        this.clock = exact.clock();
        this.loopRunner = new AgentLoopRunner(exact);
        this.sessionId = Objects.requireNonNull(defaultSession, "defaultSession");
        this.harness = Optional.ofNullable(harness);
        this.inputInbox = Objects.requireNonNull(inputInbox, "inputInbox");
        ThreadFactory threads =
                runnable -> {
            Thread thread =
                    new Thread(runnable, "longo-session-boundary-" + THREAD_SEQUENCE.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        this.boundaryExecutor = boundaryExecutor(exact.maxConcurrentRuns(), threads);
        this.boundaries = new SessionBoundaryInvoker(boundaryExecutor);
    }

    /**
     * Starts one run against this runner's exact append-only Session.
     */
    @Override
    public AgentRunHandle start(Agent agent, AgentRequest request) {
        return start(agent, request, new LocalObserver() {});
    }

    <T> SessionBoundaryInvoker.Invocation<T> contextBoundary(Supplier<? extends CompletionStage<T>> operation) {
        synchronized(activeRunLock){if(closed)throw new IllegalStateException("Session runner is closed");return boundaries.invoke(operation);}
    }

    interface LocalObserver {
        default Instant absoluteDeadline() { return Instant.MAX; }
        default void bound(RunId runId, Instant deadline) {}
        default void modelCalls(RunModelCallScope scope) {}
        default Agent stepAgent(Agent base){return base;}
        default void step(RunStepBinding binding) {}
        default RunControlInbox.OrdinaryPermit acquireOrdinary(
                Instant deadline, BooleanSupplier cancelled) throws InterruptedException {
            return RunControlInbox.OrdinaryPermit.UNRESTRICTED;
        }
        default void wakeOrdinary() {}
        default Optional<StepSourceResolver> stepSources() { return Optional.empty(); }
        default List<AgentMessage> summarySourcePrefix() { return List.of(); }
        default List<ToolTextPreviewGroup> toolTextPreviewSources(
                HarnessStepContext context) { return List.of(); }
    }

    AgentRunHandle start(Agent agent, AgentRequest request, LocalObserver observer) {
        synchronized (activeRunLock) {
            if (closed) {
                throw new IllegalStateException("Session Agent runner is closed");
            }
            // Completion callbacks may execute in any order. A caller observing
            // the terminal result must be able to admit its successor even when
            // our cleanup callback has not yet acquired this lock.
            if (activeRun != null && activeRun.result().toCompletableFuture().isDone()) {
                activeRun = null;
            }
            if (activeRun != null) {
                throw new IllegalStateException("Session already has an active Agent Run: " + sessionId.value());
            }
            if (startingRun) {
                throw new IllegalStateException("Session already has a starting Agent Run: " + sessionId.value());
            }
            startingRun = true;
        }
        AgentRunHandle started;
        try {
            RunStepMaterializer materializer = harness
                .<RunStepMaterializer>map(value -> new HarnessStepMaterializer(value, Optional.of(sessionId), observer.stepSources(),observer::toolTextPreviewSources))
                .orElseGet(() -> observer.stepSources().<RunStepMaterializer>map(value -> new HarnessStepMaterializer(
                        AgentHarness.builder().build(), Optional.of(sessionId), Optional.of(value)))
                        .orElseGet(() -> RunStepMaterializer.fixed(Optional.of(sessionId.value()))));
            RunStepMaterializer observed = (base, input, run, turn, number, conversation, usage, deadline, cancellation) ->
                materializer.materialize(observer.stepAgent(base), input, run, turn, number, conversation, usage, deadline, cancellation)
                    .thenApply(binding -> { observer.step(binding); return binding; });
            started = loopRunner.start(agent, request, (runId, deadline, cancellation) -> {
                observer.bound(runId, deadline);
                return new SessionCausalCommitter(sessionId, store, runId, deadline, cancellation, clock, boundaries,
                        observer.summarySourcePrefix());
            }, observed, runId -> new SessionRunControlInbox(sessionId, runId, inputInbox, observer), observer::modelCalls,
                    observer.absoluteDeadline());
        } catch (RuntimeException | Error failure) {
            synchronized (activeRunLock) {
                startingRun = false;
                retireClosedBoundaries();
            }
            throw failure;
        }
        synchronized (activeRunLock) {
            startingRun = false;
            activeRun = started;
            started.result().whenComplete((ignored, failure) -> {
                synchronized (activeRunLock) {
                    if (activeRun == started) {
                        activeRun = null;
                        retireClosedBoundaries();
                    }
                }
            });
            return started;
        }
    }

    @Override
    public void close() {
        synchronized (activeRunLock) {
            if (closed) {
                retireClosedBoundaries();
                return;
            }
            closed = true;
        }
        try {
            loopRunner.close();
        } finally {
            synchronized (activeRunLock) {
                retireClosedBoundaries();
            }
        }
    }

    // Called under activeRunLock. An admitted Run can still be submitting its
    // original Store operation while it is observing the close cancellation.
    private void retireClosedBoundaries() {
        if (closed && !startingRun && (activeRun == null || activeRun.result().toCompletableFuture().isDone())) {
            boundaryExecutor.shutdownNow();
        }
    }

    private static SessionInputInbox defaultInputInbox(AgentRunnerOptions options) {
        AgentRunnerOptions exact = Objects.requireNonNull(options, "options");
        return new InMemorySessionInputInbox(exact.clock());
    }

    static ExecutorService boundaryExecutor(int maximumConcurrentRuns, ThreadFactory threads) {
        if (maximumConcurrentRuns < 1) {
            throw new IllegalArgumentException("maximumConcurrentRuns must be positive");
        }
        return new ThreadPoolExecutor(0, maximumConcurrentRuns, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(maximumConcurrentRuns), Objects.requireNonNull(threads, "threads"),
                new ThreadPoolExecutor.AbortPolicy());
    }
}
