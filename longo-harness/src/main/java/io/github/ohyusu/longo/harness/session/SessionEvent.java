package io.github.ohyusu.longo.harness.session;

import java.time.Instant;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.TurnRef;
import java.util.Objects;
import java.util.Optional;

/**
 * Retained Session fact. A nonempty turnId identifies the Turn whose lifecycle
 * status is observed; an empty turnId denotes a Session-scoped fact. Application
 * knowledge appears only in the typed command projection. Events never contain command keys or input text.
 *
 * @param sequence positive event sequence within the Session
 * @param sessionId identity of the Session that recorded the event
 * @param turnId target Turn identity, empty for a Session-scoped fact
 * @param type event kind
 * @param status target Turn lifecycle status, or QUEUED for a Session-scoped fact
 * @param occurredAt event observation time
 * @param command original receipt and application projection when required by the event kind
 */
public record SessionEvent(long sequence, SessionId sessionId, String turnId, String type, TurnStatus status,
        Instant occurredAt, Optional<CommandSnapshot> command) {
    /**
     * Validates one lifecycle fact and any scoped command projection.
     *
     * @param sequence positive event sequence within the Session
     * @param sessionId identity of the Session that recorded the event
     * @param turnId target Turn identity, empty for a Session-scoped fact
     * @param type event kind
     * @param status target Turn lifecycle status, or QUEUED for a Session-scoped fact
     * @param occurredAt event observation time
     * @param command original receipt and application projection when required by the event kind
     */
    public SessionEvent {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(turnId, "turnId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(command, "command");
        if (sequence < 1) {
            throw new IllegalArgumentException("sequence must be positive");
        }
        boolean commandFact =
                type.equals("turn.accepted") || type.equals("command.accepted") || type.equals("command.disposition");
        if (commandFact != command.isPresent()) {
            throw new IllegalArgumentException("Missing or unexpected command fact");
        }
        if (command.isPresent()
                && (!command.get().receipt().targetSession().sessionId().equals(sessionId.value())
                || !command.get().receipt().targetTurn().map(TurnRef::turnId).orElse("").equals(turnId))) {
            throw new IllegalArgumentException("Command fact belongs to another scope");
        }
        if (command.isPresent()
                && ((type.equals("turn.accepted")) != (command.get().receipt().kind() == CommandReceipt.Kind.SUBMIT))) {
            throw new IllegalArgumentException("Command fact kind does not match its event type");
        }
    }
}
