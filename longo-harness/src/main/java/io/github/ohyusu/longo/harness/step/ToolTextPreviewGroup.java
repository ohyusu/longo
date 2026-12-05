package io.github.ohyusu.longo.harness.step;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.session.OutputRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import java.util.List;
import java.util.Objects;

/** Original owner-verified, completely settled READ group. A declaration alone grants no authority. @hidden */
public record ToolTextPreviewGroup(TurnRef turn, String runId, MessageId proposalId, String proposalDigest,
        List<ResultSource> results) {
    /**
     * Copies the original owner-supplied identities and bounded result membership.
     * This declaration alone does not establish READ classification, settlement, or permission.
     *
     * @param turn original Turn containing the group
     * @param runId original execution identity supplied by its owner
     * @param proposalId original Tool-proposal message identity
     * @param proposalDigest digest declared for that exact proposal
     * @param results nonempty original result membership within the absolute conversation bound
     * @throws IllegalArgumentException if the result group is empty or exceeds the bound
     */
    public ToolTextPreviewGroup {
        Objects.requireNonNull(turn); Objects.requireNonNull(runId); Objects.requireNonNull(proposalId);
        Objects.requireNonNull(proposalDigest); results=List.copyOf(results);
        if(results.isEmpty() || results.size()>HarnessStepContext.ABSOLUTE_MAX_CONVERSATION_MESSAGES)
            throw new IllegalArgumentException("Preview group must be bounded and nonempty");
    }
    /** Exact original result and public output material identity. @hidden */
    public record ResultSource(MessageId messageId, String messageDigest, ToolCallId callId, OutputRef output) {
        /**
         * Retains the exact original result, Tool-call, and public output references.
         * The original owner remains responsible for proving their association.
         *
         * @param messageId original result-message identity
         * @param messageDigest digest declared for that exact result message
         * @param callId original Tool-call identity
         * @param output original public output material reference
         */
        public ResultSource { Objects.requireNonNull(messageId); Objects.requireNonNull(messageDigest);
            Objects.requireNonNull(callId); Objects.requireNonNull(output); }
    }
}
