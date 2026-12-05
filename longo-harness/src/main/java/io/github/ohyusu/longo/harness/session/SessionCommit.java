package io.github.ohyusu.longo.harness.session;

import java.util.Objects;

/**
 * Bounded proof of one atomic append without returning journal history.
 *
 * @param head committed session head
 * @param previousVersion version compared by the append transaction
 * @param appendedEntryCount number of entries atomically appended
 */
public record SessionCommit(SessionHead head, long previousVersion, int appendedEntryCount) {
    /**
     * Validates one contiguous journal commit.
     *
     * @param head committed session head
     * @param previousVersion version compared by the append transaction
     * @param appendedEntryCount number of entries atomically appended
     */
    public SessionCommit {
        head = Objects.requireNonNull(head, "head");
        if (previousVersion < 0) {
            throw new IllegalArgumentException("previousVersion must be non-negative");
        }
        if (appendedEntryCount < 0) {
            throw new IllegalArgumentException("appendedEntryCount must be non-negative");
        }
        long expectedVersion;
        try {
            expectedVersion = Math.addExact(previousVersion, appendedEntryCount);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("session version overflowed", overflow);
        }
        if (head.version() != expectedVersion) {
            throw new IllegalArgumentException("commit head does not match the appended entry count");
        }
    }
}
