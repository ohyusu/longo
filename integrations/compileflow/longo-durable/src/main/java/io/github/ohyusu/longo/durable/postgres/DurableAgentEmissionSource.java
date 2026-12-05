package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.durable.evidence.DurableEvidenceStore;
import io.github.ohyusu.longo.durable.evidence.EvidenceDocuments;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentFrame;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Extracts a self-contained accepted Agent prefix from the native Turn's old and new
 * committed-state candidates. Operational Effect completion alone never calls this algorithm.
 * The Host's fixed ACCEPTED_PREFIX publication adapter uses this domain algorithm.
 */
public final class DurableAgentEmissionSource {
    /** Schema identity of accepted Agent-prefix emissions. */
    public static final String SCHEMA = "compileflow-agent.accepted-fact/v1";
    private static final JsonMapper JSON = JsonMapper
        .builder()
        .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .build();
    private static final String PUBLICATION_OWNER = "publicationOwner";
    private final EvidenceDocuments documents;

    /**
     * Reads committed-state candidates from the retained evidence store.
     *
     * @param evidence borrowed source of exact Agent frame documents
     */
    public DurableAgentEmissionSource(DurableEvidenceStore evidence) {
        documents = new EvidenceDocuments(Objects.requireNonNull(evidence, "evidence"));
    }

    /**
     * Extracts candidate facts; only the native lease-fenced Turn commit publishes them.
     * @param runId original Run identity
     * @param processId original root Process identity
     * @param previousFrontiers last committed root values
     * @param nextFrontiers candidate root values
     * @param terminalOutput declared return values at successful completion
     * @return accepted Agent-prefix candidates, without allocating publication identities
     */
    public List<DurableStore.Emission> deriveEmissions(ProcessRunId runId, UUID processId,
            List<Map<String, Object>> previousFrontiers, List<Map<String, Object>> nextFrontiers,
            Map<String, Object> terminalOutput) {
        AcceptedTransition transition = transition(runId, previousFrontiers, nextFrontiers, terminalOutput);
        if (transition == null || transition.previous().frameRef().equals(transition.next().frameRef())) {
            return List.of();
        }
        DurableAgentContinuation next = transition.next();
        DurableAgentFrame before = transition.before();
        DurableAgentFrame after = transition.after();
        List<?> oldMessages = messages(before);
        List<?> newMessages = messages(after);
        if (before.agentState().equals(after.agentState()) && before.outcome().equals(after.outcome())) {
            return List.of();
        }
        Map<String, Object> accepted = new LinkedHashMap<>();
        accepted.put("schemaVersion", 1);
        accepted.put("runId", runId.value());
        accepted.put("sourceFrame", next.frameRef());
        accepted.put("fromMessage", oldMessages.size());
        accepted.put("toMessage", newMessages.size());
        accepted.put("messages", newMessages.subList(oldMessages.size(), newMessages.size()));
        accepted.put("usage", after.agentState().get("usage"));
        accepted.put("phase", after.agentState().get("phase"));
        accepted.put("outcome", after.outcome());
        return List.of(new DurableStore.Emission(SCHEMA, new DurableStore.Envelope(JSON.writeValueAsBytes(accepted))));
    }

    private DurableAgentFrame frame(DurableAgentContinuation continuation) {
        DurableAgentFrame frame = documents.read(continuation.frameRef(), DurableAgentFrame.class);
        if (!frame.agentRunId().equals(continuation.runId())) {
            throw new IllegalStateException("Frame Run identity differs");
        }
        return frame;
    }

    private static List<?> messages(DurableAgentFrame frame) {
        Object messages = frame.agentState().get("messages");
        if (!(messages instanceof List<?> values)) {
            throw new IllegalStateException("Agent message prefix is unavailable");
        }
        return values;
    }

    /**
     * Only the explicitly identified foreground may close publication before native settlement.
     * DONE must agree with its immutable terminal frame; a route label alone is not evidence.
     * A graph without a foreground owner seals only at the native terminal Store boundary.
     * @param runId original Run identity
     * @param processId original root Process identity
     * @param previousFrontiers last committed root values
     * @param nextFrontiers candidate root values
     * @param terminalOutput declared return values at successful completion
     * @return whether the candidate Turn closes publication for the foreground owner
     */
    public boolean shouldSealEmissions(ProcessRunId runId, UUID processId,
            List<Map<String, Object>> previousFrontiers, List<Map<String, Object>> nextFrontiers,
            Map<String, Object> terminalOutput) {
        if (!marked(previousFrontiers) && !marked(nextFrontiers)) {
            return false;
        }
        AcceptedTransition transition = transition(runId, previousFrontiers, nextFrontiers, terminalOutput);
        return transition != null && transition.ownedPublication() && transition.next().done();
    }

    private AcceptedTransition transition(ProcessRunId runId, List<Map<String, Object>> previousFrontiers,
            List<Map<String, Object>> nextFrontiers, Map<String, Object> terminalOutput) {
        Foreground previous = foreground(previousFrontiers, runId);
        Foreground candidate = foreground(nextFrontiers, runId);
        boolean marked = previous.marked() || candidate.marked();
        if (previous.marked() && !candidate.marked() || previous.owner() && !candidate.owner()) {
            throw new IllegalStateException("Agent publication cannot lose its foreground owner");
        }
        DurableAgentContinuation next = candidate.continuation();
        Object terminal = terminalOutput.get("result");
        if (marked && terminalOutput.containsKey("result")) {
            if (!(terminal instanceof DurableAgentContinuation result) || !candidate.owner() || !result.done()
                    || next.done() && !result.equals(next)) {
                throw new IllegalStateException("Terminal result differs from the exact foreground continuation");
            }
            // A SucceededTurn supplies its old roots again; the terminal result carries its last advance.
            // An already-DONE foreground above cannot be replaced by that final result.
            next = result;
        } else if (terminal instanceof DurableAgentContinuation result) {
            next = result;
        }
        DurableAgentContinuation before = previous.continuation();
        if (before == null && next == null) {
            return null;
        }
        if (before == null || next == null || !runId.value().equals(before.runId())
                || !runId.value().equals(next.runId())) {
            throw new IllegalStateException("Agent publication requires one exact root continuation");
        }
        if (marked && !candidate.owner() && !before.equals(next)) {
            throw new IllegalStateException("Unassigned foreground cannot change its publication baseline");
        }
        if (!marked && before.frameRef().equals(next.frameRef())) {
            return null;
        }
        DurableAgentFrame oldFrame = frame(before);
        DurableAgentFrame nextFrame = before.frameRef().equals(next.frameRef()) ? oldFrame : frame(next);
        if (marked) {
            if (before.done() != oldFrame.done() || next.done() != nextFrame.done()) {
                throw new IllegalStateException("Foreground DONE route and terminal frame disagree");
            }
            if (previous.owner() && before.done() && !before.equals(next)) {
                throw new IllegalStateException("Sealed foreground continuation is immutable");
            }
        }
        List<?> oldMessages = messages(oldFrame);
        List<?> nextMessages = messages(nextFrame);
        if (nextMessages.size() < oldMessages.size()
                || !nextMessages.subList(0, oldMessages.size()).equals(oldMessages)) {
            throw new IllegalStateException("Accepted Agent facts cannot rewrite their prior prefix");
        }
        return new AcceptedTransition(before, next, oldFrame, nextFrame, candidate.owner());
    }

    private static boolean marked(List<Map<String, Object>> frontiers) {
        return frontiers.stream().anyMatch(frontier -> frontier.containsKey(PUBLICATION_OWNER));
    }

    private static Foreground foreground(List<Map<String, Object>> frontiers, ProcessRunId runId) {
        boolean marked = marked(frontiers);
        DurableAgentContinuation selected = null;
        DurableAgentContinuation baseline = null;
        boolean conflictingBaseline = false;
        for (Map<String, Object> frontier : frontiers) {
            Object raw = frontier.get("continuation");
            if (!marked) {
                if (raw instanceof DurableAgentContinuation value) {
                    if (selected != null) {
                        throw new IllegalStateException("Agent publication requires a single root frontier");
                    }
                    selected = value;
                }
                continue;
            }
            if (!(frontier.get(PUBLICATION_OWNER) instanceof Boolean owner)
                    || !(raw instanceof DurableAgentContinuation value)) {
                throw new IllegalStateException("Agent foreground ownership requires a typed marker and continuation");
            }
            if (!runId.value().equals(value.runId())) {
                throw new IllegalStateException("Agent frontier belongs to another Run");
            }
            if (baseline == null) {
                baseline = value;
            } else if (!baseline.equals(value)) {
                conflictingBaseline = true;
            }
            if (owner) {
                if (selected != null) {
                    throw new IllegalStateException("Agent publication requires exactly one foreground owner");
                }
                selected = value;
            }
        }
        if (!marked) {
            return new Foreground(selected, false, false);
        }
        if (selected != null) {
            return new Foreground(selected, true, true);
        }
        if (conflictingBaseline) {
            throw new IllegalStateException("Unassigned foreground requires an identical publication baseline");
        }
        return new Foreground(baseline, true, false);
    }

    private record Foreground(DurableAgentContinuation continuation, boolean marked, boolean owner) {}

    private record AcceptedTransition(DurableAgentContinuation previous, DurableAgentContinuation next,
            DurableAgentFrame before, DurableAgentFrame after, boolean ownedPublication) {}
}
