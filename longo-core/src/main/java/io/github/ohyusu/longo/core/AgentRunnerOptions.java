package io.github.ohyusu.longo.core;

import io.github.ohyusu.longo.api.admission.FinalizationGate;
import io.github.ohyusu.longo.api.admission.ToolAdmissionGate;
import io.github.ohyusu.longo.core.diagnostics.AgentDiagnostics;
import io.github.ohyusu.longo.core.interpreter.RunModelCallScope;
import java.time.Clock;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/**
 * Explicit host bindings and policies shared by Agent runner compositions.
 */
public final class AgentRunnerOptions {
    private static final int MAX_CONCURRENT_RUNS = 4_096;
    private static final int MAX_TOOL_CONCURRENCY = 1_024;
    private static final int MAX_REPLAY_EVENTS = 1_000_000;
    private final Clock clock;
    private final Optional<Executor> executor;
    private final int maxConcurrentRuns;
    private final int maxToolConcurrency;
    private final Set<String> parallelReadOnlyTools;
    private final int maxReplayEvents;
    private final ExecutionIdGenerator idGenerator;
    private final Optional<ToolAdmissionGate> toolAdmissionGate;
    private final Optional<FinalizationGate> finalizationGate;
    private final Optional<AgentDiagnostics> diagnostics;
    private final Optional<Consumer<RunModelCallScope>> modelCallsBinding;

    private AgentRunnerOptions(Builder builder) {
        this.clock = Objects.requireNonNull(builder.clock, "clock");
        this.executor = Optional.ofNullable(builder.executor);
        if (builder.maxConcurrentRuns < 1 || builder.maxConcurrentRuns > MAX_CONCURRENT_RUNS) {
            throw new IllegalArgumentException("maxConcurrentRuns must be in [1, 4096]");
        }
        this.maxConcurrentRuns = builder.maxConcurrentRuns;
        if (builder.maxToolConcurrency < 1 || builder.maxToolConcurrency > MAX_TOOL_CONCURRENCY) {
            throw new IllegalArgumentException("maxToolConcurrency must be in [1, 1024]");
        }
        this.maxToolConcurrency = builder.maxToolConcurrency;
        this.parallelReadOnlyTools = Set.copyOf(builder.parallelReadOnlyTools);
        if (builder.maxReplayEvents < 8 || builder.maxReplayEvents > MAX_REPLAY_EVENTS) {
            throw new IllegalArgumentException("maxReplayEvents must be in [8, 1000000]");
        }
        this.maxReplayEvents = builder.maxReplayEvents;
        this.idGenerator = Objects.requireNonNull(builder.idGenerator, "idGenerator");
        this.toolAdmissionGate = Optional.ofNullable(builder.toolAdmissionGate);
        this.finalizationGate = Optional.ofNullable(builder.finalizationGate);
        this.diagnostics = Optional.ofNullable(builder.diagnostics);
        this.modelCallsBinding = Optional.ofNullable(builder.modelCallsBinding);
    }

    /**
     * {@return a builder initialized with supported defaults}
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * {@return default bindings with owned executors and no optional
     *     finalization gate}
     */
    public static AgentRunnerOptions defaults() {
        return builder().build();
    }

    /**
     * Copies these bindings so wrappers can replace only the policy they own.
     *
     * @return an independent builder containing all current bindings
     */
    public Builder toBuilder() {
        return new Builder(this);
    }

    /**
     * {@return clock used for deadlines, events and decisions}
     */
    public Clock clock() {
        return clock;
    }

    /**
     * {@return host-owned run executor, or empty for a bounded owned executor}
     */
    public Optional<Executor> executor() {
        return executor;
    }

    /**
     * {@return maximum runs admitted concurrently by this runner}
     */
    public int maxConcurrentRuns() {
        return maxConcurrentRuns;
    }

    /**
     * Returns the maximum Tool admission/wait slots held across this runner.
     * A slot is acquired before dispatch and released after logical Tool task result
     * or error handling settles, including timeout or cancellation. Release is not proof
     * that invocation-owned or external work has quiesced; that remains the handler or
     * isolated Host's responsibility.
     *
     * @return maximum concurrently held logical Tool execution slots
     */
    public int maxToolConcurrency() {
        return maxToolConcurrency;
    }

    /**
     * Returns exact Tool names whose read-only handlers the Host attests are
     * safe to execute concurrently within one model batch. The default is
     * empty because causal read-only classification alone does not prove
     * handler thread safety.
     *
     * @return immutable exact Tool names eligible for read batching
     */
    public Set<String> parallelReadOnlyTools() {
        return parallelReadOnlyTools;
    }

    /**
     * {@return Host retention bound for replayed lifecycle events; it never changes run outcome}
     */
    public int maxReplayEvents() {
        return maxReplayEvents;
    }

    /**
     * {@return generator for runtime-owned run, turn, message and call identities}
     */
    public ExecutionIdGenerator idGenerator() {
        return idGenerator;
    }

    /**
     * {@return the single non-rewriting final gate, if configured}
     */
    public Optional<FinalizationGate> finalizationGate() {
        return finalizationGate;
    }

    /**
     * {@return the single exact pre-dispatch Tool gate, if configured}
     */
    public Optional<ToolAdmissionGate> toolAdmissionGate() {
        return toolAdmissionGate;
    }

    /**
     * Returns the optional bounded local recorder. Possession of the recorder grants
     * access to its sensitive observations; this is not a Session READ capability.
     *
     * @return the Host-owned recorder borrowed by this runner, or empty when recording is disabled
     */
    public Optional<AgentDiagnostics> diagnostics() {
        return diagnostics;
    }

    /**
     * Returns the explicit Host binding for original-Run model-call authority.
     * Binding runs after the causal owner is opened and before materialization;
     * failure stops the Run. It is not a diagnostic or a Harness contribution.
     * @return original-Run binding, when explicitly installed by the Host
     * @hidden
     */
    public Optional<Consumer<RunModelCallScope>> modelCallsBinding() {
        return modelCallsBinding;
    }

    /**
     * Mutable assembly surface for one immutable options snapshot.
     */
    public static final class Builder {
        private Clock clock = Clock.systemUTC();
        private Executor executor;
        private int maxConcurrentRuns = 64;
        private int maxToolConcurrency = 1;
        private Set<String> parallelReadOnlyTools = Set.of();
        private int maxReplayEvents = 10_000;
        private ExecutionIdGenerator idGenerator = ExecutionIdGenerator.uuid();
        private ToolAdmissionGate toolAdmissionGate;
        private FinalizationGate finalizationGate;
        private AgentDiagnostics diagnostics;
        private Consumer<RunModelCallScope> modelCallsBinding;

        private Builder() {
        }

        private Builder(AgentRunnerOptions options) {
            this.clock = options.clock;
            this.executor = options.executor.orElse(null);
            this.maxConcurrentRuns = options.maxConcurrentRuns;
            this.maxToolConcurrency = options.maxToolConcurrency;
            this.parallelReadOnlyTools = options.parallelReadOnlyTools;
            this.maxReplayEvents = options.maxReplayEvents;
            this.idGenerator = options.idGenerator;
            this.toolAdmissionGate = options.toolAdmissionGate.orElse(null);
            this.finalizationGate = options.finalizationGate.orElse(null);
            this.diagnostics = options.diagnostics.orElse(null);
            this.modelCallsBinding = options.modelCallsBinding.orElse(null);
        }

        /**
         * Selects the clock used for Run deadlines, events and admission decisions.
         *
         * @param value clock used for all runtime time semantics
         * @return this builder
         */
        public Builder clock(Clock value) {
            this.clock = value;
            return this;
        }

        /**
         * Sets a host-owned run executor that the runner never closes. Event
         * delivery remains isolated on a runner-owned bounded executor.
         *
         * @param value host-managed executor
         * @return this builder
         */
        public Builder executor(Executor value) {
            this.executor = value;
            return this;
        }

        /**
         * Sets the non-blocking admission limit for active runs.
         *
         * @param value maximum in [1, 4096]; the default is 64
         * @return this builder
         */
        public Builder maxConcurrentRuns(int value) {
            this.maxConcurrentRuns = value;
            return this;
        }

        /**
         * Limits logical Tool admission/wait slots, acquired before dispatch and
         * released after logical Tool task result or error handling settles. This does not
         * bound adapter cleanup or uncooperative external work after timeout or cancellation.
         *
         * @param value maximum concurrent logical Tool execution slots in [1, 1024]
         * @return this builder
         */
        public Builder maxToolConcurrency(int value) {
            this.maxToolConcurrency = value;
            return this;
        }

        /**
         * Attests that the named read-only handlers are thread-safe and permits
         * contiguous eligible calls from one model response to execute
         * concurrently. Unlisted tools, writes and invalid calls remain
         * barriers; Tool results are committed in provider call order.
         *
         * @param value exact names whose handler thread safety the Host verified
         * @return this builder
         */
        public Builder parallelReadOnlyTools(Set<String> value) {
            this.parallelReadOnlyTools = Set.copyOf(Objects.requireNonNull(value, "value"));
            this.parallelReadOnlyTools.forEach(name -> {
                if (name == null || !name.matches("[A-Za-z][A-Za-z0-9_.-]*")) {
                    throw new IllegalArgumentException("Invalid parallel read-only Tool name: " + name);
                }
            });
            return this;
        }

        /**
         * Sets the Host-owned replay retention bound. Events beyond the bound are dropped without
         * changing Agent causal state or termination.
         *
         * @param value maximum retained events in [8, 1000000]
         * @return this builder
         */
        public Builder maxReplayEvents(int value) {
            this.maxReplayEvents = value;
            return this;
        }

        /**
         * Selects the source of runtime-owned execution identities.
         *
         * @param value generator for runtime-owned identities
         * @return this builder
         */
        public Builder idGenerator(ExecutionIdGenerator value) {
            this.idGenerator = value;
            return this;
        }

        /**
         * Sets the one host-owned exact pre-dispatch gate. Kernel never chains
         * gates and the gate cannot replace the Tool binding.
         *
         * @param value Tool dispatch admission boundary
         * @return this builder
         */
        public Builder toolAdmissionGate(ToolAdmissionGate value) {
            this.toolAdmissionGate = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Sets the one host-owned final gate. Kernel never chains gates.
         *
         * @param value non-rewriting finalization boundary
         * @return this builder
         */
        public Builder finalizationGate(FinalizationGate value) {
            this.finalizationGate = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Enables bounded in-memory diagnostic capture. Independent runners may
         * borrow the same Host-owned recorder, sharing its retention limits and
         * Run identity namespace. Closing a runner does not clear its records.
         * Explicit export remains the Host's responsibility. Recording is disabled
         * by default.
         *
         * @param value local recorder and sensitive-material capability
         * @return this builder
         */
        public Builder diagnostics(AgentDiagnostics value) {
            this.diagnostics = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Installs one trusted Host binding for the original Run's model-call
         * authority. This grants a capability and must not be exposed as a
         * Context fact or forwarded to untrusted Harness contributions.
         * @param value explicit original-Run binding; failures are not ignored
         * @return this builder
         * @hidden
         */
        public Builder modelCallsBinding(Consumer<RunModelCallScope> value) {
            this.modelCallsBinding = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * {@return validated immutable runner options}
         */
        public AgentRunnerOptions build() {
            return new AgentRunnerOptions(this);
        }
    }
}
