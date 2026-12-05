package io.github.ohyusu.longo.harness.step;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.CancellationToken;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Bounded causal facts available while materializing one Harness step.
 */
public final class HarnessStepContext {
    /**
     * Hard safety ceiling applied after causal conversation projection.
     */
    public static final int ABSOLUTE_MAX_CONVERSATION_MESSAGES = 65_536;
    private final AgentId agentId;
    private final Optional<SessionId> sessionId;
    private final RunId runId;
    private final TurnId turnId;
    private final int providerTurnNumber;
    private final List<AgentMessage> conversation;
    private final Set<MessageId> priorUserMessageIds;
    private final ModelUsage cumulativeUsage;
    private final Map<String, String> requestMetadata;
    private final RunLimits runLimits;
    private final Instant deadline;
    private final CancellationToken cancellationToken;

    private HarnessStepContext(Builder builder) {
        this.agentId = Objects.requireNonNull(builder.agentId, "agentId");
        this.sessionId = Optional.ofNullable(builder.sessionId);
        this.runId = Objects.requireNonNull(builder.runId, "runId");
        this.turnId = Objects.requireNonNull(builder.turnId, "turnId");
        if (builder.providerTurnNumber < 1 || builder.providerTurnNumber > builder.runLimits.maxProviderTurns()) {
            throw new IllegalArgumentException("providerTurnNumber must be within the run Provider-turn limit");
        }
        this.providerTurnNumber = builder.providerTurnNumber;
        this.conversation = List.copyOf(builder.conversation);
        this.priorUserMessageIds = builder.priorUserMessageIds;
        if (conversation.size() > ABSOLUTE_MAX_CONVERSATION_MESSAGES) {
            throw new IllegalArgumentException("conversation must already be bounded to 65536 messages");
        }
        this.requestMetadata = Map.copyOf(new LinkedHashMap<>(builder.requestMetadata));
        this.cumulativeUsage = Objects.requireNonNull(builder.cumulativeUsage, "cumulativeUsage");
        this.runLimits = Objects.requireNonNull(builder.runLimits, "runLimits");
        this.deadline = Objects.requireNonNull(builder.deadline, "deadline");
        this.cancellationToken = Objects.requireNonNull(builder.cancellationToken, "cancellationToken");
    }

    /**
     * Starts a bounded Step context with exact causal identities and an absolute deadline.
     *
     * @param agentId immutable Agent identity
     * @param runId exact run identity
     * @param turnId exact provider-turn identity
     * @param deadline absolute Step deadline
     * @return builder requiring stable Step identity and deadline
     */
    public static Builder builder(AgentId agentId, RunId runId, TurnId turnId, Instant deadline) {
        return new Builder(agentId, runId, turnId, deadline);
    }

    /**
     * {@return Agent definition identity}
     */
    public AgentId agentId() {
        return agentId;
    }

    /**
     * {@return associated conversation Session identity when this is a stateful run}
     */
    public Optional<SessionId> sessionId() {
        return sessionId;
    }

    /**
     * {@return current run identity}
     */
    public RunId runId() {
        return runId;
    }

    /**
     * {@return current provider-turn identity}
     */
    public TurnId turnId() {
        return turnId;
    }

    /**
     * {@return one-based Provider turn being materialized}
     */
    public int providerTurnNumber() {
        return providerTurnNumber;
    }

    /**
     * {@return already bounded, causally closed conversation projection}
     */
    public List<AgentMessage> conversation() {
        return conversation;
    }

    /** {@return identities of user inputs loaded from runs preceding this invocation} */
    public Set<MessageId> priorUserMessageIds() {
        return priorUserMessageIds;
    }

    /**
     * {@return exact Provider usage observed before this turn}
     */
    public ModelUsage cumulativeUsage() {
        return cumulativeUsage;
    }

    /**
     * {@return immutable explicit request metadata}
     */
    public Map<String, String> requestMetadata() {
        return requestMetadata;
    }

    /**
     * {@return exact invocation limits governing this run}
     */
    public RunLimits runLimits() {
        return runLimits;
    }

    /**
     * {@return absolute step deadline}
     */
    public Instant deadline() {
        return deadline;
    }

    /**
     * {@return cooperative cancellation token}
     */
    public CancellationToken cancellationToken() {
        return cancellationToken;
    }

    /**
     * Bounded builder; it is not a service locator.
     */
    public static final class Builder {
        private final AgentId agentId;
        private final RunId runId;
        private final TurnId turnId;
        private final Instant deadline;
        private SessionId sessionId;
        private List<AgentMessage> conversation = List.of();
        private Set<MessageId> priorUserMessageIds = Set.of();
        private int providerTurnNumber = 1;
        private ModelUsage cumulativeUsage = ModelUsage.zero();
        private Map<String, String> requestMetadata = Map.of();
        private RunLimits runLimits = RunLimits.defaults();
        private CancellationToken cancellationToken = () -> false;

        private Builder(AgentId agentId, RunId runId, TurnId turnId, Instant deadline) {
            this.agentId = agentId;
            this.runId = runId;
            this.turnId = turnId;
            this.deadline = deadline;
        }

        /**
         * Associates this stateful run with its conversation Session identity.
         *
         * @param value associated conversation Session identity
         * @return this builder
         */
        public Builder sessionId(SessionId value) {
            this.sessionId = value;
            return this;
        }

        /**
         * Sets the one-based Provider turn to materialize within the invocation's turn limit.
         *
         * @param value one-based Provider turn being materialized
         * @return this builder
         */
        public Builder providerTurnNumber(int value) {
            this.providerTurnNumber = value;
            return this;
        }

        /**
         * Supplies the already bounded causal conversation projection to copy when built.
         *
         * @param value pre-bounded causal projection
         * @return this builder
         */
        public Builder conversation(List<AgentMessage> value) {
            this.conversation = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Supplies user message identities recovered from prior runs.
         * @param value prior user message identities in the original conversation
         * @return this builder
         */
        public Builder priorUserMessageIds(Set<MessageId> value) {
            if (value.size() > ABSOLUTE_MAX_CONVERSATION_MESSAGES) {
                throw new IllegalArgumentException("Prior user messages exceed the conversation bound");
            }
            this.priorUserMessageIds = Set.copyOf(value);
            return this;
        }

        /**
         * Sets the cumulative Provider usage observed before this Step.
         *
         * @param value exact cumulative usage observed before this turn
         * @return this builder
         */
        public Builder cumulativeUsage(ModelUsage value) {
            this.cumulativeUsage = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Supplies explicit request metadata to copy when the Step context is built.
         *
         * @param value explicit request metadata
         * @return this builder
         */
        public Builder requestMetadata(Map<String, String> value) {
            this.requestMetadata = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Sets the exact invocation limits governing materialization of this run.
         *
         * @param value exact invocation limits
         * @return this builder
         */
        public Builder runLimits(RunLimits value) {
            this.runLimits = Objects.requireNonNull(value, "value");
            return this;
        }

        /**
         * Binds the cooperative cancellation signal available during materialization.
         *
         * @param value cooperative cancellation token
         * @return this builder
         */
        public Builder cancellationToken(CancellationToken value) {
            this.cancellationToken = value;
            return this;
        }

        /**
         * Validates Step bounds and freezes the conversation and metadata projections.
         *
         * @return immutable validated step context
         */
        public HarnessStepContext build() {
            return new HarnessStepContext(this);
        }
    }
}
