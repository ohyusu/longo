package com.alibaba.compileflow.agent.compileflow;

import com.alibaba.compileflow.agent.api.Agent;
import com.alibaba.compileflow.agent.api.Tool;
import com.alibaba.compileflow.agent.api.identity.MessageId;
import com.alibaba.compileflow.agent.api.identity.RunId;
import com.alibaba.compileflow.agent.api.identity.ToolCallId;
import com.alibaba.compileflow.agent.api.identity.TurnId;
import com.alibaba.compileflow.agent.api.message.AgentMessage;
import com.alibaba.compileflow.agent.api.message.MessageRole;
import com.alibaba.compileflow.agent.api.model.ModelResponse;
import com.alibaba.compileflow.agent.api.model.AgentModel;
import com.alibaba.compileflow.agent.api.model.ModelCallContext;
import com.alibaba.compileflow.agent.api.model.ModelCapabilities;
import com.alibaba.compileflow.agent.api.model.ModelRequest;
import com.alibaba.compileflow.agent.api.model.ModelStreamEvent;
import com.alibaba.compileflow.agent.api.runtime.AgentResult;
import com.alibaba.compileflow.agent.api.runtime.AgentRunner;
import com.alibaba.compileflow.agent.api.runtime.RunTermination;
import com.alibaba.compileflow.agent.api.tool.Effects;
import com.alibaba.compileflow.agent.api.tool.ToolCall;
import com.alibaba.compileflow.agent.api.tool.ToolExecutionContext;
import com.alibaba.compileflow.agent.api.tool.ToolExecutionException;
import com.alibaba.compileflow.agent.api.tool.ToolInvocation;
import com.alibaba.compileflow.agent.api.tool.ToolResult;
import com.alibaba.compileflow.agent.core.AgentRunners;
import com.alibaba.compileflow.agent.testkit.ScriptedModel;
import com.alibaba.compileflow.engine.ProcessDefinition;
import com.alibaba.compileflow.engine.ProcessEngine;
import com.alibaba.compileflow.engine.ProcessEngineFactory;
import com.alibaba.compileflow.engine.ProcessExecutionOptions;
import com.alibaba.compileflow.engine.ProcessResult;
import com.alibaba.compileflow.engine.config.ProcessEngineConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class CompileFlowIntegrationTest {

    private final ExecutorService processExecutor =
            Executors.newFixedThreadPool(2);

    @AfterEach
    void closeProcessExecutor() {
        processExecutor.shutdownNow();
    }

    @Test
    void agentExecutesARealCompileFlowProcessAsATool() {
        ProcessDefinition process = ProcessDefinition.inline(
                "integration.increment", incrementProcess());
        ToolCall call = new ToolCall(
                ToolCallId.of("call_increment"),
                "increment",
                "{\"value\":41}");
        ScriptedModel model = new ScriptedModel("compileflow-tool-model")
                .enqueue(toolResponse("assistant_tool", call))
                .enqueue(textResponse("assistant_final", "The result is 42"));

        try (ProcessEngine engine = ProcessEngineFactory.createTbbpm();
             AgentRunner runner = AgentRunners.local()) {
            Tool tool = CompileFlowTools.process(
                    "increment",
                    "Increment an integer through a deterministic process",
                    """
                            {"type":"object",
                             "properties":{"value":{"type":"integer"}},
                             "required":["value"],
                             "additionalProperties":false}
                            """,
                    Effects.pure(),
                    engine,
                    process,
                    processExecutor);
            Agent agent = Agent.builder()
                    .id("compileflow-tool-agent")
                    .instructions("Use the process tool")
                    .model(model)
                    .tool(tool)
                    .build();

            AgentResult result = runner.run(
                    agent,
                    com.alibaba.compileflow.agent.api.runtime.AgentRequest.text(
                            "Increment 41"));

            assertThat(result.termination())
                    .as("agent result metadata: %s", result.metadata())
                    .isEqualTo(RunTermination.COMPLETED);
            assertThat(result.text()).isEqualTo("The result is 42");
            assertThat(model.requests()).hasSize(2);
            assertThat(model.requests().get(1).messages())
                    .filteredOn(message -> message.role() == MessageRole.TOOL)
                    .singleElement()
                    .satisfies(message -> {
                        assertThat(message.text()).contains("\"result\":42");
                        assertThat(message.metadata())
                                .containsEntry("tool.name", "increment")
                                .containsEntry("compileflow.process-code",
                                        "integration.increment");
                        assertThat(message.metadata()
                                .get("compileflow.invocation-id"))
                                .matches("agent-[0-9a-f]{64}");
                    });
        }
    }

    @Test
    void compileFlowExecutesAgentAsARealProcessNode() {
        ScriptedModel model = new ScriptedModel("process-node-model")
                .enqueue(textResponse("assistant_1", "Agent says hello"));
        Agent agent = Agent.builder()
                .id("process-node-agent")
                .instructions("Answer the process prompt")
                .model(model)
                .build();

        try (AgentRunner runner = AgentRunners.local()) {
            AgentProcessAction action = new AgentProcessAction(runner, agent);
            ProcessEngineConfig config = ProcessEngineConfig.tbbpmBuilder()
                    .componentResolver(name ->
                            "agentAction".equals(name) ? action : null)
                    .build();
            try (ProcessEngine engine = ProcessEngineFactory.create(config)) {
                ProcessResult<Map<String, Object>> result = engine.execute(
                        ProcessDefinition.inline(
                                "integration.agentNode", agentNodeProcess()),
                        Map.of("prompt", "Hello from CompileFlow"),
                        ProcessExecutionOptions.defaults());

                assertThat(result.isSuccess())
                        .as("process error: %s", result.getError() == null
                                ? null : result.getError().getMessage())
                        .isTrue();
                assertThat(result.getData())
                        .containsEntry("answer", "Agent says hello");
                assertThat(model.requests()).singleElement()
                        .satisfies(request -> assertThat(request.messages())
                                .filteredOn(message ->
                                        message.role() == MessageRole.USER)
                                .singleElement()
                                .satisfies(message -> assertThat(message.text())
                                        .isEqualTo("Hello from CompileFlow")));
            }
        }
    }

    @Test
    void rejectsNonObjectVariablesBeforeDispatchingTheProcess() {
        try (ProcessEngine engine = ProcessEngineFactory.createTbbpm()) {
            Tool tool = CompileFlowTools.process(
                    "increment",
                    "Increment a value",
                    "{}",
                    Effects.pure(),
                    engine,
                    ProcessDefinition.inline(
                            "integration.increment", incrementProcess()),
                    processExecutor);
            ToolInvocation invocation = new ToolInvocation(
                    RunId.of("run_invalid"),
                    TurnId.of("turn_invalid"),
                    ToolCallId.of("call_invalid"),
                    "increment",
                    "[]",
                    Map.of());

            assertThatThrownBy(() -> tool.handler().execute(
                            invocation,
                            new ToolExecutionContext(
                                    Instant.now().plusSeconds(5),
                                    () -> false))
                    .toCompletableFuture().join())
                    .hasCauseInstanceOf(ToolExecutionException.class)
                    .satisfies(failure -> assertThat(
                            ((ToolExecutionException) failure.getCause())
                                    .errorCode())
                            .isEqualTo("COMPILEFLOW_INVALID_VARIABLES"));
        }
    }

    @Test
    void mapsACompileFlowFailureToATerminalToolResult() {
        try (ProcessEngine engine = ProcessEngineFactory.createTbbpm()) {
            Tool tool = CompileFlowTools.process(
                    "brokenProcess",
                    "Execute an invalid process",
                    "{\"type\":\"object\"}",
                    Effects.pure(),
                    engine,
                    ProcessDefinition.inline(
                            "integration.invalid", "<not-a-process/>"),
                    processExecutor);
            ToolResult result = tool.handler().execute(
                            new ToolInvocation(
                                    RunId.of("run_failure"),
                                    TurnId.of("turn_failure"),
                                    ToolCallId.of("call_failure"),
                                    "brokenProcess",
                                    "{}",
                                    Map.of()),
                            new ToolExecutionContext(
                                    Instant.now().plusSeconds(5),
                                    () -> false))
                    .toCompletableFuture().join();

            assertThat(result.status())
                    .isEqualTo(ToolResult.Status.TERMINAL_FAILURE);
            assertThat(result.errorCode()).isEqualTo("CF_VALIDATION_002");
            assertThat(result.metadata())
                    .containsEntry("compileflow.process-code",
                            "integration.invalid");
        }
    }

    @Test
    void cancellingTheToolStageInterruptsTheProcessExecutor() throws Exception {
        BlockingProcessAction action = new BlockingProcessAction();
        ProcessEngineConfig config = ProcessEngineConfig.tbbpmBuilder()
                .componentResolver(name ->
                        "blockingAction".equals(name) ? action : null)
                .build();
        try (ProcessEngine engine = ProcessEngineFactory.create(config)) {
            Tool tool = CompileFlowTools.process(
                    "blockingProcess",
                    "Execute a blocking process",
                    "{\"type\":\"object\"}",
                    Effects.pure(),
                    engine,
                    ProcessDefinition.inline(
                            "integration.blocking", blockingProcess()),
                    processExecutor);
            CompletableFuture<ToolResult> result = tool.handler().execute(
                            new ToolInvocation(
                                    RunId.of("run_cancel"),
                                    TurnId.of("turn_cancel"),
                                    ToolCallId.of("call_cancel"),
                                    "blockingProcess",
                                    "{}",
                                    Map.of()),
                            new ToolExecutionContext(
                                    Instant.now().plusSeconds(5),
                                    () -> false))
                    .toCompletableFuture();

            assertThat(action.started.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(result.cancel(true)).isTrue();
            assertThat(action.interrupted.await(2, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void interruptingAProcessActionCooperativelyAbortsItsAgentRun()
            throws Exception {
        CountDownLatch modelStarted = new CountDownLatch(1);
        AtomicReference<ModelCallContext> callContext = new AtomicReference<>();
        AgentModel blockingModel = new AgentModel() {
            @Override
            public String id() {
                return "blocking-model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(
                    ModelRequest request,
                    ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                callContext.set(context);
                modelStarted.countDown();
                return new CompletableFuture<>();
            }
        };
        Agent agent = Agent.builder()
                .id("interrupted-process-agent")
                .instructions("Wait")
                .model(blockingModel)
                .build();

        try (AgentRunner runner = AgentRunners.local()) {
            AgentProcessAction action = new AgentProcessAction(runner, agent);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicBoolean interruptPreserved = new AtomicBoolean();
            Thread processThread = new Thread(() -> {
                try {
                    action.executeText("wait");
                } catch (Throwable caught) {
                    failure.set(caught);
                    interruptPreserved.set(Thread.currentThread().isInterrupted());
                }
            }, "compileflow-agent-action-test");
            processThread.start();
            assertThat(modelStarted.await(2, TimeUnit.SECONDS)).isTrue();

            processThread.interrupt();
            processThread.join(2_000);

            assertThat(processThread.isAlive()).isFalse();
            assertThat(failure.get())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("interrupted");
            assertThat(interruptPreserved).isTrue();
            assertThat(callContext.get().cancellationToken()
                    .isCancellationRequested()).isTrue();
        }
    }

    private static ModelResponse toolResponse(
            String messageId, ToolCall call) {
        return new ModelResponse(
                AgentMessage.assistant(
                        MessageId.of(messageId), "", List.of(call)),
                Optional.empty(),
                "tool_calls",
                com.alibaba.compileflow.agent.api.model.ModelUsage.zero(),
                Map.of());
    }

    private static ModelResponse textResponse(
            String messageId, String text) {
        return ModelResponse.completed(AgentMessage.assistant(
                MessageId.of(messageId), text, List.of()));
    }

    private static String incrementProcess() {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <bpm code="integration.increment" name="Increment">
                    <var name="value" dataType="java.lang.Integer" inOutType="param"/>
                    <var name="result" dataType="java.lang.Integer" inOutType="return"/>
                    <start id="start" name="Start" g="0,0,32,32">
                        <transition to="increment"/>
                    </start>
                    <autoTask id="increment" name="Increment" g="80,0,100,48">
                        <action type="java-source">
                            <actionHandle>
                                <code><![CDATA[
                                    public class IncrementAction {
                                        public static Integer execute(Integer value) {
                                            return value + 1;
                                        }
                                    }
                                ]]></code>
                                <var name="value" dataType="java.lang.Integer"
                                     contextVarName="value" inOutType="param"/>
                                <var name="result" dataType="java.lang.Integer"
                                     contextVarName="result" inOutType="return"/>
                            </actionHandle>
                        </action>
                        <transition to="end"/>
                    </autoTask>
                    <end id="end" name="End" g="220,0,32,32"/>
                </bpm>
                """;
    }

    private static String agentNodeProcess() {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <bpm code="integration.agentNode" name="Agent Node">
                    <var name="prompt" dataType="java.lang.String" inOutType="param"/>
                    <var name="answer" dataType="java.lang.String" inOutType="return"/>
                    <start id="start" name="Start" g="0,0,32,32">
                        <transition to="agent"/>
                    </start>
                    <autoTask id="agent" name="Run Agent" g="80,0,100,48">
                        <action type="spring-bean">
                            <actionHandle bean="agentAction"
                                clazz="com.alibaba.compileflow.agent.compileflow.AgentProcessAction"
                                method="executeText">
                                <var name="prompt" dataType="java.lang.String"
                                     contextVarName="prompt" inOutType="param"/>
                                <var name="answer" dataType="java.lang.String"
                                     contextVarName="answer" inOutType="return"/>
                            </actionHandle>
                        </action>
                        <transition to="end"/>
                    </autoTask>
                    <end id="end" name="End" g="220,0,32,32"/>
                </bpm>
                """;
    }

    private static String blockingProcess() {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <bpm code="integration.blocking" name="Blocking">
                    <start id="start" name="Start" g="0,0,32,32">
                        <transition to="blocking"/>
                    </start>
                    <autoTask id="blocking" name="Blocking" g="80,0,100,48">
                        <action type="spring-bean">
                            <actionHandle bean="blockingAction"
                                clazz="com.alibaba.compileflow.agent.compileflow.CompileFlowIntegrationTest.BlockingProcessAction"
                                method="execute"/>
                        </action>
                        <transition to="end"/>
                    </autoTask>
                    <end id="end" name="End" g="220,0,32,32"/>
                </bpm>
                """;
    }

    public static final class BlockingProcessAction {

        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch interrupted = new CountDownLatch(1);

        public void execute() {
            started.countDown();
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException cancellation) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
                throw new IllegalStateException(
                        "Blocking process action was interrupted", cancellation);
            }
        }
    }
}
