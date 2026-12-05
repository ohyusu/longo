package io.github.ohyusu.longo.core.interpreter;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelTool;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Exact Agent/Context binding retained through one Provider/Tool step.
 * Provider-visible capabilities and executable capabilities are one truth.
 */
public final class RunStepBinding {
    private final Agent agent;
    private final List<AgentMessage> modelConversation;
    private final ModelRequest modelRequest;
    private final String snapshotIdentity;
    private final Optional<String> promptCacheScope;
    private final RunStepAuthority authority;

    /**
     * Creates one immutable Provider-step binding.
     *
     * @param agent exact Agent definition for the step
     * @param modelConversation exact model-visible conversation
     * @param modelRequest exact Provider request
     * @param snapshotIdentity identity of the Harness snapshot used by the step
     */
    public RunStepBinding(Agent agent, List<AgentMessage> modelConversation, ModelRequest modelRequest,
            String snapshotIdentity) {
        this(agent, modelConversation, modelRequest, snapshotIdentity, Optional.empty());
    }

    /**
     * Creates one immutable Provider-step binding with optional logical-conversation
     * affinity for Provider prefix caches.
     *
     * @param agent exact Agent definition for the step
     * @param modelConversation exact model-visible conversation
     * @param modelRequest Provider request matching the conversation and Agent capabilities
     * @param snapshotIdentity identity of the Harness snapshot used by the step
     * @param promptCacheScope logical conversation identity for cache affinity, when available
     */
    public RunStepBinding(Agent agent, List<AgentMessage> modelConversation, ModelRequest modelRequest,
            String snapshotIdentity, Optional<String> promptCacheScope) {
        this(agent, modelConversation, modelRequest, snapshotIdentity, promptCacheScope,
                RunStepAuthority.UNRESTRICTED);
    }

    /**
     * Creates an exact Step with its owner-bound source authority.
     * @param agent exact executable Agent for this Step
     * @param modelConversation exact model-visible conversation
     * @param modelRequest exact Provider request
     * @param snapshotIdentity retained Harness snapshot identity
     * @param promptCacheScope optional logical conversation affinity
     * @param authority bounded source checks owned by the original Step authority
     * @hidden
     */
    public RunStepBinding(Agent agent, List<AgentMessage> modelConversation, ModelRequest modelRequest,
            String snapshotIdentity, Optional<String> promptCacheScope, RunStepAuthority authority) {
        this.authority = Objects.requireNonNull(authority, "authority");
        this.agent = Objects.requireNonNull(agent, "agent");
        this.modelConversation = List.copyOf(modelConversation);
        this.modelRequest = Objects.requireNonNull(modelRequest, "modelRequest");
        this.snapshotIdentity = Objects.requireNonNull(snapshotIdentity, "snapshotIdentity");
        this.promptCacheScope = Objects.requireNonNull(promptCacheScope, "promptCacheScope");
        ModelRequest expectedRequest = new ModelRequest(this.modelConversation,
                this.agent
                    .tools()
                    .stream()
                    .map(tool -> ModelTool.from(tool.spec()))
                    .toList(), this.agent.modelOptions(), this.agent.outputSchema());
        if (!expectedRequest.equals(this.modelRequest)) {
            throw new IllegalArgumentException(
                    "modelRequest must exactly match modelConversation and the executable Agent capabilities");
        }
        if (snapshotIdentity.isBlank() || snapshotIdentity.length() > 512) {
            throw new IllegalArgumentException("snapshotIdentity must be non-blank and bounded");
        }
    }

    /**
     * {@return source authority bound to this exact Step}
     */
    public RunStepAuthority authority() {
        return authority;
    }

    /**
     * {@return exact Agent definition for the step}
     */
    public Agent agent() {
        return agent;
    }

    /**
     * {@return exact model-visible conversation}
     */
    public List<AgentMessage> modelConversation() {
        return modelConversation;
    }

    /**
     * {@return exact Provider request}
     */
    public ModelRequest modelRequest() {
        return modelRequest;
    }

    /**
     * {@return identity of the Harness snapshot used by the step}
     */
    public String snapshotIdentity() {
        return snapshotIdentity;
    }

    /**
     * {@return stable logical conversation identity when the run belongs to a Session}
     */
    public Optional<String> promptCacheScope() {
        return promptCacheScope;
    }
}
