package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.session.MemoryClaimVersion;
import io.github.ohyusu.longo.harness.step.MessageSourceLineage;
import io.github.ohyusu.longo.harness.step.SourceHistoryProjection;
import io.github.ohyusu.longo.harness.step.SourceMessageDigests;
import io.github.ohyusu.longo.harness.step.StepMaterializationException;
import java.util.*;
import java.util.function.Predicate;

/** Pure projection of independently verified original history under the caller's current locked authority. */
final class PostgresMemoryHistory {
    private PostgresMemoryHistory() {}

    /**
     * The caller verifies original proof identity and exact deployment/effect safety before supplying callbacks.
     * Neither a tool name nor the retained safeToOmit bit establishes READ safety here. Returned proof data
     * clears that process-local bit because its versioned codec does not retain it.
     */
    static SourceHistoryProjection.Result project(List<AgentMessage> conversation,
            List<MessageSourceLineage> verifiedLineage, Predicate<MemoryClaimVersion> current,
            Predicate<AgentMessage> safe) {
        Objects.requireNonNull(conversation); Objects.requireNonNull(verifiedLineage);
        Objects.requireNonNull(current); Objects.requireNonNull(safe);
        if (conversation.size() > 65536 || verifiedLineage.size() > 65536) throw failure("History bound");
        var messages = new LinkedHashMap<MessageId, AgentMessage>();
        for (var message : conversation)
            if (messages.putIfAbsent(message.id(), message) != null) throw failure("Duplicate message identity");
        var original = new LinkedHashMap<MessageId, MessageSourceLineage>();
        for (var fact : verifiedLineage) {
            if (original.putIfAbsent(fact.messageId(), fact) != null) throw failure("Duplicate lineage identity");
            var message = messages.get(fact.messageId());
            if (message == null || !SourceMessageDigests.messageDigest(message).equals(fact.messageDigest()))
                throw failure("Lineage does not identify the exact original message");
            if (independentInput(message) && !fact.claims().isEmpty())
                throw failure("Original USER or SYSTEM input cannot inherit Memory claims");
        }
        // Validate the entire proof membership before consulting any current policy callback.
        for (var message : conversation)
            if (!independentInput(message) && !original.containsKey(message.id()))
                throw failure("Derived history has no original proof");
        var validity = new HashMap<MemoryClaimVersion, Boolean>();
        var checked = new ArrayList<MessageSourceLineage>();
        for (var fact : verifiedLineage) {
            var message = messages.get(fact.messageId());
            boolean valid = true;
            for (var claim : fact.claims()) {
                boolean allowed = validity.computeIfAbsent(claim, current::test);
                valid &= allowed;
            }
            checked.add(new MessageSourceLineage(fact.messageId(), fact.messageDigest(), fact.materialRef(),
                    fact.claims(), valid, !independentInput(message) && safe.test(message)));
        }
        SourceHistoryProjection.Result projected = SourceHistoryProjection.project(conversation, checked);
        var retained = projected.history().stream().map(fact -> new MessageSourceLineage(fact.messageId(),
                fact.messageDigest(), fact.materialRef(), fact.claims(), fact.current(), false)).toList();
        return new SourceHistoryProjection.Result(projected.conversation(), retained, projected.omitted());
    }

    private static boolean independentInput(AgentMessage message) {
        return message.role() == MessageRole.USER || message.role() == MessageRole.SYSTEM;
    }
    private static StepMaterializationException failure(String message) {
        return new StepMaterializationException("memory.source-invalidated", message);
    }
}
