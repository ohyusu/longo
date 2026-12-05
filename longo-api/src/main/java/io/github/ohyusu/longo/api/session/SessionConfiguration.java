package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.SessionConfigurationCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;
import java.util.Optional;

/**
 * One immutable configuration fact. It preserves full original invocation limits;
 * only the four fields accepted by UpdateSessionRequest may differ from the ceiling.
 * Construction does not establish acceptance or grant execution authority.
 */
public final class SessionConfiguration {
    /**
     * Schema identity used by the canonical Session configuration material.
     */
    public static final String SCHEMA = "compileflow-agent.session-configuration/v1";
    private final SessionRef sessionRef;
    private final long revision;
    private final Optional<CommandRef> commandRef;
    private final Optional<String> previousRef;
    private final long effectiveAfterCommandRevision;
    private final RunLimits runLimits;
    private final RunLimits ceiling;
    private final CanonicalMaterial material;

    private SessionConfiguration(SessionRef sessionRef, long revision, Optional<CommandRef> commandRef,
            Optional<String> previousRef, long effectiveAfterCommandRevision, RunLimits runLimits, RunLimits ceiling) {
        this.sessionRef = Objects.requireNonNull(sessionRef, "sessionRef");
        this.revision = WireScalars.wideUInt(revision, "revision");
        this.commandRef = Objects.requireNonNull(commandRef, "commandRef");
        this.previousRef = Objects.requireNonNull(previousRef, "previousRef").map(v -> WireScalars.digest(v, "previousRef"));
        this.effectiveAfterCommandRevision = WireScalars.wideUInt(effectiveAfterCommandRevision, "effectiveAfterCommandRevision");
        this.runLimits = Objects.requireNonNull(runLimits, "runLimits");
        this.ceiling = Objects.requireNonNull(ceiling, "ceiling");
        if (revision == 0) {
            if (commandRef.isPresent() || previousRef.isPresent() || effectiveAfterCommandRevision != 0)
                throw new IllegalArgumentException("Initial configuration has no update command");
        } else if (commandRef.isEmpty() || previousRef.isEmpty() || effectiveAfterCommandRevision == 0
                || !commandRef.orElseThrow().scope().equals(sessionRef.scope())) {
            throw new IllegalArgumentException("Updated configuration requires its original command and cut");
        }
        if (runLimits.maxProviderTurns() > ceiling.maxProviderTurns() || runLimits.maxToolCalls() > ceiling.maxToolCalls()
                || runLimits.maxOutputCharacters() > ceiling.maxOutputCharacters() || runLimits.maxInputMessages() > ceiling.maxInputMessages()
                || !SessionConfigurationCodec.fixedLimits(runLimits).equals(SessionConfigurationCodec.fixedLimits(ceiling)))
            throw new IllegalArgumentException("Configuration changes an unsupported field or original ceiling");
        if (revision == 0 && !SessionConfigurationCodec.limits(runLimits).equals(SessionConfigurationCodec.limits(ceiling)))
            throw new IllegalArgumentException("Initial limits must equal their original ceiling");
        this.material = SessionConfigurationCodec.encode(this);
    }

    /**
     * Creates revision zero with the original limits also serving as its immutable ceiling.
     *
     * @param session complete Session identity
     * @param original limits fixed by Session creation
     * @return initial configuration without an update command or predecessor
     */
    public static SessionConfiguration initial(SessionRef session, RunLimits original) {
        return of(session, 0, Optional.empty(), Optional.empty(), 0, original, original);
    }
    /**
     * Reconstructs an immutable configuration fact and its canonical material.
     *
     * <p>Updated revisions require the original command, predecessor digest and an
     * advancing authority cut. Only the four supported mutable limits may differ
     * from the original ceiling. Structural validation does not admit the update.</p>
     *
     * @param session complete Session identity
     * @param revision nonnegative configuration revision
     * @param command original update command, empty only at revision zero
     * @param previous preceding configuration digest, empty only at revision zero
     * @param effectiveAfterCommandRevision authority command revision after which these defaults apply
     * @param limits effective invocation limits for subsequent admissions
     * @param ceiling immutable limits fixed at Session creation
     * @return validated configuration declaration
     */
    public static SessionConfiguration of(SessionRef session, long revision, Optional<CommandRef> command,
            Optional<String> previous, long effectiveAfterCommandRevision, RunLimits limits, RunLimits ceiling) {
        return new SessionConfiguration(session, revision, command, previous, effectiveAfterCommandRevision, limits, ceiling);
    }
    /**
     * Derives the next configuration using the expected revision and advancing admission cut.
     *
     * <p>This pure transformation preserves the original ceiling and predecessor
     * identity; it does not persist or authorize a command.</p>
     *
     * @param request conditional change whose expected revision must match this fact
     * @param originalCommand original admitted update command in the same authority scope
     * @param admittedRevision command revision strictly after the current effective cut
     * @return next immutable configuration fact
     */
    public SessionConfiguration updated(UpdateSessionRequest request, CommandRef originalCommand, long admittedRevision) {
        if (request.expectedRevision() != revision) throw new IllegalArgumentException("Configuration revision conflict");
        if (admittedRevision <= effectiveAfterCommandRevision) throw new IllegalArgumentException("Configuration cut did not advance");
        return of(sessionRef, Math.addExact(revision, 1), Optional.of(originalCommand), Optional.of(digest()),
                admittedRevision, request.apply(runLimits, ceiling), ceiling);
    }
    /**
     * Returns the Session whose defaults this configuration describes.
     *
     * @return complete Session identity
     */
    public SessionRef sessionRef() { return sessionRef; }
    /**
     * Returns the configuration revision, with zero reserved for creation.
     *
     * @return nonnegative configuration revision
     */
    public long revision() { return revision; }
    /**
     * Returns the original command responsible for this update.
     *
     * @return update-command identity, or empty for the initial configuration
     */
    public Optional<CommandRef> commandRef() { return commandRef; }
    /**
     * Returns the digest of the preceding configuration fact.
     *
     * @return predecessor digest, or empty at revision zero
     */
    public Optional<String> previousRef() { return previousRef; }
    /**
     * Returns the command prefix after which these defaults govern later admissions.
     *
     * @return effective authority revision, or zero for creation
     */
    public long effectiveAfterCommandRevision() { return effectiveAfterCommandRevision; }
    /**
     * Returns the effective limits captured for subsequently admitted Turns.
     *
     * @return immutable invocation limits
     */
    public RunLimits runLimits() { return runLimits; }
    /**
     * Returns the immutable creation limits that bound every supported update.
     *
     * @return original limit ceiling
     */
    public RunLimits ceiling() { return ceiling; }
    /**
     * Returns the digest of this configuration's canonical material.
     *
     * @return content-addressed configuration identity
     */
    public String digest() { return material.digest(); }
    /**
     * Returns the canonical material bytes for this exact configuration fact.
     *
     * @return encoded configuration material
     */
    public byte[] bytes() { return material.bytes(); }
    @Override public boolean equals(Object other) { return this == other || other instanceof SessionConfiguration that && digest().equals(that.digest()); }
    @Override public int hashCode() { return digest().hashCode(); }
    @Override public String toString() { return "SessionConfiguration[redacted]"; }
}
