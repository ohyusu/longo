package io.github.ohyusu.longo.harness.session;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Complete bounded Turn and command projections through one atomic watermark.
 *
 * @param sessionId observed Session identity
 * @param revision Session authority revision
 * @param watermark inclusive event sequence covered by this observation
 * @param closed whether new command admission is closed
 * @param activeTurnId active Turn identity, when present
 * @param turns retained Turn projections
 * @param commands retained admission and application-knowledge projections
 */
public record SessionSnapshot(SessionId sessionId, long revision, long watermark, boolean closed,
        Optional<String> activeTurnId, List<TurnSnapshot> turns, List<CommandSnapshot> commands) {
    /**
     * Copies the Turn and command projections for one Session observation.
     *
     * @param sessionId observed Session identity
     * @param revision Session authority revision
     * @param watermark inclusive event sequence covered by this observation
     * @param closed whether new command admission is closed
     * @param activeTurnId active Turn identity, when present
     * @param turns retained Turn projections
     * @param commands retained admission and application-knowledge projections
     */
    public SessionSnapshot {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(activeTurnId, "activeTurnId");
        turns = List.copyOf(turns);
        commands = List.copyOf(commands);
    }
}
