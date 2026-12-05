package io.github.ohyusu.longo.harness.step;

import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ModelRequestProjection;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.harness.context.ResolvedContextItem;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Payload-free evidence computed from the actual immutable Provider request.
 *
 * <p>Every message, Tool declaration, option and output schema participates in
 * the request fingerprint. Counts describe canonical evidence bytes and UTF-16
 * text units, never tokenizer estimates or provider wire bytes. The Harness can
 * enforce a canonical byte limit; token limits require provider-specific metering.
 * Digests allow correlation; they are not encryption or anonymization.
 * Identities must contain identifiers rather than credentials.</p>
 *
 * @param stepDigest exact executable-step identity
 * @param model selected model contribution
 * @param requestEvidence complete request fingerprint and canonical byte count
 * @param messages ordered actual Provider messages
 * @param omittedMessages original messages not retained byte-for-byte after projection
 * @param tools exact advertised Tool declarations and bound effect kinds
 * @param context materialized contextual facts and whether retained unchanged
 * @param optionCount number of top-level provider option keys
 * @param optionsEvidence fingerprint of options, without exposing keys or values
 * @param outputSchemaEvidence optional output-schema fingerprint
 * @param problems omitted optional contributions, without failure payloads
 */
public record ContextManifest(String stepDigest, ContributionIdentity model, Fingerprint requestEvidence,
        List<MessageEntry> messages, List<MessageEntry> omittedMessages, List<ToolEntry> tools,
        List<ContextEntry> context, int optionCount, Fingerprint optionsEvidence,
        Optional<Fingerprint> outputSchemaEvidence, List<ProblemEntry> problems) {
    /**
     * Defensively copies all collections in this diagnostic value.
     *
     * @param stepDigest exact executable-step identity
     * @param model selected model contribution
     * @param requestEvidence complete request fingerprint and canonical byte count
     * @param messages ordered actual Provider messages
     * @param omittedMessages original messages not retained byte-for-byte after projection
     * @param tools exact advertised Tool declarations and bound effect kinds
     * @param context materialized contextual facts and whether retained unchanged
     * @param optionCount number of top-level provider option keys
     * @param optionsEvidence fingerprint of options, without exposing keys or values
     * @param outputSchemaEvidence optional output-schema fingerprint
     * @param problems omitted optional contributions, without failure payloads
     */
    public ContextManifest {
        Objects.requireNonNull(stepDigest, "stepDigest");
        Objects.requireNonNull(model, "model");
        Objects.requireNonNull(requestEvidence, "requestEvidence");
        messages = List.copyOf(messages);
        omittedMessages = List.copyOf(omittedMessages);
        tools = List.copyOf(tools);
        context = List.copyOf(context);
        Objects.requireNonNull(optionsEvidence, "optionsEvidence");
        outputSchemaEvidence = Objects.requireNonNull(outputSchemaEvidence, "outputSchemaEvidence");
        problems = List.copyOf(problems);
        if (optionCount < 0) {
            throw new IllegalArgumentException("optionCount must be non-negative");
        }
    }

    static ContextManifest create(HarnessStepSnapshot snapshot, List<AgentMessage> original) {
        ModelRequest request = snapshot.providerRequest();
        Map<MessageId, AgentMessage> originals = new HashMap<>();
        original.forEach(message -> originals.put(message.id(), message));
        Map<MessageId, AgentMessage> visible = new HashMap<>();
        request
            .messages()
            .forEach(message -> visible.put(message.id(), message));
        Map<MessageId, ResolvedContextItem> contributed = new HashMap<>();
        List<ContextEntry> context = new ArrayList<>();
        int contextStart = original.size() - snapshot.contextItems().size();
        for (int index = 0; index < snapshot.contextItems().size(); index++) {
            ResolvedContextItem item = snapshot.contextItems().get(index);
            AgentMessage candidate = contextStart >= 0 ? original.get(contextStart + index) : null;
            // Origin comes from the assembly order and exact materialized value,
            // never from an arbitrary final message's claimed metadata alone.
            boolean matched = candidate != null && candidate.role() == MessageRole.CONTEXT
                    && candidate.content().equals(List.of(MessageContent.text(item.item().content())))
                    && item.contributor().id().equals(candidate.metadata().get("harness.provider.id"))
                    && item.contributor().revision().equals(candidate.metadata().get("harness.provider.revision"));
            if (matched) {
                contributed.put(candidate.id(), item);
            }
            context.add(
                    new ContextEntry(item.contributor(), item.item().id(), item.item().content().length(),
                            fingerprint(
                                    single(AgentMessage.context(MessageId.of("manifest-context"), item
                                                .item()
                                                .content(), item.item().metadata()))),
                            matched && candidate.equals(visible.get(candidate.id()))));
        }
        List<MessageEntry> messages = new ArrayList<>();
        for (int index = 0; index < request.messages().size(); index++) {
            AgentMessage message = request.messages().get(index);
            boolean unchanged = message.equals(originals.get(message.id()));
            messages.add(entry(index, message, unchanged, contributed.get(message.id())));
        }
        List<MessageEntry> omitted = new ArrayList<>();
        for (int index = 0; index < original.size(); index++) {
            AgentMessage message = original.get(index);
            if (!message.equals(visible.get(message.id()))) {
                omitted.add(entry(index, message, true, contributed.get(message.id())));
            }
        }
        List<ToolEntry> tools = new ArrayList<>();
        for (int index = 0; index < request.tools().size(); index++) {
            ModelTool tool = request.tools().get(index);
            var binding = snapshot.tools().get(index);
            tools.add(
                    new ToolEntry(tool.name(), binding.provider(), binding.tool().effectKind(),
                            fingerprint(new ModelRequest(anchor(), List.of(tool), Map.of()))));
        }
        return new ContextManifest(snapshot.digest(), snapshot.model().provider(), fingerprint(request), messages,
                omitted, tools, context, request.options().size(),
                fingerprint(new ModelRequest(anchor(), List.of(), request.options())),
                request
                    .outputSchema()
                    .map(schema -> fingerprint(new ModelRequest(anchor(), List.of(), Map.of(), Optional.of(schema)))),
                snapshot
                    .problems()
                    .stream()
                    .map(problem -> new ProblemEntry(problem.provider(), problem.code()))
                    .toList());
    }

    private static MessageEntry entry(int position, AgentMessage message, boolean unchanged,
            ResolvedContextItem context) {
        Origin origin = !unchanged
                ? Origin.PROJECTED
                : message.role() == MessageRole.SYSTEM
                ? Origin.INSTRUCTIONS
                : context != null ? Origin.CONTEXT_CONTRIBUTION : Origin.CONVERSATION;
        int textUnits = message
            .content()
            .stream()
            .filter(MessageContent.Text.class::isInstance)
            .map(MessageContent.Text.class::cast)
            .mapToInt(text -> text.value().length())
            .sum();
        return new MessageEntry(position, message.role(), origin, textUnits, message.content().size(),
                message.toolCalls().size(), fingerprint(single(message)),
                origin == Origin.CONTEXT_CONTRIBUTION ? Optional.of(context.contributor()) : Optional.empty(),
                origin == Origin.CONTEXT_CONTRIBUTION ? Optional.of(context.item().id()) : Optional.empty());
    }

    private static ModelRequest single(AgentMessage message) {
        return new ModelRequest(List.of(message), List.of(), Map.of());
    }

    private static List<AgentMessage> anchor() {
        return List.of(AgentMessage.user(MessageId.of("manifest-anchor"), ""));
    }

    private static Fingerprint fingerprint(ModelRequest request) {
        CountingDigest digest = new CountingDigest();
        ModelRequestProjection.update(digest, request);
        return new Fingerprint(HexFormat.of().formatHex(digest.digest()), digest.bytes);
    }

    /**
     * {@return stable diagnostic text containing identities, counts and digests only}
     */
    public String explain() {
        StringBuilder text = new StringBuilder("Frozen model input: step=")
            .append(stepDigest)
            .append(" request=")
            .append(requestEvidence.sha256())
            .append(" canonicalEvidenceBytes=")
            .append(requestEvidence.canonicalBytes())
            .append(" messages=")
            .append(messages.size())
            .append(" tools=")
            .append(tools.size())
            .append(" options=")
            .append(optionCount)
            .append(" outputSchema=")
            .append(outputSchemaEvidence.isPresent())
            .append(" omittedOrChangedMessages=")
            .append(omittedMessages.size())
            .append(" optionalProblems=")
            .append(problems.size());
        for (MessageEntry message : messages) {
            text
                .append('\n')
                .append("message[")
                .append(message.position())
                .append("] ")
                .append(message.role())
                .append(' ')
                .append(message.origin())
                .append(" textUtf16Units=")
                .append(message.textUtf16Units())
                .append(" digest=")
                .append(message.evidence().sha256());
            message
                .contributor()
                .ifPresent(source -> text
                    .append(" source=")
                    .append(source.id())
                    .append('@')
                    .append(source.revision()));
        }
        for (ToolEntry tool : tools) {
            text
                .append('\n')
                .append("tool ")
                .append(tool.name())
                .append(' ')
                .append(tool.effect())
                .append(" source=")
                .append(tool.provider().id())
                .append('@')
                .append(tool.provider().revision())
                .append(" digest=")
                .append(tool.evidence().sha256());
        }
        return text.toString();
    }

    /**
     * Source classification does not elevate the authority of any message.
     */
    public enum Origin {
        /**
         * Actual SYSTEM-authority instructions.
         */
        INSTRUCTIONS,
        /**
         * Retained original conversation, including user input and Tool history.
         */
        CONVERSATION,
        /**
         * Exact original material from a known ContextContributor.
         */
        CONTEXT_CONTRIBUTION,
        /**
         * Message created or changed by a ContextProjector; ancestry is not inferred.
         */
        PROJECTED
    }

    /**
     * Fingerprint of the complete shared canonical request projection.
     *
     * @param sha256 digest of the complete shared canonical request projection
     * @param canonicalBytes exact canonical projection bytes, not provider tokens or wire bytes
     */
    public record Fingerprint(String sha256, long canonicalBytes) {}

    /**
     * Payload-free evidence for one message at its observed position and known assembly origin.
     *
     * @param position zero-based position in the corresponding visible or original conversation
     * @param role actual Provider role
     * @param origin known assembly origin
     * @param textUtf16Units plain-text content size in UTF-16 units, excluding resource bytes
     * @param contentParts count of ordered text and resource parts
     * @param toolCalls count of Tool calls carried by this message
     * @param evidence full message fingerprint, including metadata, resources and Tool facts
     * @param contributor exact source for an unchanged contributed context message
     * @param contextItemId source-local identity for an unchanged contributed context message
     */
    public record MessageEntry(int position, MessageRole role, Origin origin, int textUtf16Units, int contentParts,
            int toolCalls, Fingerprint evidence, Optional<ContributionIdentity> contributor,
            Optional<String> contextItemId) {}

    /**
     * Evidence associating an advertised Tool declaration with its executable provider binding.
     *
     * @param name exact advertised Tool name
     * @param provider source of the executable Tool binding
     * @param effect declared effect of the exact executable Tool
     * @param evidence full declaration fingerprint, including description and both schemas
     */
    public record ToolEntry(String name, ContributionIdentity provider, EffectKind effect, Fingerprint evidence) {}

    /**
     * Evidence of a contributed context item and whether its exact source message was retained.
     *
     * @param contributor exact source identity
     * @param itemId source-local context identity
     * @param textUtf16Units materialized content size in UTF-16 units
     * @param evidence fingerprint of source content and metadata
     * @param retainedUnchanged whether the original source message is present exactly in the final request
     */
    public record ContextEntry(ContributionIdentity contributor, String itemId, int textUtf16Units, Fingerprint evidence,
            boolean retainedUnchanged) {}

    /**
     * Stable provider identity and diagnostic code for one omitted optional contribution.
     *
     * @param provider source identity for an omitted optional contribution
     * @param code stable diagnostic code; free-form failure text is excluded
     */
    public record ProblemEntry(ContributionIdentity provider, String code) {}

    private static final class CountingDigest extends MessageDigest {
        private final MessageDigest delegate;
        private long bytes;

        private CountingDigest() {
            super("SHA-256");
            try {
                delegate = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException("SHA-256 is unavailable", impossible);
            }
        }

        @Override
        protected void engineUpdate(byte input) {
            bytes++;
            delegate.update(input);
        }

        @Override
        protected void engineUpdate(byte[] input, int offset, int length) {
            bytes += length;
            delegate.update(input, offset, length);
        }

        @Override
        protected byte[] engineDigest() {
            return delegate.digest();
        }

        @Override
        protected void engineReset() {
            bytes = 0;
            delegate.reset();
        }
    }
}
