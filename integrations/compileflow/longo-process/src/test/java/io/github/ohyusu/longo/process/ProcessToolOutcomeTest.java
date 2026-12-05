package io.github.ohyusu.longo.process;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessEngine;
import com.alibaba.compileflow.engine.ProcessEngineFactory;
import com.alibaba.compileflow.engine.ProcessModelType;
import com.alibaba.compileflow.engine.config.ProcessEngineConfig;
import com.alibaba.compileflow.engine.config.ProcessExecutorConfig;
import com.alibaba.compileflow.engine.spi.ProcessComponentResolver;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

public class ProcessToolOutcomeTest {
    @Test
    void anUnstoppedWritePreservesUnknownUntilItsActualOutcomeCanBeObserved() throws Exception {
        Observation observed = execute(true);
        assertThat(observed.started()).isTrue();
        assertThat(observed.finishedAtReturn()).isFalse();
        assertThat(observed.writesAtReturn()).isZero();
        assertThat(observed.result().outcome()).isEqualTo(ToolResult.Outcome.UNKNOWN);
        assertThat(observed.result().disposition()).isEqualTo(ToolResult.Disposition.STOP);
        assertThat(observed.result().errorCode()).isEqualTo("CF_EXEC_007");
        assertThat(observed.writesAfterRelease()).isEqualTo(1);
    }

    @Test
    void aCompletedWriteStillProducesSuccessfulCompletionEvidence() throws Exception {
        Observation observed = execute(false);
        assertThat(observed.finishedAtReturn()).isTrue();
        assertThat(observed.writesAtReturn()).isEqualTo(1);
        assertThat(observed.result().outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
        assertThat(observed.result().disposition()).isEqualTo(ToolResult.Disposition.CONTINUE);
        assertThat(observed.writesAfterRelease()).isEqualTo(1);
    }

    @Test
    void aRejectedWriteDefinitionRemainsAKnownFailureBeforeAnyAction() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (ProcessEngine engine = ProcessEngineFactory.create()) {
            Tool tool = ProcessTools.process("write", "Write", "{\"type\":\"object\"}", EffectKind.WRITE,
                    Duration.ofSeconds(10), engine,
                    ProcessDefinition.inline(ProcessModelType.TBBPM, "outcome.invalid", "<not-a-process/>"), executor);
            ToolResult result = invoke(tool);
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(result.disposition()).isEqualTo(ToolResult.Disposition.STOP);
            assertThat(result.errorCode()).isEqualTo("CF_VALIDATION_002");
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void aWriteBeforeATriggerEntryDoesNotEstablishToolSuccess() throws Exception {
        Observation observed = execute(false, true);
        assertThat(observed.finishedAtReturn()).isTrue();
        assertThat(observed.writesAtReturn()).isEqualTo(1);
        assertThat(observed.result().outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
        assertThat(observed.result().disposition()).isEqualTo(ToolResult.Disposition.STOP);
        assertThat(observed.result().errorCode()).isEqualTo("COMPILEFLOW_PROCESS_INCOMPLETE");
        assertThat(observed.result().metadata())
            .containsEntry("compileflow.reached-trigger-node-id", "approval")
            .containsEntry("compileflow.reached-trigger-event", "approved");
    }

    @Test
    void readOnlyToolDoesNotClaimSuccessAtAWaitEntry() throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (ProcessEngine engine = ProcessEngineFactory.create()) {
            Tool tool = ProcessTools.process("read", "Read", "{\"type\":\"object\"}", EffectKind.READ_ONLY,
                    Duration.ofSeconds(10), engine,
                    ProcessDefinition.inline(ProcessModelType.TBBPM, "outcome.read.wait", """
                            <bpm code="outcome.read.wait">
                              <start id="start"><transition to="wait"/></start>
                              <waitTask id="wait"><transition to="end"/></waitTask>
                              <end id="end"/>
                            </bpm>
                            """), executor);
            ToolResult result = invoke(tool);
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.KNOWN_FAILURE);
            assertThat(result.disposition()).isEqualTo(ToolResult.Disposition.STOP);
            assertThat(result.errorCode()).isEqualTo("COMPILEFLOW_PROCESS_INCOMPLETE");
            assertThat(result.metadata()).containsEntry("compileflow.reached-trigger-node-id", "wait")
                .doesNotContainKey("compileflow.reached-trigger-event");
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static Observation execute(boolean block) throws Exception {
        return execute(block, false);
    }

    private static Observation execute(boolean block, boolean wait) throws Exception {
        WriteAction action = new WriteAction(block);
        String code = block ? "outcome.unconfirmed" : wait ? "outcome.incomplete" : "outcome.completed";
        ProcessComponentResolver components = new ProcessComponentResolver() {
                @Override
                public <T> T resolve(String name, Class<T> type) {
                    return name.equals("writeAction")
                            ? type.cast(action)
                            : ProcessComponentResolver.disabled().resolve(name, type);
                }
            };
        ProcessEngineConfig config = ProcessEngineConfig.builder()
            .executors(ProcessExecutorConfig
                .builder()
                .actionTimeoutCancellationGracePeriod(Duration.ofMillis(50))
                .build())
            .build();
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (ProcessEngine engine = ProcessEngineFactory.create(config, components)) {
            try {
                Tool tool = ProcessTools.process("write", "Write", "{\"type\":\"object\"}", EffectKind.WRITE,
                        Duration.ofSeconds(10), engine,
                        ProcessDefinition.inline(ProcessModelType.TBBPM, code, definition(code, wait)), executor);
                ToolResult result = invoke(tool);
                boolean started = action.started.getCount() == 0;
                boolean finished = action.finished.getCount() == 0;
                int writes = action.writes.get();
                action.release.countDown();
                assertThat(action.finished.await(5, TimeUnit.SECONDS)).isTrue();
                return new Observation(result, started, finished, writes, action.writes.get());
            } finally {
                action.release.countDown();
            }
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static ToolResult invoke(Tool tool) throws Exception {
        return tool
            .handler()
            .execute(new ToolInvocation(RunId.of("run"), TurnId.of("turn"), ToolCallId.of("call"), "write",
                            ToolInput.json("{}"), Map.of()),
                    new ToolExecutionContext(Instant.now().plusSeconds(10), () -> false))
            .toCompletableFuture()
            .get(15, TimeUnit.SECONDS);
    }

    private static String definition(String code, boolean wait) {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <bpm code="%s" name="Write outcome">
                  <start id="start" name="Start" g="0,0,32,32"><transition to="write"/></start>
                  <autoTask id="write" name="Write" g="80,0,100,48">
                    <action type="bean" bean="writeAction"
                      class="io.github.ohyusu.longo.process.ProcessToolOutcomeTest$WriteAction" method="execute">
                      <invocationPolicy timeout="PT0.5S"/>
                    </action><transition to="%s"/>
                  </autoTask>
                  %s
                  <end id="end" name="End" g="220,0,32,32"/>
                </bpm>
                """
            .formatted(code, wait ? "approval" : "end", wait
                    ? "<waitTask id=\"approval\" event=\"approved\"><transition to=\"end\"/></waitTask>" : "");
    }

    public static final class WriteAction {
        private final boolean block;
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final CountDownLatch finished = new CountDownLatch(1);
        private final AtomicInteger writes = new AtomicInteger();

        WriteAction(boolean block) {
            this.block = block;
        }

        public void execute() {
            started.countDown();
            if (block) {
                boolean released = false;
                while (!released) {
                    try {
                        release.await();
                        released = true;
                    } catch (InterruptedException ignored) {
                        // This fixture models an external action that has not acknowledged cancellation.
                    }
                }
            }
            writes.incrementAndGet();
            finished.countDown();
        }
    }

    private record Observation(ToolResult result, boolean started, boolean finishedAtReturn, int writesAtReturn,
            int writesAfterRelease) {}
}
