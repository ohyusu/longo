package io.github.ohyusu.longo.harness.context;

import io.github.ohyusu.longo.api.content.MessageContent;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.core.causal.AgentTranscript;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.SourceMessageDigests;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure summary shape and exact-prefix projection shared by first-party owners.
 *
 * <p>This value grants no authority. The owner must independently retain the original operation,
 * account for its response, check source permission and generations, and select it with the original
 * context revision CAS before using the projection. Matching a transcript does not perform those
 * checks. No model call, history mutation or background scheduling occurs here.</p>
 *
 * @hidden
 */
public final class ContextSummaryCandidate {
    private static final int MAX_SUMMARY_CHARACTERS = 65_536;
    private final List<AgentMessage> sourcePrefix;
    private final List<String> sourceMessageDigests;
    private final String summary;

    private ContextSummaryCandidate(List<AgentMessage> sourcePrefix, String summary) {
        this.sourcePrefix = sourcePrefix;
        this.sourceMessageDigests = sourcePrefix.stream().map(SourceMessageDigests::messageDigest).toList();
        this.summary = summary;
    }

    /**
     * Captures one complete immutable source prefix and a text-only completed response.
     * The caller must record the response and usage before calling this shape validator.
     *
     * @param sourcePrefix exact source prefix, including the original leading SYSTEM message
     * @param response original observed response; it is never executed or charged here
     * @param maxSummaryCharacters maximum accepted UTF-16 text units, between 1 and 65536
     * @return immutable candidate without permission or selection authority
     */
    public static ContextSummaryCandidate fromResponse(List<AgentMessage> sourcePrefix, ModelResponse response,
            int maxSummaryCharacters) {
        List<AgentMessage> source = transcript(sourcePrefix);
        if (source.size() < 2) {
            throw new IllegalArgumentException("Summary source must include a non-SYSTEM message");
        }
        if (maxSummaryCharacters < 1 || maxSummaryCharacters > MAX_SUMMARY_CHARACTERS) {
            throw new IllegalArgumentException("Summary character limit must be between 1 and 65536");
        }
        ModelResponse observed = Objects.requireNonNull(response, "response");
        if (observed.status() != ModelResponseStatus.COMPLETE
                || observed.message().role() != MessageRole.ASSISTANT
                || !observed.message().toolCalls().isEmpty()) {
            throw new IllegalArgumentException("Summary requires a complete assistant response without Tool calls");
        }
        if (observed.message().content().stream().allMatch(MessageContent.Text.class::isInstance)
                && observed.message().content().stream()
                    .map(MessageContent.Text.class::cast)
                    .mapToLong(part -> part.value().length()).sum() > maxSummaryCharacters) {
            throw new IllegalArgumentException("Summary is empty or exceeds its character limit");
        }
        String text;
        try {
            text = observed.message().requireTextOnly();
        } catch (IllegalStateException nonText) {
            throw new IllegalArgumentException("Summary requires text-only content", nonText);
        }
        if (text.isBlank() || text.length() > maxSummaryCharacters) {
            throw new IllegalArgumentException("Summary is empty or exceeds its character limit");
        }
        return new ContextSummaryCandidate(source, text);
    }

    /** {@return exact immutable source messages; never a current-source authorization claim} */
    public List<AgentMessage> sourcePrefix() {
        return sourcePrefix;
    }

    /** {@return original per-message canonical digests, using the shared source identity projection} */
    public List<String> sourceMessageDigests() {
        return sourceMessageDigests;
    }

    /** {@return exact response text, without trimming, markers or elevated instructions} */
    public String summary() {
        return summary;
    }

    /**
     * Tests exact Session message equality and unchanged SYSTEM instructions/metadata. A new Run
     * assigns a fresh SYSTEM message identity; that identity is not a Session history identity.
     * Appended suffixes do not invalidate the prefix.
     * Invalid or incomplete transcripts are rejected by the shared transcript validator.
     *
     * @param current complete current conversation
     * @return whether the original prefix is still present without any change
     */
    public boolean matchesPrefix(List<AgentMessage> current) {
        return matches(transcript(current));
    }

    /**
     * Purely projects a separately authorized and selected candidate. Keeps the original SYSTEM
     * message and every suffix message unchanged, in order, around one low-authority CONTEXT value.
     *
     * @param current complete current conversation
     * @param summaryMessageId fresh identity assigned by the original operation owner
     * @param metadata owner-supplied receipt correlation, without implicit authority
     * @return immutable projection; the supplied conversation and canonical history are unchanged
     */
    public List<AgentMessage> project(List<AgentMessage> current, MessageId summaryMessageId,
            Map<String, String> metadata) {
        List<AgentMessage> original = transcript(current);
        if (!matches(original)) {
            throw new IllegalArgumentException("Summary source prefix no longer matches");
        }
        Objects.requireNonNull(summaryMessageId, "summaryMessageId");
        if (original.stream().anyMatch(message -> message.id().equals(summaryMessageId))) {
            throw new IllegalArgumentException("Summary message identity collides with original history");
        }
        List<AgentMessage> projected = new ArrayList<>(original.size() - sourcePrefix.size() + 2);
        projected.add(original.get(0));
        projected.add(AgentMessage.context(summaryMessageId, summary, metadata));
        projected.addAll(original.subList(sourcePrefix.size(), original.size()));
        AgentTranscript.effectiveModelContext(projected);
        return List.copyOf(projected);
    }

    private boolean matches(List<AgentMessage> current) {
        if (current.size() < sourcePrefix.size()) return false;
        AgentMessage originalSystem = sourcePrefix.get(0);
        AgentMessage currentSystem = current.get(0);
        AgentMessage sameSystemIdentity = AgentMessage.builder(originalSystem.id(), MessageRole.SYSTEM)
                .content(currentSystem.content()).metadata(currentSystem.metadata()).build();
        return originalSystem.equals(sameSystemIdentity)
                && sourcePrefix.subList(1, sourcePrefix.size()).equals(current.subList(1, sourcePrefix.size()));
    }

    private static List<AgentMessage> transcript(List<AgentMessage> messages) {
        Objects.requireNonNull(messages, "messages");
        if (messages.size() > HarnessStepContext.ABSOLUTE_MAX_CONVERSATION_MESSAGES) {
            throw new IllegalArgumentException("Summary conversation exceeds the Step message limit");
        }
        List<AgentMessage> exact = List.copyOf(messages);
        if (exact.size() > HarnessStepContext.ABSOLUTE_MAX_CONVERSATION_MESSAGES) {
            throw new IllegalArgumentException("Summary conversation exceeds the Step message limit");
        }
        AgentTranscript.effectiveModelContext(exact);
        return exact;
    }

    @Override
    public String toString() {
        return "ContextSummaryCandidate[sourceMessages=" + sourcePrefix.size() + ", summaryCharacters="
                + summary.length() + ']';
    }
}
