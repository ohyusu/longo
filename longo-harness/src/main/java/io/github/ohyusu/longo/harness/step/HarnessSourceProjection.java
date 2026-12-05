package io.github.ohyusu.longo.harness.step;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.MessageRole;
import java.util.HashMap;
import io.github.ohyusu.longo.api.message.AgentMessage;
import java.util.List;
import java.util.Objects;

/** Shared first-party source projection; it validates shape and never grants source authority. @hidden */
public final class HarnessSourceProjection {
    private HarnessSourceProjection() {}

    /**
     * Preserves the original invocation and applies only verified omission or exact owner projections.
     * Original identities, limits, accounting, deadline, and cancellation-token identity must match.
     *
     * @param original original Harness invocation and canonical conversation
     * @param prepared owner-prepared context, typed source evidence, and optional exact projection
     * @return the invocation with only its permitted source projection applied
     * @throws IllegalArgumentException if invocation fields, retained lineage, omissions, or projection bindings disagree
     */
    public static HarnessStepContext project(HarnessStepContext original, PreparedSourceContext prepared) {
        Objects.requireNonNull(original, "original");
        Objects.requireNonNull(prepared, "prepared");
        requireSameInvocation(original, prepared.context());
        requirePureProjection(original, prepared);
        return projectOwned(original, prepared);
    }

    private static HarnessStepContext projectOwned(HarnessStepContext original, PreparedSourceContext prepared) {
        List<AgentMessage> projected = prepared.context().conversation();
        if (prepared.ownedProjection().isPresent()) {
            projected = prepared.ownedProjection().orElseThrow().project(projected, prepared.evidence());
        } else if (prepared.ownedRetrieval().isPresent()) {
            projected = prepared.ownedRetrieval().orElseThrow().project(projected, prepared.evidence());
        } else {
            return prepared.context();
        }
        // The kernel retains the exact original invocation authority for owned projections.
        HarnessStepContext.Builder builder = HarnessStepContext
                .builder(original.agentId(), original.runId(), original.turnId(), original.deadline())
                .providerTurnNumber(original.providerTurnNumber()).conversation(projected)
                .priorUserMessageIds(original.priorUserMessageIds())
                .cumulativeUsage(original.cumulativeUsage()).requestMetadata(original.requestMetadata())
                .runLimits(original.runLimits()).cancellationToken(original.cancellationToken());
        original.sessionId().ifPresent(builder::sessionId);
        return builder.build();
    }

    private static void requirePureProjection(HarnessStepContext original, PreparedSourceContext prepared) {
        var visible = prepared.context().conversation();
        var omitted = new HashMap<MessageId,OmittedSourceMessage>();
        for (var fact : prepared.evidence().omitted()) if (omitted.putIfAbsent(fact.messageId(),fact)!=null)
            throw new IllegalArgumentException("Duplicate source omission");
        int index=0;
        for (var message : original.conversation()) {
            if (index<visible.size() && message.equals(visible.get(index))) {index++;continue;}
            var proof=omitted.remove(message.id());
            if (message.role()==MessageRole.USER
                    || message.role()==MessageRole.SYSTEM
                    || proof==null || !proof.messageDigest().equals(SourceMessageDigests.messageDigest(message)))
                throw new IllegalArgumentException("Source preparation may only omit verified derived history");
        }
        if (index!=visible.size() || !omitted.isEmpty()) throw new IllegalArgumentException("Source preparation rewrote history");
        var byId=new HashMap<MessageId,AgentMessage>();
        for(var message:visible) if(byId.putIfAbsent(message.id(),message)!=null)throw new IllegalArgumentException("Duplicate visible message");
        for(var fact:prepared.evidence().history()) {
            var message=byId.get(fact.messageId());
            if(message==null || !fact.messageDigest().equals(SourceMessageDigests.messageDigest(message)))
                throw new IllegalArgumentException("Source lineage does not match retained history");
        }
    }

    private static void requireSameInvocation(HarnessStepContext a, HarnessStepContext b) {
        if (!a.agentId().equals(b.agentId()) || !a.sessionId().equals(b.sessionId()) || !a.runId().equals(b.runId())
                || !a.turnId().equals(b.turnId()) || a.providerTurnNumber()!=b.providerTurnNumber()
                || !a.deadline().equals(b.deadline()) || !a.cumulativeUsage().equals(b.cumulativeUsage())
                || !a.priorUserMessageIds().equals(b.priorUserMessageIds())
                || !a.requestMetadata().equals(b.requestMetadata()) || !a.runLimits().equals(b.runLimits())
                || a.cancellationToken()!=b.cancellationToken())
            throw new IllegalArgumentException("Source preparation must preserve original invocation authority");
    }

}
