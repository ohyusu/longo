package io.github.ohyusu.longo.durable.child;

import io.github.ohyusu.longo.durable.runtime.DurableManagedProcess;
import io.github.ohyusu.longo.durable.runtime.DurableManagedProcessActions;
import io.github.ohyusu.longo.durable.runtime.DurableManagedWaitDescriptionProvider;
import io.github.ohyusu.longo.durable.context.ContextNativeTestScope;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority;
import io.github.ohyusu.longo.durable.context.DurableContextContinuation;
import io.github.ohyusu.longo.durable.context.DurableContextProcessActions;
import io.github.ohyusu.longo.durable.protocol.DurableAgentContinuation;
import io.github.ohyusu.longo.durable.runtime.DurableAgentProcessActions;
import com.alibaba.compileflow.durable.runtime.action.DurableActionInvoker;
import com.alibaba.compileflow.durable.runtime.codec.DurableValueSerializer;
import com.alibaba.compileflow.durable.runtime.kernel.*;
import com.alibaba.compileflow.durable.runtime.machine.DurableProcessCompiler;
import com.alibaba.compileflow.durable.runtime.mapping.DurableValueMappings;
import com.alibaba.compileflow.durable.runtime.program.*;
import com.alibaba.compileflow.engine.config.JavaDiagnosticsConfig;
import com.alibaba.compileflow.engine.core.runtime.script.ScriptExecutorRegistry;
import com.alibaba.compileflow.engine.core.source.FlowSource;
import com.alibaba.compileflow.engine.spi.ProcessComponentResolver;
import com.alibaba.compileflow.engine.tbbpm.parser.TbbpmXmlParser;
import com.alibaba.compileflow.engine.tbbpm.semantic.TbbpmSemanticFrontend;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class DurableManagedTopologyTest {
    @Test void contextOnlyCompiledToolDoesNotCreateChildPreparation() throws Exception {
        contextOnlyTool(false);
    }

    @Test void contextOnlyInterpretedToolDoesNotCreateChildPreparation() throws Exception {
        contextOnlyTool(true);
    }

    private void contextOnlyTool(boolean interpreted) throws Exception {
        var fixture = new DurableChildCollectTest.Fixture();
        var input = fixture.toolInput();
        var clock = Clock.fixed(DurableChildCollectTest.NOW, ZoneOffset.UTC);
        // This runtime deliberately has no Child authority.
        var actions = new DurableAgentProcessActions(d -> Optional.of(fixture.deployment), fixture.store, clock);
        var contextAuthority = new DurableManagedProcessTest.ContextAuthority();
        contextAuthority.closed = true;
        var contextActions = new DurableContextProcessActions(contextAuthority, fixture.store, clock);
        var deadline = DurableChildCollectTest.NOW.plusSeconds(30);
        var controller = contextActions.initial(new DurableContextControllerAuthority.Origin(
                1, input.runId(), input.frameRef(), deadline));
        var managed = new DurableManagedProcessActions(Optional.of(contextActions), Optional.empty());
        var resolver = new ProcessComponentResolver() {
            @Override public <T> T resolve(String name, Class<T> type) {
                return type.cast(switch (name) {
                    case DurableManagedProcessActions.BEAN_NAME -> managed;
                    case DurableContextProcessActions.BEAN_NAME -> contextActions;
                    case DurableAgentProcessActions.BEAN_NAME -> actions;
                    default -> throw new AssertionError("Disabled Child bean was resolved: " + name);
                });
            }
        };
        String xml;
        try (var stream = getClass().getClassLoader().getResourceAsStream(DurableManagedProcess.DEFINITION.resourcePath())) {
            xml = new String(Objects.requireNonNull(stream).readAllBytes(), StandardCharsets.UTF_8);
        }
        var parsed = TbbpmXmlParser.getInstance().parse(FlowSource.of(
                DurableManagedProcess.DEFINITION.code(), xml.getBytes(StandardCharsets.UTF_8)));
        var machine = new DurableProcessCompiler().lower(new TbbpmSemanticFrontend().compile(parsed));
        DurableProgram program = interpreted
                ? new DurableInterpretedProgramCompiler().compile(machine, getClass().getClassLoader())
                : new DurableJavaProgramCompiler(JavaDiagnosticsConfig.defaults()).compile(machine, getClass().getClassLoader());
        var serializer = new DurableValueSerializer(machine);
        var execution = new DurableExecutionContext(machine,
                DurableValueMappings.compile(machine, getClass().getClassLoader(), JavaDiagnosticsConfig.defaults()),
                new DurableActionInvoker(resolver, ScriptExecutorRegistry.from(List.of()), getClass().getClassLoader()),
                new DurableManagedWaitDescriptionProvider(), serializer);
        var continuation = ContinuationSnapshot.start(DurableManagedProcess.input(
                input, deadline, Optional.of(controller), Optional.empty()));
        var pending = new ArrayList<OccurrenceResult>();
        var effects = new ArrayList<String>();
        MachineTurnResult turn = null;
        long sequence = 1;
        for (int count = 0; count < 120; count++) {
            // Every turn crosses the real persisted continuation codec.
            turn = program.advance(serializer.decode(serializer.encode(continuation)),
                    List.copyOf(pending), TurnBudget.defaults(), execution);
            var consumed = turn.consumedOccurrences();
            pending.removeIf(value -> consumed.contains(value.occurrence()));
            continuation = turn.continuation();
            if (turn.outcome() instanceof FrontierStepResult.EffectWaiting waiting) {
                String node = waiting.effectRequest().elementId();
                effects.add(node);
                String effectId = UUID.randomUUID().toString();
                var values = serializer.decodeEffectInput(node,
                        serializer.encodeEffectInput(node, waiting.effectRequest().input()));
                var result = new HashMap<String, Object>();
                ContextNativeTestScope.run(input.runId(), effectId, () -> {
                    if ("contextLoad".equals(node)) {
                        result.put("contextController", contextActions.load(
                                (DurableContextContinuation) values.get("input"), effectId));
                    } else {
                        var foreground = (DurableAgentContinuation) values.get("input");
                        switch (node) {
                            case "projectSession" -> result.put("continuation", actions.projectSession(foreground));
                            case "childCollectPrepare" -> result.put("childCollect", actions.prepareChildCollect(foreground, effectId));
                            case "tool" -> {
                                var selected = actions.tool(foreground, effectId);
                                var recovered = new DurableAgentProcessActions(
                                        d -> Optional.of(fixture.deployment), fixture.store, clock);
                                assertThat(recovered.tool(foreground, effectId)).isEqualTo(selected);
                                result.put("continuation", selected);
                            }
                            case "materialize" -> result.put("continuation", actions.materialize(foreground, effectId));
                            case "provider" -> result.put("continuation", actions.provider(foreground, effectId));
                            case "finish" -> result.put("result", actions.finish(foreground));
                            default -> throw new AssertionError("Unexpected native effect " + node);
                        }
                    }
                    return null;
                });
                pending.add(new OccurrenceResult(new OccurrenceKey(BoundaryKind.EFFECT, UUID.fromString(effectId)),
                        turn.frontierId(), new BoundaryCompletion.EffectSucceeded(sequence++, node, result)));
            }
            if (turn.outcome() instanceof FrontierStepResult.Completed) break;
        }
        assertThat(turn.outcome()).isInstanceOf(FrontierStepResult.Completed.class);
        assertThat(fixture.toolCalls).hasValue(1);
        assertThat(fixture.authority.prepares).isZero();
        assertThat(fixture.authority.accepts).isZero();
        assertThat(contextAuthority.loads).isEqualTo(1);
        assertThat(fixture.model.requests()).hasSize(2);
        assertThat(fixture.store.receipts.keySet()).noneMatch(key -> key.contains("/child-collect-"));
        assertThat(effects).contains("tool", "contextLoad").doesNotContain("childCollectPrepare", "childLoad");
    }
}
