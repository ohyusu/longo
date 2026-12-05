package io.github.ohyusu.longo.durable.progress;

import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.validation.ApiValues;
import java.util.List;
import java.util.Objects;

/**
 * Loss-tolerant, process-local model progress. This is never a committed Agent
 * fact, executable tool call, recovery cursor, or proof of a Provider outcome.
 *
 * <p>The original logical Run, Turn and Effect identities are unchanged.
 * {@code streamId} distinguishes this observation lifetime only. Accounted
 * physical-attempt events retain their original attributes inside {@code events}.
 * Adjacent text fragments may be combined; {@code throughSequence} counts the
 * original observations, not batches. A truncated stream must be replaced by
 * the eventual committed result, never used to reconstruct it.</p>
 *
 * @param runId original Agent Run
 * @param turnId original logical Provider Turn
 * @param effectId original Effect occurrence
 * @param streamId process-local observation identity, not an execution identity
 * @param throughSequence last original observation covered by this batch
 * @param events ordered, bounded transient observations
 * @param truncated whether observation stopped because its buffer filled
 * @param observationClosed whether this projection ended, without implying success
 */
public record DurableModelProgress(RunId runId, TurnId turnId, String effectId, String streamId,
        long throughSequence, List<ModelStreamEvent> events, boolean truncated, boolean observationClosed) {
    static final int MAX_EVENTS = 64;
    static final int MAX_CHARACTERS = 65_536;

    public DurableModelProgress {
        runId = Objects.requireNonNull(runId, "runId");
        turnId = Objects.requireNonNull(turnId, "turnId");
        effectId = ApiValues.requireText(effectId, "effectId", 512);
        streamId = ApiValues.requireText(streamId, "streamId", 128);
        if (throughSequence < 0) throw new IllegalArgumentException("throughSequence must not be negative");
        events = List.copyOf(Objects.requireNonNull(events, "events"));
        if (events.size() > MAX_EVENTS || events.stream().mapToLong(DurableModelProgress::characters).sum() > MAX_CHARACTERS) {
            throw new IllegalArgumentException("Progress batch exceeds its observation bound");
        }
        if (truncated && !observationClosed) {
            throw new IllegalArgumentException("A truncated projection must be closed");
        }
    }

    static int characters(ModelStreamEvent event) {
        if (event instanceof ModelStreamEvent.OutputTextDelta text) return text.text().length();
        if (event instanceof ModelStreamEvent.ToolCallDelta tool) {
            return tool.callId().length() + tool.toolName().length() + tool.argumentsDelta().length();
        }
        var provider = (ModelStreamEvent.ProviderEvent) event;
        return provider.code().length() + provider.attributes().entrySet().stream()
                .mapToInt(entry -> entry.getKey().length() + entry.getValue().length()).sum();
    }

    @Override public String toString() {
        return "DurableModelProgress[runId=" + runId + ", turnId=" + turnId + ", effectId=" + effectId
                + ", streamId=" + streamId + ", throughSequence=" + throughSequence + ", events=" + events.size()
                + ", truncated=" + truncated + ", observationClosed=" + observationClosed + ']';
    }
}
