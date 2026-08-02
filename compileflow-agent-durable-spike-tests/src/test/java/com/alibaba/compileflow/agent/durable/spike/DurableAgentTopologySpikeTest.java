package com.alibaba.compileflow.agent.durable.spike;

import static org.assertj.core.api.Assertions.assertThat;

import com.alibaba.compileflow.durable.api.effect.EffectAttemptSemantics;
import com.alibaba.compileflow.durable.api.effect.EffectExecutionKind;
import com.alibaba.compileflow.durable.api.effect.EffectIdempotencyMode;
import com.alibaba.compileflow.durable.api.effect.EffectRetryDefinition;
import com.alibaba.compileflow.durable.api.effect.ProcessEffectDefinition;
import com.alibaba.compileflow.durable.api.effect.UnknownOutcomeStrategy;
import com.alibaba.compileflow.durable.api.model.ProcessEffectRef;
import com.alibaba.compileflow.durable.runtime.internal.ContinuationDescriptor;
import com.alibaba.compileflow.durable.runtime.internal.compiler.EffectDefinitionResolver;
import com.alibaba.compileflow.durable.runtime.internal.compiler.TbbpmDurableProgramCompiler;
import com.alibaba.compileflow.durable.testkit.DurableTestCompilation;
import com.alibaba.compileflow.engine.core.builder.converter.parser.ByteArrayFlowStreamSource;
import com.alibaba.compileflow.engine.tbbpm.builder.converter.parser.TbbpmStreamParser;
import com.alibaba.compileflow.engine.tbbpm.definition.TbbpmModel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Executable gap contract for the removable Agent-to-Durable adapter spike.
 * Production adapter code must use only public Durable API/SPI; compiler
 * internals appear in this test only to pin the current TBBPM capability gap.
 */
class DurableAgentTopologySpikeTest {

    private static final ProcessEffectDefinition PROVIDER =
            new ProcessEffectDefinition(
                    new ProcessEffectRef("agent.model.generate", "1"),
                    EffectExecutionKind.EXTERNAL,
                    EffectAttemptSemantics.AT_MOST_ONCE,
                    EffectIdempotencyMode.NONE,
                    UnknownOutcomeStrategy.MANUAL_REVIEW,
                    EffectRetryDefinition.noRetry(Duration.ofMinutes(5)),
                    Duration.ofMinutes(2),
                    digest("agent-model-input/v1"),
                    digest("agent-model-output/v1"));

    private static final ProcessEffectDefinition WRITE_TOOL =
            new ProcessEffectDefinition(
                    new ProcessEffectRef("agent.tool.write-order", "1"),
                    EffectExecutionKind.EXTERNAL,
                    EffectAttemptSemantics.AT_LEAST_ONCE,
                    EffectIdempotencyMode.KEYED,
                    UnknownOutcomeStrategy.RETRY_SAME_KEY,
                    new EffectRetryDefinition(
                            3, 3, Duration.ofMinutes(10), Duration.ofSeconds(1)),
                    Duration.ofSeconds(30),
                    digest("agent-tool-input/v1"),
                    digest("agent-tool-output/v1"));

    @Test
    void strictTbbpmCompilesTheCompleteAgentBoundaryTopology() {
        EffectDefinitionResolver effects =
                ref -> {
                    if (ref.equals(PROVIDER.ref())) {
                        return Optional.of(PROVIDER);
                    }
                    if (ref.equals(WRITE_TOOL.ref())) {
                        return Optional.of(WRITE_TOOL);
                    }
                    return Optional.empty();
                };

        var compiled =
                new TbbpmDurableProgramCompiler(DurableTestCompilation.config(), effects)
                        .compile(
                                parse(agentProcess()),
                                DurableAgentTopologySpikeTest.class.getClassLoader());

        assertThat(compiled.preparedPlan().effects())
                .containsOnlyKeys("providerTurn", "executeWriteOrder");
        assertThat(
                        compiled
                                .program()
                                .descriptor()
                                .requireContinuation("after:effect:providerTurn")
                                .expectedFramePath())
                .containsExactly(
                        new ContinuationDescriptor.FrameDescriptor(
                                "agentLoop", ContinuationDescriptor.FrameKind.WHILE, 2));
        assertThat(
                        compiled
                                .program()
                                .descriptor()
                                .requireContinuation("after:wait:approveWriteOrder")
                                .expectedFramePath())
                .containsExactly(
                        new ContinuationDescriptor.FrameDescriptor(
                                "agentLoop", ContinuationDescriptor.FrameKind.WHILE, 2),
                        new ContinuationDescriptor.FrameDescriptor(
                                "toolLoop", ContinuationDescriptor.FrameKind.FOR_EACH, null));
        assertThat(
                        compiled
                                .program()
                                .descriptor()
                                .requireContinuation("after:effect:executeWriteOrder")
                                .expectedFramePath())
                .containsExactly(
                        new ContinuationDescriptor.FrameDescriptor(
                                "agentLoop", ContinuationDescriptor.FrameKind.WHILE, 2),
                        new ContinuationDescriptor.FrameDescriptor(
                                "toolLoop", ContinuationDescriptor.FrameKind.FOR_EACH, null));
    }

    private static TbbpmModel parse(String xml) {
        return TbbpmStreamParser.getInstance()
                .parse(
                        ByteArrayFlowStreamSource.of(
                                "agent.durable.spike", xml.getBytes(StandardCharsets.UTF_8)));
    }

    private static String agentProcess() {
        return """
                <?xml version="1.0" encoding="UTF-8"?>
                <bpm code="agent.durable.spike" name="Durable Agent Spike">
                    <var name="messages" dataType="java.util.List" inOutType="param"/>
                    <var name="modelResult" dataType="java.util.Map" inOutType="return"/>
                    <var name="toolCalls" dataType="java.util.List" inOutType="return"/>
                    <var name="currentToolCall" dataType="java.util.Map" inOutType="return"/>
                    <var name="toolResult" dataType="java.util.Map" inOutType="return"/>
                    <var name="done" dataType="java.lang.Boolean" inOutType="return"/>

                    <start id="start" name="Start" g="0,0,32,32">
                        <transition to="agentLoop"/>
                    </start>
                    <loopProcess id="agentLoop" name="Agent Loop"
                                 g="80,0,100,40"
                                 loopType="while"
                                 whileExpression="!done"
                                 maxIterations="2"
                                 indexVarName="turnIndex"
                                 startNodeId="providerTurn"
                                 endNodeId="commitToolBatch">
                        <transition to="end"/>
                        <effectTask id="providerTurn" name="Provider Turn"
                                    effect="agent.model.generate"
                                    effectVersion="1" g="120,20,100,40">
                            <var name="messages" dataType="java.util.List"
                                 contextVarName="messages" inOutType="param"/>
                            <var name="modelResult" dataType="java.util.Map"
                                 contextVarName="modelResult" inOutType="return"/>
                            <transition to="modelRoute"/>
                        </effectTask>
                        <decision id="modelRoute" name="Model Route" g="240,20,100,40">
                            <transition to="finishAgent" expression="done"/>
                            <transition to="toolLoop"/>
                        </decision>
                        <break id="finishAgent" name="Finish Agent" g="360,0,80,40"/>
                        <loopProcess id="toolLoop" name="Tool Calls"
                                     g="360,80,100,40"
                                     loopType="forEach"
                                     collectionVarName="toolCalls"
                                     variableName="proposedToolCall"
                                     variableClass="java.util.Map"
                                     indexVarName="toolIndex"
                                     startNodeId="selectToolCall"
                                     endNodeId="executeWriteOrder">
                            <transition to="commitToolBatch"/>
                            <autoTask id="selectToolCall" name="Select Tool Call"
                                      g="480,80,100,40">
                                <action type="spring-bean">
                                    <actionHandle bean="selectToolCall"
                                                  clazz="java.lang.Object"
                                                  method="execute"
                                                  effect="pure"/>
                                </action>
                                <transition to="approveWriteOrder"/>
                            </autoTask>
                            <waitEventTask id="approveWriteOrder" name="Approve Write Order"
                                           event="agent.tool.approved" g="600,80,100,40">
                                <transition to="executeWriteOrder"/>
                            </waitEventTask>
                            <effectTask id="executeWriteOrder" name="Execute Write Order"
                                        effect="agent.tool.write-order"
                                        effectVersion="1" g="720,80,100,40">
                                <var name="toolCall" dataType="java.util.Map"
                                     contextVarName="currentToolCall" inOutType="param"/>
                                <var name="toolResult" dataType="java.util.Map"
                                     contextVarName="toolResult" inOutType="return"/>
                            </effectTask>
                        </loopProcess>
                        <autoTask id="commitToolBatch" name="Commit Tool Batch"
                                  g="840,80,100,40">
                            <action type="spring-bean">
                                <actionHandle bean="commitToolBatch"
                                              clazz="java.lang.Object"
                                              method="execute"
                                              effect="pure"/>
                            </action>
                        </autoTask>
                    </loopProcess>
                    <end id="end" name="End" g="1000,0,32,32"/>
                </bpm>
                """;
    }

    private static String digest(String value) {
        try {
            return java.util.HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by Java", impossible);
        }
    }
}
