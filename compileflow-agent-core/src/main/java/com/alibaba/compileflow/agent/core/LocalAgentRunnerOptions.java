package com.alibaba.compileflow.agent.core;

import com.alibaba.compileflow.agent.api.approval.ApprovalDecision;
import com.alibaba.compileflow.agent.api.approval.ApprovalProvider;
import com.alibaba.compileflow.agent.api.attestation.RuntimeAttestor;
import com.alibaba.compileflow.agent.api.context.ContextSource;
import com.alibaba.compileflow.agent.api.context.ContextTransformer;
import com.alibaba.compileflow.agent.api.guardrail.InputGuardrail;
import com.alibaba.compileflow.agent.api.guardrail.OutputGuardrail;
import com.alibaba.compileflow.agent.api.policy.ToolExecutionPolicy;
import com.alibaba.compileflow.agent.api.session.SessionStore;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/** Explicit host bindings and policies for the local reference runner. */
public final class LocalAgentRunnerOptions {

    private static final int MAX_CONCURRENT_RUNS = 4_096;
    private static final int MAX_TOOL_CONCURRENCY = 1_024;
    private static final int MAX_EXTENSIONS_PER_KIND = 256;
    private static final int MAX_GRANTED_CAPABILITIES = 4_096;

    private final Clock clock;
    private final Optional<Executor> executor;
    private final Optional<Executor> toolExecutor;
    private final int maxConcurrentRuns;
    private final int maxToolConcurrency;
    private final AgentIdGenerator idGenerator;
    private final ToolExecutionPolicy toolPolicy;
    private final ApprovalProvider approvalProvider;
    private final Optional<SessionStore> sessionStore;
    private final Set<String> grantedCapabilities;
    private final List<ContextTransformer> contextTransformers;
    private final List<ContextSource> contextSources;
    private final List<InputGuardrail> inputGuardrails;
    private final List<OutputGuardrail> outputGuardrails;
    private final Optional<RuntimeAttestor> runtimeAttestor;

    private LocalAgentRunnerOptions(Builder builder) {
        this.clock = Objects.requireNonNull(builder.clock, "clock");
        this.executor = Optional.ofNullable(builder.executor);
        this.toolExecutor = Optional.ofNullable(builder.toolExecutor);
        if (builder.maxConcurrentRuns < 1
                || builder.maxConcurrentRuns > MAX_CONCURRENT_RUNS) {
            throw new IllegalArgumentException(
                    "maxConcurrentRuns must be in [1, 4096]");
        }
        this.maxConcurrentRuns = builder.maxConcurrentRuns;
        if (builder.maxToolConcurrency < 1
                || builder.maxToolConcurrency > MAX_TOOL_CONCURRENCY) {
            throw new IllegalArgumentException(
                    "maxToolConcurrency must be in [1, 1024]");
        }
        this.maxToolConcurrency = builder.maxToolConcurrency;
        this.idGenerator = Objects.requireNonNull(
                builder.idGenerator, "idGenerator");
        this.toolPolicy = Objects.requireNonNull(
                builder.toolPolicy, "toolPolicy");
        this.approvalProvider = builder.approvalProvider != null
                ? builder.approvalProvider
                : request -> CompletableFuture.completedFuture(
                        new ApprovalDecision(
                                ApprovalDecision.Outcome.REJECTED,
                                "system:local-runner",
                                "No approval provider is configured",
                                clock.instant()));
        this.sessionStore = Optional.ofNullable(builder.sessionStore);
        this.grantedCapabilities = validatedCapabilities(
                builder.grantedCapabilities);
        this.contextTransformers = validatedExtensions(
                builder.contextTransformers, "contextTransformer");
        this.contextSources = validatedExtensions(
                builder.contextSources, "contextSource");
        this.inputGuardrails = validatedExtensions(
                builder.inputGuardrails, "inputGuardrail");
        this.outputGuardrails = validatedExtensions(
                builder.outputGuardrails, "outputGuardrail");
        this.runtimeAttestor = Optional.ofNullable(builder.runtimeAttestor);
    }

    private static <T extends com.alibaba.compileflow.agent.api.extension.RuntimeExtension>
    List<T> validatedExtensions(List<T> extensions, String kind) {
        if (extensions.size() > MAX_EXTENSIONS_PER_KIND) {
            throw new IllegalArgumentException(
                    kind + " count must not exceed 256");
        }
        List<T> copy = List.copyOf(extensions);
        Set<String> identities = new HashSet<>();
        for (T extension : copy) {
            extension.validateIdentity();
            String identity = extension.id() + "@" + extension.version();
            if (!identities.add(identity)) {
                throw new IllegalArgumentException(
                        "Duplicate " + kind + ": " + identity);
            }
        }
        return copy;
    }

    private static Set<String> validatedCapabilities(Set<String> values) {
        Objects.requireNonNull(values, "grantedCapabilities");
        if (values.size() > MAX_GRANTED_CAPABILITIES) {
            throw new IllegalArgumentException(
                    "grantedCapabilities must not exceed 4096 entries");
        }
        TreeSet<String> normalized = new TreeSet<>();
        for (String value : values) {
            normalized.add(
                    com.alibaba.compileflow.agent.api.internal.AgentApiValues
                            .requireText(value, "grantedCapability", 256));
        }
        return Collections.unmodifiableSet(normalized);
    }

    public static Builder builder() {
        return new Builder();
    }

    public static LocalAgentRunnerOptions defaults() {
        return builder().build();
    }

    /** Copy these bindings so wrappers can replace only the policy they own. */
    public Builder toBuilder() {
        return new Builder(this);
    }

    public Clock clock() {
        return clock;
    }

    public Optional<Executor> executor() {
        return executor;
    }

    public Optional<Executor> toolExecutor() {
        return toolExecutor;
    }

    /** @return maximum runs admitted concurrently by this runner */
    public int maxConcurrentRuns() {
        return maxConcurrentRuns;
    }

    public int maxToolConcurrency() {
        return maxToolConcurrency;
    }

    public AgentIdGenerator idGenerator() {
        return idGenerator;
    }

    public ToolExecutionPolicy toolPolicy() {
        return toolPolicy;
    }

    public ApprovalProvider approvalProvider() {
        return approvalProvider;
    }

    public Optional<SessionStore> sessionStore() {
        return sessionStore;
    }

    public Set<String> grantedCapabilities() {
        return grantedCapabilities;
    }

    public List<ContextTransformer> contextTransformers() {
        return contextTransformers;
    }

    public List<ContextSource> contextSources() {
        return contextSources;
    }

    public List<InputGuardrail> inputGuardrails() {
        return inputGuardrails;
    }

    public List<OutputGuardrail> outputGuardrails() {
        return outputGuardrails;
    }

    public Optional<RuntimeAttestor> runtimeAttestor() {
        return runtimeAttestor;
    }

    public static final class Builder {

        private Clock clock = Clock.systemUTC();
        private Executor executor;
        private Executor toolExecutor;
        private int maxConcurrentRuns = 64;
        private int maxToolConcurrency = 1;
        private AgentIdGenerator idGenerator = AgentIdGenerator.uuid();
        private ToolExecutionPolicy toolPolicy = ToolExecutionPolicy.allowAll();
        private ApprovalProvider approvalProvider;
        private SessionStore sessionStore;
        private Set<String> grantedCapabilities = Set.of();
        private final List<ContextTransformer> contextTransformers =
                new ArrayList<>();
        private final List<ContextSource> contextSources = new ArrayList<>();
        private final List<InputGuardrail> inputGuardrails = new ArrayList<>();
        private final List<OutputGuardrail> outputGuardrails = new ArrayList<>();
        private RuntimeAttestor runtimeAttestor;

        private Builder() {
        }

        private Builder(LocalAgentRunnerOptions options) {
            this.clock = options.clock;
            this.executor = options.executor.orElse(null);
            this.toolExecutor = options.toolExecutor.orElse(null);
            this.maxConcurrentRuns = options.maxConcurrentRuns;
            this.maxToolConcurrency = options.maxToolConcurrency;
            this.idGenerator = options.idGenerator;
            this.toolPolicy = options.toolPolicy;
            this.approvalProvider = options.approvalProvider;
            this.sessionStore = options.sessionStore.orElse(null);
            this.grantedCapabilities = options.grantedCapabilities;
            this.contextTransformers.addAll(options.contextTransformers);
            this.contextSources.addAll(options.contextSources);
            this.inputGuardrails.addAll(options.inputGuardrails);
            this.outputGuardrails.addAll(options.outputGuardrails);
            this.runtimeAttestor = options.runtimeAttestor.orElse(null);
        }

        public Builder clock(Clock value) {
            this.clock = value;
            return this;
        }

        public Builder executor(Executor value) {
            this.executor = value;
            return this;
        }

        public Builder toolExecutor(Executor value) {
            this.toolExecutor = value;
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

        public Builder maxToolConcurrency(int value) {
            this.maxToolConcurrency = value;
            return this;
        }

        public Builder idGenerator(AgentIdGenerator value) {
            this.idGenerator = value;
            return this;
        }

        public Builder toolPolicy(ToolExecutionPolicy value) {
            this.toolPolicy = value;
            return this;
        }

        public Builder approvalProvider(ApprovalProvider value) {
            this.approvalProvider = value;
            return this;
        }

        public Builder sessionStore(SessionStore value) {
            this.sessionStore = value;
            return this;
        }

        public Builder grantedCapabilities(Set<String> values) {
            this.grantedCapabilities = Set.copyOf(values);
            return this;
        }

        public Builder contextTransformer(ContextTransformer value) {
            this.contextTransformers.add(
                    Objects.requireNonNull(value, "value"));
            return this;
        }

        public Builder contextTransformers(List<ContextTransformer> values) {
            this.contextTransformers.addAll(
                    Objects.requireNonNull(values, "values"));
            return this;
        }

        public Builder contextSource(ContextSource value) {
            this.contextSources.add(Objects.requireNonNull(value, "value"));
            return this;
        }

        public Builder contextSources(List<ContextSource> values) {
            this.contextSources.addAll(Objects.requireNonNull(values, "values"));
            return this;
        }

        public Builder inputGuardrail(InputGuardrail value) {
            this.inputGuardrails.add(Objects.requireNonNull(value, "value"));
            return this;
        }

        public Builder inputGuardrails(List<InputGuardrail> values) {
            this.inputGuardrails.addAll(Objects.requireNonNull(values, "values"));
            return this;
        }

        public Builder outputGuardrail(OutputGuardrail value) {
            this.outputGuardrails.add(Objects.requireNonNull(value, "value"));
            return this;
        }

        public Builder outputGuardrails(List<OutputGuardrail> values) {
            this.outputGuardrails.addAll(Objects.requireNonNull(values, "values"));
            return this;
        }

        public Builder runtimeAttestor(RuntimeAttestor value) {
            this.runtimeAttestor = value;
            return this;
        }

        public LocalAgentRunnerOptions build() {
            return new LocalAgentRunnerOptions(this);
        }
    }
}
