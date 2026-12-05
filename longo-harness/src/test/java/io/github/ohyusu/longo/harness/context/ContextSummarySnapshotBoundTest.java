package io.github.ohyusu.longo.harness.context;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

class ContextSummarySnapshotBoundTest {
    @Test
    @Timeout(30)
    void sourceGrowthAfterPreflightCannotCreateAnOversizedSummarySnapshot() throws Exception {
        int limit = HarnessStepContext.ABSOLUTE_MAX_CONVERSATION_MESSAGES;
        var copyEntered = new CountDownLatch(1);
        var copyAllowed = new CountDownLatch(1);
        var source = new CopyOnWriteArrayList<AgentMessage>(List.of(
                AgentMessage.system(MessageId.of("source-system"), "system"),
                AgentMessage.user(MessageId.of("source-user"), "input"))) {
            @Override
            public Object[] toArray() {
                copyEntered.countDown();
                try {
                    if (!copyAllowed.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Snapshot copy was not released");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("Snapshot copy was interrupted", interrupted);
                }
                return super.toArray();
            }
        };
        var suffix = new ArrayList<AgentMessage>(limit - 1);
        for (int index = 2; index <= limit; index++) {
            suffix.add(AgentMessage.user(MessageId.of("source-message-" + index), "input"));
        }
        var response = ModelResponse.completed(AgentMessage.assistant(
                MessageId.of("summary-response"), "summary", List.of()));
        var task = new FutureTask<>(() -> ContextSummaryCandidate.fromResponse(source, response, 64));
        var worker = new Thread(task, "summary-snapshot-bound");
        worker.start();
        try {
            assertTrue(copyEntered.await(5, TimeUnit.SECONDS), "Input size preflight did not reach copying");
            source.addAll(suffix);
            assertEquals(limit + 1, source.size());
            copyAllowed.countDown();
            var failed = assertThrows(ExecutionException.class, () -> task.get(15, TimeUnit.SECONDS));
            var cause = assertInstanceOf(IllegalArgumentException.class, failed.getCause());
            assertEquals("Summary conversation exceeds the Step message limit", cause.getMessage());
        } finally {
            copyAllowed.countDown();
            worker.interrupt();
            worker.join(5_000);
            assertFalse(worker.isAlive(), "Snapshot worker did not terminate");
        }
    }
}
