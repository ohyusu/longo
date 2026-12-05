package io.github.ohyusu.longo.durable;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.HashSet;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Closed history frozen for one invocation, independently of its capability deployment.
 * The caller owns snapshot selection and admission CAS. This value grants no Session write
 * authority; messages are retained once in the initial Agent frame.
 */
public record DurableAgentInvocationHistory(SessionId sessionId, long snapshotHead, List<AgentMessage> messages) {
    private static final int MAX_MESSAGES = 65_536;

    /**
     * Copies and validates a closed causal history at the selected snapshot.
     *
     * @param sessionId Session whose immutable prefix was selected
     * @param snapshotHead retained snapshot boundary, zero only for empty history
     * @param messages bounded causal messages, excluding SYSTEM and CONTEXT roles
     */
    public DurableAgentInvocationHistory {
        sessionId = Objects.requireNonNull(sessionId, "sessionId");
        messages = Objects.requireNonNull(messages, "messages");
        new Descriptor(sessionId.value(), snapshotHead, messages.size());
        messages = List.copyOf(messages);
        if (messages
            .stream()
            .anyMatch(message -> message.role() == MessageRole.SYSTEM || message.role() == MessageRole.CONTEXT)) {
            throw new IllegalArgumentException("Invocation history contains a non-causal role");
        }
        var checked = new ArrayList<AgentMessage>(messages.size() + 1);
        var identities = new HashSet<MessageId>();
        messages.forEach(message -> identities.add(message.id()));
        MessageId validationId;
        int suffix = 0;
        do {
            validationId = MessageId.of("durable_history_validation_" + suffix++);
        } while (identities.contains(validationId));
        checked.add(AgentMessage.system(validationId, "History"));
        checked.addAll(messages);
        AgentTranscript.persisted(checked);
    }

    /**
     * Describes the original history boundary without carrying message contents.
     *
     * @return immutable Session, snapshot and initial-message-count identity
     */
    public Descriptor descriptor() {
        return new Descriptor(sessionId.value(), snapshotHead, messages.size());
    }

    @Override
    public String toString() {
        return "DurableAgentInvocationHistory[sessionId=" + sessionId + ", snapshotHead=" + snapshotHead + ", messages="
                + messages.size() + "]";
    }

    /**
     * Initial history boundary, carried unchanged through later compaction and execution.
     * The count describes only the initial frame and must never slice a progressed transcript.
     * Every field is required in retained evidence, including explicit zeros for an empty history.
     */
    public record Descriptor(@JsonProperty(required = true) String sessionId,
            @JsonProperty(required = true) long snapshotHead,
            @JsonProperty(required = true) int initialHistoryMessageCount) {
        /**
         * Validates the identity and bounded initial history count.
         *
         * @param sessionId Session identity of the initial history
         * @param snapshotHead nonnegative snapshot boundary below {@link Long#MAX_VALUE}
         * @param initialHistoryMessageCount initial frame history count, at most 65,536
         */
        public Descriptor {
            SessionId.of(Objects.requireNonNull(sessionId, "sessionId"));
            if (snapshotHead < 0 || snapshotHead == Long.MAX_VALUE || initialHistoryMessageCount < 0
                    || initialHistoryMessageCount > MAX_MESSAGES || snapshotHead == 0 && initialHistoryMessageCount != 0) {
                throw new IllegalArgumentException("Invocation history has an invalid snapshot bound");
            }
        }
    }
}
