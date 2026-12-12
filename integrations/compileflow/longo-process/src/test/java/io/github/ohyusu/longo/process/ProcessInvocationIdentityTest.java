package io.github.ohyusu.longo.process;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolResult;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessEngine;
import com.alibaba.compileflow.engine.ProcessEngineFactory;
import com.alibaba.compileflow.engine.ProcessModelType;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ProcessInvocationIdentityTest {
    @Test
    void processReceivesExactDecimalAndIntegerVariables() throws Exception {
        var observed = new AtomicReference<Map<?, ?>>();
        var executor = Executors.newSingleThreadExecutor();
        try (ProcessEngine delegate = ProcessEngineFactory.create()) {
            ProcessEngine recording = (ProcessEngine) Proxy.newProxyInstance(ProcessEngine.class.getClassLoader(),
                    new Class<?>[]{ProcessEngine.class}, (proxy, method, args) -> {
                        if (method.getName().equals("execute")) {
                            observed.set(Map.copyOf((Map<?, ?>) args[1]));
                        }
                        return method.invoke(delegate, args);
                    });
            Tool tool = ProcessTools.process("process", "Process", "{\"type\":\"object\"}",
                    EffectKind.READ_ONLY, Duration.ofSeconds(10), recording,
                    ProcessDefinition.inline(ProcessModelType.TBBPM, "decimal.exact", """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <bpm code="decimal.exact" name="Decimal">
                          <var name="amount" dataType="java.math.BigDecimal" inOutType="param"/>
                          <var name="nested" dataType="java.util.List" inOutType="param"/>
                          <var name="units" dataType="java.lang.Long" inOutType="param"/>
                          <start id="start" name="Start" g="0,0,32,32"><transition to="end"/></start>
                          <end id="end" name="End" g="120,0,32,32"/>
                        </bpm>
                        """), executor);
            ToolInput input = ToolInput.json("""
                    {"amount":100.000000000000001,"nested":[9007199254740992.1,1.23e-12],"units":9007199254740993}
                    """);
            var result = tool.handler().execute(new ToolInvocation(RunId.of("run"), TurnId.of("turn"),
                            ToolCallId.of("decimal"), "process", input, Map.of()),
                    new ToolExecutionContext(Instant.now().plusSeconds(10), () -> false))
                .toCompletableFuture().get(15, TimeUnit.SECONDS);
            assertThat(result.outcome()).as("%s %s", result.errorCode(), result.requireTextOnly()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            assertThat(observed.get().get("amount")).isEqualTo(new BigDecimal("100.000000000000001"));
            assertThat(observed.get().get("nested")).isEqualTo(List.of(
                    new BigDecimal("9007199254740992.1"), new BigDecimal("1.23e-12")));
            assertThat(observed.get().get("units")).isEqualTo(9007199254740993L);
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void componentBoundariesCannotAliasThroughEmbeddedNul() throws Exception {
        assertThat(invocationId("run\u0000part", "call"))
            .isNotEqualTo(invocationId("run", "part\u0000call"));
    }

    @Test
    void exactUtf16IdentitiesCannotAliasThroughCharsetReplacement() throws Exception {
        assertThat(invocationId("run\uD800part", "call"))
            .isNotEqualTo(invocationId("run?part", "call"));
    }

    @Test
    void identicalLogicalInvocationKeepsItsDeterministicId() throws Exception {
        String first = invocationId("run", "call");
        assertThat(first).matches("agent-[0-9a-f]{64}");
        assertThat(invocationId("run", "call")).isEqualTo(first);
    }

    private static String invocationId(String runId, String callId) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try (ProcessEngine engine = ProcessEngineFactory.create()) {
            Tool tool = ProcessTools.process("process", "Process", "{\"type\":\"object\"}",
                EffectKind.READ_ONLY, Duration.ofSeconds(10), engine,
                ProcessDefinition.inline(ProcessModelType.TBBPM, "identity.exact", """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <bpm code="identity.exact" name="Identity">
                      <start id="start" name="Start" g="0,0,32,32"><transition to="end"/></start>
                      <end id="end" name="End" g="120,0,32,32"/>
                    </bpm>
                    """), executor);
            var result = tool.handler().execute(
                new ToolInvocation(RunId.of(runId), TurnId.of("turn"), ToolCallId.of(callId),
                    "process", ToolInput.json("{}"), Map.of()),
                new ToolExecutionContext(Instant.now().plusSeconds(10), () -> false))
                .toCompletableFuture().get(15, TimeUnit.SECONDS);
            assertThat(result.outcome()).isEqualTo(ToolResult.Outcome.SUCCEEDED);
            return result.metadata().get("compileflow.invocation-id");
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
        }
    }
}
