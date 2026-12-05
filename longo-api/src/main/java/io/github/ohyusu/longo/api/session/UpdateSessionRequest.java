package io.github.ohyusu.longo.api.session;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.wire.WireScalars;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Exact conditional changes to limits for subsequently admitted Turns.
 *
 * <p>Absence preserves a field; reset restores its original creation value.
 * Already admitted Turns, including queued Turns, keep their original limits.
 * The request itself neither checks current authority nor admits the change.</p>
 *
 * @param expectedRevision nonnegative configuration revision on which the change is conditional
 * @param maxProviderTurns explicit provider-turn limit, or absent to preserve unless reset
 * @param maxToolCalls explicit tool-call limit, or absent to preserve unless reset
 * @param maxOutputCharacters explicit output-character limit, or absent to preserve unless reset
 * @param maxInputMessages explicit input-message limit, or absent to preserve unless reset
 * @param resetFields fields to restore to their original creation values, disjoint from explicitly set fields
 */
public record UpdateSessionRequest(long expectedRevision, OptionalLong maxProviderTurns,
        OptionalLong maxToolCalls, OptionalLong maxOutputCharacters, OptionalLong maxInputMessages,
        Set<Field> resetFields) {
    /** Closed update/reset vocabulary; it does not authorize the caller. */
    public enum Field {
        /** Number of provider turns allowed for a later admitted Turn. */ MAX_PROVIDER_TURNS("maxProviderTurns"), /** Number of tool calls allowed for a later admitted Turn. */ MAX_TOOL_CALLS("maxToolCalls"),
        /** Output-character budget for a later admitted Turn. */ MAX_OUTPUT_CHARACTERS("maxOutputCharacters"), /** Input-message budget for a later admitted Turn. */ MAX_INPUT_MESSAGES("maxInputMessages");

        private final String wireName;
        Field(String wireName) { this.wireName = wireName; }
        /**
         * Returns the exact wire field name used for this supported update target.
         *
         * @return closed canonical field name
         */
        public String wireName() { return wireName; }
        /**
         * Resolves an exact supported wire field name without accepting aliases.
         *
         * @param value wire field name to resolve
         * @return matching supported field
         * @throws IllegalArgumentException if the name is outside the closed update vocabulary
         */
        public static Field fromWireName(String value) {
            for (Field field : values()) if (field.wireName.equals(value)) return field;
            throw new IllegalArgumentException("Unsupported Session configuration field");
        }
    }

    /**
     * Copies reset targets and validates supported ranges and nonempty, nonconflicting intent.
     *
     * <p>The original ceiling is checked when this intent is applied to configuration.</p>
     *
     * @param expectedRevision nonnegative configuration revision on which the change is conditional
     * @param maxProviderTurns explicit provider-turn limit, or absent to preserve unless reset
     * @param maxToolCalls explicit tool-call limit, or absent to preserve unless reset
     * @param maxOutputCharacters explicit output-character limit, or absent to preserve unless reset
     * @param maxInputMessages explicit input-message limit, or absent to preserve unless reset
     * @param resetFields fields to restore to their original creation values, disjoint from explicitly set fields
     */
    public UpdateSessionRequest {
        WireScalars.wideUInt(expectedRevision, "expectedRevision");
        maxProviderTurns = checked(maxProviderTurns, 1, 4096);
        maxToolCalls = checked(maxToolCalls, 0, 65536);
        maxOutputCharacters = checked(maxOutputCharacters, 1, 67108864);
        maxInputMessages = checked(maxInputMessages, 1, 65536);
        resetFields = Set.copyOf(Objects.requireNonNull(resetFields, "resetFields"));
        if (maxProviderTurns.isEmpty() && maxToolCalls.isEmpty() && maxOutputCharacters.isEmpty()
                && maxInputMessages.isEmpty() && resetFields.isEmpty())
            throw new IllegalArgumentException("Session update must specify a change");
        if ((maxProviderTurns.isPresent() && resetFields.contains(Field.MAX_PROVIDER_TURNS))
                || (maxToolCalls.isPresent() && resetFields.contains(Field.MAX_TOOL_CALLS))
                || (maxOutputCharacters.isPresent() && resetFields.contains(Field.MAX_OUTPUT_CHARACTERS))
                || (maxInputMessages.isPresent() && resetFields.contains(Field.MAX_INPUT_MESSAGES)))
            throw new IllegalArgumentException("A Session field cannot be set and reset together");
    }

    /**
     * Resolves only the four supported fields against current values and the original ceiling.
     *
     * <p>Absent fields preserve current values, resets use creation values, and every
     * resolved limit must stay within the original ceiling. Other RunLimits fields
     * are retained. This pure calculation does not persist or admit an update.</p>
     *
     * @param current exact immutable limits of the configuration being updated
     * @param originalCeiling immutable limits fixed at Session creation
     * @return new limits with the conditional field changes applied
     */
    public RunLimits apply(RunLimits current, RunLimits originalCeiling) {
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(originalCeiling, "originalCeiling");
        long provider = value(Field.MAX_PROVIDER_TURNS, maxProviderTurns, current.maxProviderTurns(), originalCeiling.maxProviderTurns());
        long tools = value(Field.MAX_TOOL_CALLS, maxToolCalls, current.maxToolCalls(), originalCeiling.maxToolCalls());
        long output = value(Field.MAX_OUTPUT_CHARACTERS, maxOutputCharacters, current.maxOutputCharacters(), originalCeiling.maxOutputCharacters());
        long messages = value(Field.MAX_INPUT_MESSAGES, maxInputMessages, current.maxInputMessages(), originalCeiling.maxInputMessages());
        return current.toBuilder().maxProviderTurns(Math.toIntExact(provider)).maxToolCalls(Math.toIntExact(tools))
                .maxOutputCharacters(output).maxInputMessages(Math.toIntExact(messages)).build();
    }

    private long value(Field field, OptionalLong supplied, long current, long ceiling) {
        long value = resetFields.contains(field) ? ceiling : supplied.orElse(current);
        if (value > ceiling) throw new IllegalArgumentException("Session update exceeds its original ceiling");
        return value;
    }

    private static OptionalLong checked(OptionalLong value, long minimum, long maximum) {
        Objects.requireNonNull(value, "field").ifPresent(n -> {
            if (n < minimum || n > maximum) throw new IllegalArgumentException("Session limit is out of range");
        });
        return value;
    }

    @Override public String toString() { return "UpdateSessionRequest[redacted]"; }
}
