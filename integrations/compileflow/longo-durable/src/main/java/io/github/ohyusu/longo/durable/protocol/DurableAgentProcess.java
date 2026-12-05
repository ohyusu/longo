package io.github.ohyusu.longo.durable.protocol;

import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.protocol.runtime.AgentRunLimitsCodec;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.core.causal.AgentLoopState;
import io.github.ohyusu.longo.durable.DurableAgentDeployment;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.durable.binding.DurableAgentBindingIdentity;
import io.github.ohyusu.longo.durable.binding.DurableBindingIdentities;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessModelType;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * One immutable Process protocol for the Agent causal control algorithm.
 */
public final class DurableAgentProcess {
    private static final String PROCESS_CODE = "durable-agent";
    private static final String DEFINITION_RESOURCE = "META-INF/longo/processes/durable-agent.tbbpm.xml";
    /**
     * Bundled classpath definition atomically admitted with each local Start.
     *
     * <p>CompileFlow derives the exact durable identity from the resolved source. Published
     * {@code ProcessRef} versions and aliases are therefore intentionally absent from this local
     * adapter protocol.</p>
     */
    public static final ProcessDefinition.Classpath DEFINITION =
            ProcessDefinition.classpath(ProcessModelType.TBBPM, PROCESS_CODE, DEFINITION_RESOURCE);

    private DurableAgentProcess() {
    }

    /**
     * Creates the complete serializer-safe input frame for one Run.
     *
     * @param deployment exact pinned application deployment
     * @param request immutable invocation facts and limits
     * @param runId caller-owned logical and Process Run identity
     * @param startedAt authoritative start instant
     * @return validated initial Process frame
     */
    public static DurableAgentFrame initialFrame(DurableAgentDeployment deployment, AgentRequest request, RunId runId,
            Instant startedAt) {
        return createInitialFrame(deployment, request, runId, startedAt, null);
    }

    /**
     * Creates a Run from caller-frozen closed history without a Session projection writer.
     *
     * @param deployment exact pinned application deployment, with no Session projection binding
     * @param request new invocation messages, metadata and limits appended after the frozen history
     * @param runId caller-owned logical and Process Run identity
     * @param startedAt authoritative start instant from which the Run duration is measured
     * @param history immutable selected history and its retained descriptor
     * @return serializer-safe initial frame containing the selected history and invocation
     * @throws IllegalArgumentException if the deployment also binds a Session writer or the deadline overflows
     * @throws NullPointerException if a required argument is null
     */
    public static DurableAgentFrame initialFrame(DurableAgentDeployment deployment, AgentRequest request, RunId runId,
            Instant startedAt, DurableAgentInvocationHistory history) {
        return createInitialFrame(deployment, request, runId, startedAt, Objects.requireNonNull(history, "history"));
    }

    private static DurableAgentFrame createInitialFrame(DurableAgentDeployment deployment, AgentRequest request,
            RunId runId, Instant startedAt, DurableAgentInvocationHistory history) {
        DurableAgentDeployment exactDeployment = Objects.requireNonNull(deployment, "deployment");
        if (history != null && exactDeployment.session().isPresent()) {
            throw new IllegalArgumentException("Invocation history cannot also bind a Session projection writer");
        }
        AgentRequest invocation = Objects.requireNonNull(request, "request");
        RunLimits limits = invocation.limits();
        Instant deadline;
        try {
            deadline = Objects.requireNonNull(startedAt, "startedAt").plus(limits.maxDuration());
        } catch (DateTimeException | ArithmeticException invalid) {
            throw new IllegalArgumentException("Durable Agent deadline exceeds the Instant range", invalid);
        }
        AgentLoopState initial = AgentLoopState.start(initialCausalMessages(exactDeployment, invocation, history));
        return new DurableAgentFrame(DurableAgentFrame.SCHEMA_VERSION,
                DurableAgentBindingIdentity.create(exactDeployment).digest(), DurableAgentStateCodec.encode(initial),
                Objects.requireNonNull(runId, "runId").value(), deadline.toString(),
                AgentRunLimitsCodec.encode(limits), invocation.metadata(), Map.of(), Map.of(), Map.of(), Map.of(),
                false, false, 0, Map.of(), 0, Map.of(), Map.of(), List.of(), DurableAgentOutcome.active(),
                history == null ? null : history.descriptor(), null, new DurableAgentInteractions(0, Map.of()));
    }

    /**
     * Freezes one Session invocation. A missing deadline remains absent regardless
     * of RunLimits.maxDuration; physical model/tool attempts retain their own bounds.
     * @param deployment exact deployment
     * @param request immutable input and non-time invocation limits
     * @param runId stable Run identity
     * @param acceptedAt original database admission instant
     * @param deadline explicit absolute deadline, or null
     * @param history selected committed history prefix
     * @return exact canonical frame retaining Session admission and history
     */
    public static DurableAgentFrame initialSessionFrame(DurableAgentDeployment deployment, AgentRequest request,
            RunId runId, Instant acceptedAt, Instant deadline, DurableAgentInvocationHistory history) {
        Objects.requireNonNull(deployment, "deployment");
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(history, "history");
        if (deployment.session().isPresent()) {
            throw new IllegalArgumentException("Session invocation cannot bind another projection writer");
        }
        if (deadline == null && deployment.models().stream().anyMatch(model -> model.effectiveResponseWindow().isEmpty())) {
            throw new IllegalArgumentException("A Session without a deadline requires pinned provider response windows");
        }
        AgentLoopState initial = AgentLoopState.start(initialCausalMessages(deployment, request, history));
        return new DurableAgentFrame(DurableAgentFrame.SCHEMA_VERSION,
                DurableAgentBindingIdentity.create(deployment).digest(), DurableAgentStateCodec.encode(initial),
                Objects.requireNonNull(runId, "runId").value(),
                deadline == null ? null : WireScalars.microInstant(deadline),
                AgentRunLimitsCodec.encode(request.limits()), request.metadata(), Map.of(), Map.of(), Map.of(),
                Map.of(), false, false, 0, Map.of(), 0, Map.of(), Map.of(), List.of(), DurableAgentOutcome.active(),
                history.descriptor(), WireScalars.microInstant(acceptedAt), new DurableAgentInteractions(0, Map.of()));
    }

    private static List<AgentMessage> initialCausalMessages(DurableAgentDeployment deployment, AgentRequest request,
            DurableAgentInvocationHistory history) {
        Agent agent = deployment.agent();
        List<AgentMessage> messages = new ArrayList<>(request.messages().size() + 1);
        messages.add(AgentMessage.system(systemMessageId(agent), agent.instructions()));
        deployment
            .session()
            .ifPresent(session -> messages.addAll(session.priorMessages()));
        if (history != null) {
            messages.addAll(history.messages());
        }
        messages.addAll(request.messages());
        return List.copyOf(messages);
    }

    private static MessageId systemMessageId(Agent agent) {
        return MessageId.of(
                "dsys_"
                + DurableBindingIdentities
                            .digest(agent.id().value() + '\n' + agent.version() + '\n' + agent.instructions())
                            .substring(0, 48));
    }
}
