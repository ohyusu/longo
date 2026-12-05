package io.github.ohyusu.longo.durable.admission;

import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import com.alibaba.compileflow.durable.spi.wait.DurableWaitDescriptionContext;
import com.alibaba.compileflow.durable.spi.wait.DurableWaitDescriptionProvider;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic outward description of the bundled Tool-approval Wait.
 */
public final class DurableAgentWaitDescriptionProvider implements DurableWaitDescriptionProvider {
    /**
     * Bundled Process node that waits for exact-call approval.
     */
    public static final String TOOL_APPROVAL_NODE = "toolApproval";
    /**
     * Bundled Process node that waits for an answer to the exact frozen user question.
     */
    public static final String USER_QUESTION_NODE = "userQuestion";
    private final DurableWaitDescriptionProvider fallback;

    /**
     * Creates a provider that leaves unrelated Waits undescribed.
     */
    public DurableAgentWaitDescriptionProvider() {
        this(DurableWaitDescriptionProvider.defaults());
    }

    /**
     * Creates a provider that delegates every unrelated Process Wait.
     *
     * @param fallback deterministic application provider for unrelated Waits
     */
    public DurableAgentWaitDescriptionProvider(DurableWaitDescriptionProvider fallback) {
        this.fallback = Objects.requireNonNull(fallback, "fallback");
    }

    @Override
    public Map<String, Object> describeWait(DurableWaitDescriptionContext context) throws Exception {
        Objects.requireNonNull(context, "context");
        if (!DurableAgentProcess.DEFINITION.code().equals(context.processCode())
                || (!TOOL_APPROVAL_NODE.equals(context.nodeId()) && !USER_QUESTION_NODE.equals(context.nodeId()))) {
            return fallback.describeWait(context);
        }
        if (!(context.state().get("continuation") instanceof DurableAgentContinuation continuation)
                || (TOOL_APPROVAL_NODE.equals(context.nodeId()) ? !continuation.approval() : !continuation.question())) {
            throw new IllegalStateException("Interaction Wait has no exact pending request");
        }
        return Map.copyOf(continuation.interaction());
    }
}
