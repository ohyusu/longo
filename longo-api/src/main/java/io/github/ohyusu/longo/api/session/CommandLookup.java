package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.*;

/**
 * Observation of the original command receipt or its absence at a fixed read cut. Structural validation grants no authority or execution guarantee.
 */
public final class CommandLookup {
    private final Status status;
    private final String scope;
    private final ReadCut readCut;
    private final ReceiptCoverage coverage;
    private final Optional<CommandView> commandView;

    private CommandLookup(Status status, String scope, ReadCut readCut, ReceiptCoverage coverage,
            Optional<CommandView> commandView) {
        this.status = Objects.requireNonNull(status, "status");
        this.scope = WireScalars.opaqueRef(scope, "scope");
        this.readCut = Objects.requireNonNull(readCut, "readCut");
        this.coverage = Objects.requireNonNull(coverage, "coverage");
        this.commandView = Objects.requireNonNull(commandView, "commandView");
        ObservationValues.scope(scope, readCut);
        ObservationValues.coverage(coverage, readCut);
        ObservationValues.require(commandView.isPresent() == (status == Status.FOUND));
        commandView.ifPresent(v -> ObservationValues.command(v, readCut));
    }

    /**
     * Creates a lookup observation with scope, read cut and receipt coverage checked for consistency.
     *
     * @param status whether the command was found at this read
     * @param scope authority scope containing the original lookup
     * @param readCut authority prefix at which the lookup was observed
     * @param coverage receipt retention coverage through the read-cut revision
     * @param commandView command observation, present exactly for FOUND
     * @return immutable lookup declaration
     */
    public static CommandLookup of(Status status, String scope, ReadCut readCut, ReceiptCoverage coverage,
            Optional<CommandView> commandView) {
        return new CommandLookup(status, scope, readCut, coverage, commandView);
    }

    /**
     * Returns the lookup outcome at the declared read cut.
     *
     * @return the lookup outcome at the declared read cut
     */
    public Status status() {
        return status;
    }

    /**
     * Returns the exact opaque authority scope.
     *
     * @return the exact opaque authority scope
     */
    public String scope() {
        return scope;
    }

    /**
     * Returns the authority prefix declared for this observation.
     *
     * @return the authority prefix declared for this observation
     */
    public ReadCut readCut() {
        return readCut;
    }

    /**
     * Returns the receipt retention coverage through the read-cut revision.
     *
     * @return the receipt retention coverage through the read-cut revision
     */
    public ReceiptCoverage coverage() {
        return coverage;
    }

    /**
     * Returns the command observation, present exactly when the lookup found a command.
     *
     * @return the command observation, present exactly when the lookup found a command
     */
    public Optional<CommandView> commandView() {
        return commandView;
    }

    @Override
    public boolean equals(Object other) {
        return this == other
                || other instanceof CommandLookup that && status.equals(that.status) && scope.equals(that.scope)
                && readCut.equals(that.readCut) && coverage.equals(that.coverage)
                && commandView.equals(that.commandView);
    }

    @Override
    public int hashCode() {
        return Objects.hash(status, scope, readCut, coverage, commandView);
    }

    @Override
    public String toString() {
        return "CommandLookup[redacted]";
    }

    /**
     * Creates a found-command observation at one declared read cut.
     *
     * @param scope original lookup authority scope
     * @param cut prefix containing the receipt and any control observation
     * @param coverage receipt retention coverage through that prefix
     * @param view found command's original receipt and optional control observation
     * @return lookup declaring FOUND
     */
    public static CommandLookup found(String scope, ReadCut cut, ReceiptCoverage coverage, CommandView view) {
        return of(Status.FOUND, scope, cut, coverage, Optional.of(view));
    }

    /**
     * Declares absence at the supplied read cut without proving permanent absence or safe redispatch.
     *
     * @param scope original lookup authority scope
     * @param cut prefix at which no command was found
     * @param coverage receipt retention coverage through that prefix
     * @return lookup declaring ABSENT_AT_READ
     */
    public static CommandLookup absent(String scope, ReadCut cut, ReceiptCoverage coverage) {
        return of(Status.ABSENT_AT_READ, scope, cut, coverage, Optional.empty());
    }

    /**
     * Whether the original command was found in the observed authority prefix.
     */
    public enum Status {
        /**
         * The lookup includes the command's receipt and observation.
         */
        FOUND,
        /**
         * No command was found at this read; later acceptance or earlier uncovered history is not ruled out.
         */
        ABSENT_AT_READ
    }
}
