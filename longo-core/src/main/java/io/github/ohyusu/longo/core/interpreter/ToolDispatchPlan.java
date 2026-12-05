package io.github.ohyusu.longo.core.interpreter;

import java.util.Objects;

/**
 * Bounded causal description of which calls in one admitted Tool intent may
 * dispatch and which adjacent calls belong to the same concurrent group.
 *
 * <p>Each character is indexed by Provider call order. A {@code 1} in
 * {@code dispatchableCalls} means the handler may be dispatched after the
 * intent commit. A {@code 1} in {@code parallelLinks} means that call belongs
 * to the same concurrent group as its predecessor. The compact representation
 * is bounded by {@code AgentMessage}'s existing 4,096-call limit and is safe to
 * persist as Session entry metadata without copying Tool names or arguments.</p>
 *
 * @param dispatchableCalls one {@code 0}/{@code 1} per Provider Tool call
 * @param parallelLinks one {@code 0}/{@code 1} per Provider Tool call
 */
public record ToolDispatchPlan(String dispatchableCalls, String parallelLinks) {
    private static final int MAX_CALLS = 4_096;

    /**
     * Validates one exact plan.
     *
     * @param dispatchableCalls one {@code 0}/{@code 1} per call, indicating whether it may dispatch
     * @param parallelLinks one {@code 0}/{@code 1} per call, linking it to its predecessor
     */
    public ToolDispatchPlan {
        dispatchableCalls = bits(dispatchableCalls, "dispatchableCalls");
        parallelLinks = bits(parallelLinks, "parallelLinks");
        if (dispatchableCalls.length() != parallelLinks.length()) {
            throw new IllegalArgumentException("Tool dispatch plan bitmaps must have equal length");
        }
        if (dispatchableCalls.length() > MAX_CALLS) {
            throw new IllegalArgumentException("Tool dispatch plan must contain at most 4096 calls");
        }
        if (!parallelLinks.isEmpty() && parallelLinks.charAt(0) != '0') {
            throw new IllegalArgumentException("The first Tool call cannot link to a predecessor");
        }
        for (int index = 1; index < parallelLinks.length(); index++) {
            if (parallelLinks.charAt(index) == '1'
                    && (dispatchableCalls.charAt(index - 1) != '1' || dispatchableCalls.charAt(index) != '1')) {
                throw new IllegalArgumentException("Parallel links require two dispatchable Tool calls");
            }
        }
    }

    /**
     * Creates a bounded plan that permits no Tool dispatch.
     *
     * @param callCount Provider Tool-call count
     * @return a plan proving that no call may dispatch
     */
    public static ToolDispatchPlan none(int callCount) {
        if (callCount < 0 || callCount > MAX_CALLS) {
            throw new IllegalArgumentException("Tool dispatch plan call count must be in [0, 4096]");
        }
        return new ToolDispatchPlan("0".repeat(callCount), "0".repeat(callCount));
    }

    /**
     * {@return number of calls described by this plan}
     */
    public int size() {
        return dispatchableCalls.length();
    }

    /**
     * Checks the dispatch bit for one exact Provider call position.
     *
     * @param index Provider call index
     * @return whether that call may dispatch
     */
    public boolean mayDispatch(int index) {
        requireIndex(index);
        return dispatchableCalls.charAt(index) == '1';
    }

    /**
     * Returns the exclusive end of the concurrent group containing
     * {@code start}. A serial call therefore returns {@code start + 1}.
     *
     * @param start Provider call index
     * @return exclusive group end
     */
    public int groupEnd(int start) {
        requireIndex(start);
        int end = start + 1;
        while (end < size() && parallelLinks.charAt(end) == '1') {
            end++;
        }
        return end;
    }

    private void requireIndex(int index) {
        if (index < 0 || index >= size()) {
            throw new IndexOutOfBoundsException("Tool dispatch plan index is out of bounds: " + index);
        }
    }

    private static String bits(String value, String name) {
        Objects.requireNonNull(value, name);
        for (int index = 0; index < value.length(); index++) {
            char bit = value.charAt(index);
            if (bit != '0' && bit != '1') {
                throw new IllegalArgumentException(name + " must contain only 0 and 1");
            }
        }
        return value;
    }
}
