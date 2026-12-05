package io.github.ohyusu.longo.durable.postgres;

import java.util.stream.Collectors;
import java.sql.Connection;
import java.sql.SQLException;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException.Failure;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.durable.postgres.PostgresDurableAgentProtocol.SessionFact;
import io.github.ohyusu.longo.protocol.runtime.AgentObservationCodec;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import com.alibaba.compileflow.durable.spi.store.DurableStore;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reconstructs reusable model history from a fixed, immutable PostgreSQL Session prefix.
 * Canonical facts remain complete: an unfinished terminal Tool batch is omitted only from
 * the model view, never repaired with a fabricated Tool result or removed from storage.
 */
public final class PostgresDurableAgentHistory {
    /** Schema identity of admitted Session USER-input facts. */
    public static final String INPUT_SCHEMA = "compileflow-agent.session-input/v1";
    /** Maximum requested history size and canonical facts visited per reconstruction. */
    public static final int MAX_MESSAGES = 65_536;
    private static final int PAGE_SIZE = 256;
    private static final long MAX_RECONSTRUCTION_BYTES = 64L * 1024 * 1024;
    private static final JsonMapper JSON = JsonMapper
        .builder()
        .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
        .build();
    private final PostgresDurableAgentProtocol protocol;

    /**
     * Uses one admitted protocol scope to reconstruct immutable Session history.
     *
     * @param protocol borrowed source of Session facts and Run settlement receipts
     */
    public PostgresDurableAgentHistory(PostgresDurableAgentProtocol protocol) {
        this.protocol = Objects.requireNonNull(protocol, "protocol");
    }

    /**
     * The requested position provably cuts an immutable, fully published Run. Storage faults,
     * unsupported facts and incomplete projection are deliberately not classified as invalid input.
     */
    public static final class InvalidHistoryHeadException extends IllegalArgumentException {
        private InvalidHistoryHeadException() {
            super("Requested head cuts an already closed Run publication prefix");
        }
    }

    /** A valid bounded snapshot cannot supply the exact source selected by this submission. */
    static final class SummarySourceUnavailableException extends IllegalArgumentException {
        private SummarySourceUnavailableException() {
            super("Selected Summary source differs from the bounded history snapshot");
        }
    }

    /**
     * Captures one head; later appends never enter the returned snapshot.
     *
     * @param sessionId Session whose current head is captured
     * @param maximumMessages maximum closed model-history suffix, from zero through 65,536
     * @return validated history bound to that captured head
     */
    public DurableAgentInvocationHistory capture(String sessionId, int maximumMessages) {
        return protocol.transaction(connection -> atSnapshot(connection, sessionId,
                protocol.sessionHead(connection, sessionId), maximumMessages));
    }

    /**
     * Reads newest complete Run groups first, stopping once the requested suffix is available.
     * A horizon inside an open or partially projected publication cannot be used for a new turn.
     * Unknown application mutation schemas require their own explicit interpretation.
     * Each read is bounded to 65,536 canonical facts and 64 MiB across all visited Runs.
     *
     * @param sessionId Session owning the retained facts
     * @param head exact immutable head ending at a complete publication boundary, or zero
     * @param maximumMessages maximum closed model-history suffix, from zero through 65,536
     * @return bounded causal history without fabricated Tool results
     */
    public DurableAgentInvocationHistory atSnapshot(String sessionId, long head, int maximumMessages) {
        requireBounds(head, maximumMessages);
        return protocol.transaction(connection -> atSnapshot(connection, sessionId, head, maximumMessages));
    }

    // The caller retains the transaction and connection lifecycle.
    DurableAgentInvocationHistory atSnapshot(Connection connection, String sessionId, long head,
            int maximumMessages) throws SQLException {
        requireBounds(head, maximumMessages);
        if (protocol.sessionHead(connection, sessionId) < head) {
            throw conflict("Session no longer contains the requested head");
        }
        if (head == 0) {
            return new DurableAgentInvocationHistory(SessionId.of(sessionId), head, List.of());
        }
        requireCompleteHead(connection, sessionId, head);
        if (maximumMessages == 0) {
            return new DurableAgentInvocationHistory(SessionId.of(sessionId), head, List.of());
        }
        long before = head + 1;
        long runEnd = head;
        long readBytes = 0;
        int readFacts = 0;
        List<SessionFact> reversed = new ArrayList<>();
        // Older Run groups arrive last; prepending must not repeatedly move the retained newer suffix.
        ArrayDeque<AgentMessage> history = new ArrayDeque<>();
        while (before > 1 && history.size() < maximumMessages) {
            List<SessionFact> page = protocol.sessionFactsBefore(connection, sessionId, before, PAGE_SIZE);
            if (page.isEmpty()) {
                throw conflict("Session history has a missing fact");
            }
            for (SessionFact fact : page) {
                if (fact.position() != before - 1) {
                    throw conflict("Session history has a missing or reordered fact");
                }
                before = fact.position();
                if (fact.originKind().equals("MUTATION") && PostgresForkHistory.GENESIS.equals(fact.fact().schema())) {
                    if (fact.position() != 1 || runEnd != 1 || !reversed.isEmpty()) throw conflict("Fork genesis must precede original Run groups");
                    List<AgentMessage> inherited = protocol.forkHistory(connection, sessionId, fact,
                            MAX_RECONSTRUCTION_BYTES - readBytes, MAX_MESSAGES - readFacts);
                    for (int index = inherited.size() - 1; index >= 0; index--) {
                        history.addFirst(inherited.get(index));
                    }
                    break;
                }
                if (!fact.originKind().equals("INPUT") && !fact.originKind().equals("EMISSION")) {
                    throw conflict("Session mutation requires an explicit history interpretation");
                }
                readBytes = Math.addExact(readBytes, fact.fact().payload().bytes().length);
                if (readBytes > MAX_RECONSTRUCTION_BYTES || ++readFacts > MAX_MESSAGES) {
                    throw conflict("Session history exceeds its reconstruction bound");
                }
                reversed.add(fact);
                if (!fact.originKind().equals("INPUT")) {
                    continue;
                }
                var receipt = protocol.requireRun(connection, fact.runId());
                if (!sessionId.equals(receipt.sessionId()) || !Objects.equals(receipt.inputPosition(), fact.position())) {
                    throw conflict("Session input differs from its admission");
                }
                long publicationSequence = protocol.historyPublicationSequence(connection, fact.runId());
                if (Math.addExact(receipt.inputPosition(), publicationSequence) != runEnd
                        || publicationSequence != reversed.size() - 1L) {
                    throw conflict("Requested head cuts a Run publication prefix");
                }
                Collections.reverse(reversed);
                List<DurableStore.Emission> emissions = new ArrayList<>();
                for (int index = 1; index < reversed.size(); index++) {
                    SessionFact emission = reversed.get(index);
                    if (!emission.originKind().equals("EMISSION") || !fact.runId().equals(emission.runId())
                            || !Objects.equals(emission.emissionSequence(), (long) index)) {
                        throw conflict("Session Run publication is not contiguous");
                    }
                    emissions.add(emission.fact());
                }
                List<AgentMessage> runMessages = closedRun(fact.runId(), fact.fact(), emissions);
                for (int index = runMessages.size() - 1; index >= 0; index--) {
                    history.addFirst(runMessages.get(index));
                }
                reversed.clear();
                runEnd = fact.position() - 1;
                if (history.size() >= maximumMessages) {
                    break;
                }
            }
        }
        if (!reversed.isEmpty()) {
            throw conflict("Session history has no matching admitted input");
        }
        return new DurableAgentInvocationHistory(SessionId.of(sessionId), head,
                closedSuffix(List.copyOf(history), maximumMessages));
    }

    /** Source reads stay bounded independently of the final projected Provider input. */
    DurableAgentInvocationHistory forInput(String sessionId, long head, int maximumHistoryMessages,
            int maximumInputHistory, Optional<List<AgentMessage>> summaryInput) {
        Objects.requireNonNull(summaryInput, "summaryInput");
        if (maximumInputHistory < 0) throw new IllegalArgumentException("Negative input history bound");
        int maximum = summaryInput.isPresent() ? maximumHistoryMessages
                : Math.min(maximumHistoryMessages, maximumInputHistory);
        return selectForInput(atSnapshot(sessionId, head, maximum), maximumInputHistory, summaryInput);
    }

    static DurableAgentInvocationHistory selectForInput(DurableAgentInvocationHistory snapshot,
            int maximumInputHistory, Optional<List<AgentMessage>> summaryInput) {
        Objects.requireNonNull(snapshot, "snapshot");
        Objects.requireNonNull(summaryInput, "summaryInput");
        if (maximumInputHistory < 0) throw new IllegalArgumentException("Negative input history bound");
        List<AgentMessage> selected;
        if (summaryInput.isEmpty()) {
            selected = closedSuffix(snapshot.messages(), maximumInputHistory);
        } else {
            List<AgentMessage> original = List.copyOf(summaryInput.orElseThrow());
            AgentTranscript.persisted(original);
            if (original.size() < 2 || original.get(0).role() != MessageRole.SYSTEM)
                throw conflict("Selected Summary has no original causal source window");
            List<AgentMessage> source = original.subList(1, original.size());
            List<AgentMessage> current = snapshot.messages();
            int start = current.indexOf(source.get(0));
            if (start < 0 || source.size() > current.size() - start
                    || !current.subList(start, start + source.size()).equals(source))
                throw new SummarySourceUnavailableException();
            selected = current.subList(start, current.size());
        }
        return new DurableAgentInvocationHistory(snapshot.sessionId(), snapshot.snapshotHead(), selected);
    }

    private static void requireBounds(long head, int maximumMessages) {
        if (head < 0 || head == Long.MAX_VALUE || maximumMessages < 0 || maximumMessages > MAX_MESSAGES) {
            throw new IllegalArgumentException("Invalid Session history bound");
        }
    }

    private void requireCompleteHead(Connection connection, String sessionId, long head) throws SQLException {
        var facts = protocol.sessionFactsBefore(connection, sessionId, head + 1, 1);
        if (facts.size() != 1 || facts.get(0).position() != head) {
            throw conflict("Session history has a missing fact");
        }
        SessionFact fact = facts.get(0);
        if ("MUTATION".equals(fact.originKind()) && PostgresForkHistory.GENESIS.equals(fact.fact().schema())) {
            if (head != 1 || fact.runId() != null || fact.emissionSequence() != null || fact.requestId() == null) throw conflict("Invalid Fork genesis identity");
            protocol.forkHistory(connection, sessionId, fact, MAX_RECONSTRUCTION_BYTES, MAX_MESSAGES);
            return;
        }
        boolean input = "INPUT".equals(fact.originKind());
        if ((!input && !"EMISSION".equals(fact.originKind()))
                || !(input ? INPUT_SCHEMA : DurableAgentEmissionSource.SCHEMA).equals(fact.fact().schema())) {
            throw conflict("Session head requires an explicit history interpretation");
        }
        if (fact.runId() == null || fact.requestId() != null || input && fact.emissionSequence() != null
                || !input && (fact.emissionSequence() == null || fact.emissionSequence() < 1)) {
            throw conflict("Session head has invalid Run provenance");
        }
        var receipt = protocol.requireRun(connection, fact.runId());
        long sequence = input ? 0 : fact.emissionSequence();
        if (!sessionId.equals(receipt.sessionId()) || receipt.inputPosition() == null
                || Math.addExact(receipt.inputPosition(), sequence) != head) {
            throw conflict("Session head differs from its admission");
        }
        long publicationSequence = protocol.historyPublicationSequence(connection, fact.runId());
        if (publicationSequence < sequence) {
            throw conflict("Session head exceeds its complete Run publication");
        }
        if (publicationSequence > sequence) {
            throw new InvalidHistoryHeadException();
        }
    }

    /**
     * Encodes the exact accepted USER input and initial transcript offset before any emissions.
     *
     * @param messages nonempty bounded list of accepted USER messages
     * @param priorMessageCount count of retained history messages before this input
     * @return canonical input fact carrying the initial transcript offset
     */
    public static DurableStore.Emission inputFact(List<AgentMessage> messages, int priorMessageCount) {
        if (messages.size() > MAX_MESSAGES) {
            throw new IllegalArgumentException("Session input requires bounded USER messages");
        }
        List<AgentMessage> input = List.copyOf(messages);
        if (input.isEmpty() || input.size() > MAX_MESSAGES || priorMessageCount < 0 || priorMessageCount > MAX_MESSAGES
                || input.stream().anyMatch(message -> message.role() != MessageRole.USER)) {
            throw new IllegalArgumentException("Session input requires bounded USER messages");
        }
        AgentTranscript.persisted(withSystem(input));
        return new DurableStore.Emission(INPUT_SCHEMA,
                new DurableStore.Envelope(JSON.writeValueAsBytes(Map.of("schemaVersion", 1, "messages",
                        AgentObservationCodec.encodeMessages(input), "initialMessageCount",
                        Math.addExact(1 + priorMessageCount, input.size())))));
    }

    static List<AgentMessage> closedRun(ProcessRunId runId, DurableStore.Emission input,
            List<DurableStore.Emission> emissions) {
        try {
            if (!INPUT_SCHEMA.equals(input.schema())) {
                throw new IllegalArgumentException("Unsupported Session input schema");
            }
            Map<String, Object> acceptedInput = AgentObservationCodec.exactMap(JSON.readValue(input.payload().payload(),
                            Map.class), Set.of("schemaVersion", "messages", "initialMessageCount"), "Session input");
            requireVersion(acceptedInput);
            List<AgentMessage> messages =
                    new ArrayList<>(AgentObservationCodec.decodeMessages(acceptedInput.get("messages")));
            if (messages.size() > MAX_MESSAGES
                    || messages.stream().anyMatch(message -> message.role() != MessageRole.USER)) {
                throw new IllegalArgumentException("Session input contains non-USER messages");
            }
            long nextMessage =
                    AgentObservationCodec.longValue(acceptedInput.get("initialMessageCount"), "initialMessageCount");
            if (nextMessage < 1L + messages.size() || nextMessage > 1L + 2 * MAX_MESSAGES) {
                throw new IllegalArgumentException("Invalid initial transcript offset");
            }
            for (DurableStore.Emission emission : emissions) {
                if (!DurableAgentEmissionSource.SCHEMA.equals(emission.schema())) {
                    throw new IllegalArgumentException("Unsupported accepted Agent fact schema");
                }
                Map<String, Object> value = AgentObservationCodec.exactMap(JSON.readValue(emission.payload().payload(),
                                Map.class),
                        Set.of("schemaVersion", "runId", "sourceFrame", "fromMessage", "toMessage", "messages", "usage",
                                "phase", "outcome"), "accepted Agent fact");
                requireVersion(value);
                if (!runId.value().equals(AgentObservationCodec.text(value, "runId"))) {
                    throw new IllegalArgumentException("Accepted Agent fact belongs to another Run");
                }
                Object raw = value.get("messages");
                if (!(raw instanceof List<?> list)) {
                    throw new IllegalArgumentException("Accepted messages must be a List");
                }
                List<AgentMessage> delta = list.isEmpty() ? List.of() : AgentObservationCodec.decodeMessages(list);
                long from = AgentObservationCodec.longValue(value.get("fromMessage"), "fromMessage");
                long to = AgentObservationCodec.longValue(value.get("toMessage"), "toMessage");
                if (from != nextMessage || to != Math.addExact(from, delta.size())
                        || messages.size() + delta.size() > MAX_MESSAGES) {
                    throw new IllegalArgumentException("Accepted Agent message prefix is not contiguous");
                }
                messages.addAll(delta);
                nextMessage = to;
            }
            if (!AgentTranscript.inFlight(withSystem(messages)).pendingToolCallIds().isEmpty()) {
                int end = messages.size();
                while (end > 0 && messages.get(end - 1).role() == MessageRole.TOOL) {
                    end--;
                }
                // inFlight already proved the only possible open group is this assistant tail.
                messages = new ArrayList<>(messages.subList(0, end - 1));
            }
            AgentTranscript.persisted(withSystem(messages));
            return List.copyOf(messages);
        } catch (RuntimeException failure) {
            throw new DurableAgentProtocolException(Failure.PROTOCOL_CONFLICT, "Invalid typed Session history", failure);
        }
    }

    static List<AgentMessage> closedSuffix(List<AgentMessage> messages, int maximumMessages) {
        return AgentTranscript.closedHistorySuffix(messages, maximumMessages);
    }

    private static void requireVersion(Map<String, Object> value) {
        if (AgentObservationCodec.longValue(value.get("schemaVersion"), "schemaVersion") != 1) {
            throw new IllegalArgumentException("Unsupported Session fact version");
        }
    }

    private static List<AgentMessage> withSystem(List<AgentMessage> messages) {
        int suffix = 0;
        String id = "postgres_history_validation_0";
        Set<String> ids =
                messages
            .stream()
            .map(message -> message.id().value())
            .collect(Collectors.toSet());
        while (ids.contains(id)) {
            id = "postgres_history_validation_" + ++suffix;
        }
        List<AgentMessage> result = new ArrayList<>(messages.size() + 1);
        result.add(AgentMessage.system(MessageId.of(id), "Session history validation"));
        result.addAll(messages);
        return result;
    }

    private static DurableAgentProtocolException conflict(String message) {
        return new DurableAgentProtocolException(Failure.PROTOCOL_CONFLICT, message);
    }
}
