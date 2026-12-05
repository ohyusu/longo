package io.github.ohyusu.longo.durable.runtime;

import io.github.ohyusu.longo.durable.context.ContextNativeTestScope;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import com.alibaba.compileflow.durable.api.wait.WaitOutcome;
import com.alibaba.compileflow.durable.runtime.kernel.BoundaryCompletion;
import com.alibaba.compileflow.durable.runtime.kernel.BoundaryKind;
import com.alibaba.compileflow.durable.runtime.kernel.FrontierId;
import com.alibaba.compileflow.durable.runtime.kernel.OccurrenceKey;
import com.alibaba.compileflow.durable.runtime.kernel.OccurrenceResult;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Explicit test facts; compiled Process tests separately exercise the native Wait-to-Effect projection. */
public final class NativeWaitTestSupport {
    private NativeWaitTestSupport() {}

    public static String effectId(String name) {
        try {
            return UUID.fromString(name).toString();
        } catch (IllegalArgumentException namedFixtureEffect) {
            return UUID.nameUUIDFromBytes(("native-wait-test/" + name).getBytes(StandardCharsets.UTF_8)).toString();
        }
    }

    /** Controlled committed Store result consumed by the actual compiled kernel and its origin context. */
    public static OccurrenceResult completedWait(FrontierId frontier, long sequence, String elementId,
            String event, Map<String, Object> payload, Instant resolvedAt) {
        return new OccurrenceResult(new OccurrenceKey(BoundaryKind.WAIT, UUID.randomUUID()), frontier,
                new BoundaryCompletion.WaitCompleted(sequence, elementId, event, payload, resolvedAt));
    }

    /** Only the committed binary outcome is projected; application identity is explicit Process state. */
    public static void assertCommittedOutcome(Object value, OccurrenceResult original) {
        org.junit.jupiter.api.Assertions.assertNotNull(original, "Original Wait occurrence was not retained by fixture");
        org.junit.jupiter.api.Assertions.assertEquals(
                original.completion() instanceof BoundaryCompletion.WaitCompleted ? WaitOutcome.COMPLETED : WaitOutcome.TIMED_OUT,
                org.junit.jupiter.api.Assertions.assertInstanceOf(WaitOutcome.class, value));
    }

    public static DurableAgentContinuation approval(DurableAgentProcessActions actions, DurableAgentContinuation input,
            String outcome, String actor, String reason, WaitOutcome waitOutcome, String effect) {
        String id = effectId(effect);
        // A retained receipt is replayable without a new invocation or replacement resolution.
        if (waitOutcome == null) return actions.approval(input, outcome, actor, reason, null, id);
        return ContextNativeTestScope.run(input.runId(), id,
                () -> actions.approval(input, outcome, actor, reason, waitOutcome, id));
    }

    public static DurableAgentContinuation question(DurableAgentProcessActions actions, DurableAgentContinuation input,
            String answer, String actor, WaitOutcome waitOutcome, String effect) {
        String id = effectId(effect);
        if (waitOutcome == null) return actions.question(input, answer, actor, null, id);
        return ContextNativeTestScope.run(input.runId(), id,
                () -> actions.question(input, answer, actor, waitOutcome, id));
    }
}
