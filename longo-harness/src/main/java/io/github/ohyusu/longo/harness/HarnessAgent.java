package io.github.ohyusu.longo.harness;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.profile.EffectiveProfile.ForkLimits;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.session.AgentSession;
import io.github.ohyusu.longo.harness.session.ChildSessionOptions;
import io.github.ohyusu.longo.harness.session.ContextOptions;
import io.github.ohyusu.longo.harness.session.LocalSessionAccess;
import io.github.ohyusu.longo.harness.session.MemoryOptions;
import io.github.ohyusu.longo.harness.session.SessionCapacityException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.concurrent.CompletableFuture;

/**
 * Embedded shared Harness entry point. Sessions own their local dispatchers and
 * runners; the definition, model, tools, Harness and host executor are borrowed.
 * This facade never owns another model/tool execution loop.
 */
public final class HarnessAgent implements AutoCloseable {
    private static final int MAX_SESSIONS = 64;
    private static final int DEFAULT_MAX_TURNS = 128;
    private final Agent definition;
    private final AgentHarness harness;
    private final AgentRunnerOptions options;
    private final List<AgentSession> sessions = new ArrayList<>();
    private boolean closed;
    private Thread cleanupThread;
    // Records owned cleanup obligations, never physical provider exit or business rollback.
    private final CompletableFuture<Throwable> cleanup = new CompletableFuture<>();
    private final LocalSessionAccess.Owner accessOwner;

    private HarnessAgent(Builder builder) {
        this.definition = builder.definition;
        this.harness = builder.harness;
        this.options = builder.runnerOptions;
        if (builder.children != null && definition.tools().stream()
                .anyMatch(tool -> tool.spec().name().equals("child_submit")
                        || tool.spec().name().equals("child_collect"))) {
            throw new IllegalArgumentException("Reserved child tool name collision");
        }
        this.accessOwner = new LocalSessionAccess.Owner(this::openSession, options.clock(), this,
                builder.maxSessionUpdates, builder.maxSessionPauseCauses,
                builder.children, builder.memory, builder.context, builder.forks);
    }

    /**
     * Borrows an immutable definition and Harness with default local bindings.
     *
     * @param definition Agent definition
     * @param harness shared materializer
     * @return embedded facade
     */
    public static HarnessAgent of(Agent definition, AgentHarness harness) {
        return builder(definition, harness).build();
    }

    /**
     * Borrows an immutable definition, Harness and explicit runner bindings.
     *
     * @param definition Agent definition
     * @param harness shared materializer
     * @param options host bindings and admission policies
     * @return embedded facade
     */
    public static HarnessAgent of(Agent definition, AgentHarness harness, AgentRunnerOptions options) {
        return builder(definition, harness).runnerOptions(options).build();
    }

    /**
     * Configures the capabilities of one process-local owner.
     * Optional capabilities are absent until selected by a named builder method.
     *
     * @param definition borrowed immutable Agent definition
     * @param harness borrowed shared step materializer
     * @return builder with default runner bindings and no optional capabilities
     */
    public static Builder builder(Agent definition, AgentHarness harness) {
        return new Builder(definition, harness);
    }

    /**
     * Named assembly options for one Harness owner. Definitions, providers,
     * targets and host executors remain borrowed; each built owner retains its
     * own Session identities and receipts.
     */
    public static final class Builder {
        private final Agent definition;
        private final AgentHarness harness;
        private AgentRunnerOptions runnerOptions = AgentRunnerOptions.defaults();
        private int maxSessionUpdates;
        private int maxSessionPauseCauses;
        private ChildSessionOptions children;
        private MemoryOptions memory;
        private ContextOptions context;
        private ForkLimits forks;

        private Builder(Agent definition, AgentHarness harness) {
            this.definition = Objects.requireNonNull(definition, "definition");
            this.harness = Objects.requireNonNull(harness, "harness");
        }

        /**
         * Selects the host runner bindings and admission policies.
         *
         * @param options borrowed host bindings
         * @return this builder
         */
        public Builder runnerOptions(AgentRunnerOptions options) {
            this.runnerOptions = Objects.requireNonNull(options, "options");
            return this;
        }

        /**
         * Selects the lifetime defaults-update allowance for each typed Session.
         * Zero leaves updates disabled; this allowance does not consume the
         * independent cancellation or closure reserves.
         *
         * @param maxUpdates lifetime allowance, from zero to 1024
         * @return this builder
         */
        public Builder maxSessionUpdates(int maxUpdates) {
            this.maxSessionUpdates = maxUpdates;
            return this;
        }

        /**
         * Selects the lifetime USER pause-cause allowance for each typed Session.
         * Zero leaves pauses disabled. Each admitted cause reserves its own release
         * slot independently of cancellation and defaults updates.
         *
         * @param maxPauseCauses lifetime allowance, from zero to 1024
         * @return this builder
         */
        public Builder maxSessionPauseCauses(int maxPauseCauses) {
            this.maxSessionPauseCauses = maxPauseCauses;
            return this;
        }

        /**
         * Enables bounded child work using the supplied borrowed targets.
         *
         * @param options exact targets and lifetime child-work allowances
         * @return this builder
         */
        public Builder children(ChildSessionOptions options) {
            this.children = Objects.requireNonNull(options, "options");
            return this;
        }

        /**
         * Enables bounded Memory. Each Turn still selects its exact claims.
         *
         * @param options Memory capability bounds
         * @return this builder
         */
        public Builder memory(MemoryOptions options) {
            this.memory = Objects.requireNonNull(options, "options");
            return this;
        }

        /**
         * Enables Context operations using borrowed policies and trusted sources.
         *
         * @param options Context capability bindings and bounds
         * @return this builder
         */
        public Builder context(ContextOptions options) {
            this.context = Objects.requireNonNull(options, "options");
            return this;
        }

        /**
         * Enables bounded forks of exact committed Local history.
         *
         * @param limits supported history-fork bounds
         * @return this builder
         */
        public Builder forks(ForkLimits limits) {
            this.forks = Objects.requireNonNull(limits, "limits");
            return this;
        }

        /**
         * Validates the selected capabilities and creates an independent owner.
         *
         * @return new process-local owner
         */
        public HarnessAgent build() {
            return new HarnessAgent(this);
        }
    }

    /**
     * Returns borrowed typed access to this original local owner.
     * Closing a borrowed handle does not close the owner or its business work.
     *
     * @return direct local Session access
     */
    public LocalSessionAccess sessionAccess() { return accessOwner.access(); }

    /**
     * Permanently binds this original local authority to one trusted HTTP domain.
     * A later attempt to bind a different tenant or application is rejected.
     *
     * @param tenant exact authenticated tenant identity
     * @param application exact authenticated application identity
     */
    public void bindSessionDomain(String tenant, String application) {
        accessOwner.bindDomain(tenant, application);
    }

    /**
     * Creates access for a trusted actor and original owner binding.
     *
     * <p>The caller must authenticate both identities. The supplied nonblocking
     * predicate is rechecked for current permission; the values themselves do not
     * authenticate a caller or grant authority.</p>
     *
     * @param actor authenticated actor identity
     * @param ownerBindingRef authenticated original owner-binding identity
     * @param currentAuthority nonblocking current-permission predicate used for reads and admissions
     * @return borrowed actor-partitioned access to this owner
     */
    public LocalSessionAccess sessionAccess(
            CommandIntentInput.IntentActor actor, String ownerBindingRef,
            Predicate<LocalSessionAccess.Permission> currentAuthority) {
        return accessOwner.access(actor, ownerBindingRef, currentAuthority);
    }

    /**
     * Opens a fresh process-local Session using the default lifetime bound of 128 Turns.
     *
     * @return a fresh isolated, process-local Session retaining at most 128 turns
     */
    public AgentSession openSession() {
        return openSession(DEFAULT_MAX_TURNS);
    }

    /**
     * Opens a bounded Session. At most 64 Sessions may be admitted over this
     * owner's lifetime. Closing a Session retains its receipts and owner slot;
     * only ending this owner releases its retained Session records.
     * @param maxTurns total lifetime accepted turns, in [1, 1024]
     * @return fresh local Session
     */
    public synchronized AgentSession openSession(int maxTurns) {
        if (closed) {
            throw new IllegalStateException("Harness Agent is closed");
        }
        if (sessions.size() >= MAX_SESSIONS) {
            throw new SessionCapacityException();
        }
        AgentSession session = new AgentSession(definition, harness, options, maxTurns);
        sessions.add(session);
        return session;
    }

    /**
     * Observes how many additional Sessions this owner can admit.
     * Closing a Session retains its receipts and does not restore capacity.
     * A closed owner reports zero. This observation does not reserve a slot;
     * admission is decided atomically by {@link #openSession(int)}.
     *
     * @return remaining lifetime Session admissions
     */
    public synchronized int remainingSessionCapacity() {
        return closed ? 0 : MAX_SESSIONS - sessions.size();
    }

    /**
     * Closes admission and attempts cleanup of every owned Session, retaining any
     * failure for later calls. Borrowed providers and host executors remain owned by
     * their host. A concurrent call while cleanup is active fails explicitly;
     * same-thread callback reentry belongs to the original cleanup invocation.
     * Completion reports cleanup invocations, not physical provider exit or rollback.
     *
     * @throws IllegalStateException if another thread is still performing cleanup
     */
    @Override
    public void close() {
        List<AgentSession> owned;
        synchronized (this) {
            if (closed) {
                // A callback reentering this same cleanup must not wait for itself.
                if (cleanupThread == Thread.currentThread()) return;
                owned = null;
            } else {
                closed = true;
                cleanupThread = Thread.currentThread();
                owned = List.copyOf(sessions);
                sessions.clear();
            }
        }
        if (owned == null) {
            if (!cleanup.isDone()) throw new IllegalStateException("Harness owner cleanup is in progress");
            throwCleanupFailure(cleanup.getNow(null));
            return;
        }
        Throwable failure = null;
        try {
            try { accessOwner.end(); }
            catch (RuntimeException | Error problem) { failure = retainCleanupFailure(failure, problem); }
            for (AgentSession session : owned) {
                try { session.close(); }
                catch (RuntimeException | Error problem) { failure = retainCleanupFailure(failure, problem); }
            }
        } finally {
            cleanup.complete(failure);
            synchronized (this) { cleanupThread = null; }
        }
        throwCleanupFailure(failure);
    }

    private static Throwable retainCleanupFailure(Throwable first, Throwable next) {
        if (first == null || first == next) return next;
        if (next instanceof Error && !(first instanceof Error)) {
            next.addSuppressed(first);
            return next;
        }
        first.addSuppressed(next);
        return first;
    }

    private static void throwCleanupFailure(Throwable failure) {
        if (failure instanceof Error fatal) throw fatal;
        if (failure != null) throw (RuntimeException) failure;
    }
}
