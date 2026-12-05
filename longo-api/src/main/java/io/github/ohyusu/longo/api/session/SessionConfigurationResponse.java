package io.github.ohyusu.longo.api.session;

import java.util.Objects;

/**
 * Current authorized configuration at one declared read cut.
 *
 * <p>This observation does not replace lookup of an original update command or
 * retroactively change the limits of already admitted Turns.</p>
 *
 * @param readCut authority prefix and disclosure view covering this observation
 * @param configuration configuration fact in that scope whose effective cut is covered
 */
public record SessionConfigurationResponse(ReadCut readCut, SessionConfiguration configuration) {
    /**
     * Checks that the supplied read cut covers the configuration's scope and effective revision.
     *
     * @param readCut authority prefix and disclosure view covering this observation
     * @param configuration configuration fact in that scope whose effective cut is covered
     */
    public SessionConfigurationResponse {
        Objects.requireNonNull(readCut, "readCut");
        Objects.requireNonNull(configuration, "configuration");
        if (!readCut.scope().equals(configuration.sessionRef().scope())
                || readCut.revision() < configuration.effectiveAfterCommandRevision())
            throw new IllegalArgumentException("Configuration observation does not belong to its original cut");
    }
    @Override public String toString() { return "SessionConfigurationResponse[redacted]"; }
}
