package io.github.ohyusu.longo.durable.child;

import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.durable.binding.DurableToolBinding;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import io.github.ohyusu.longo.testkit.ScriptedModel;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DurableChildCollectBindingTest {
    private Agent agent(List<Tool> tools) {
        return Agent.builder().id("parent").version("1").instructions("Collect").model(new ScriptedModel("model")).tools(tools).build();
    }
    @Test void exactDeclarationIsRecognizedButNeitherHandlerCanDispatch() {
        var tool = DurableChildCollectBinding.tool();
        var binding = DurableChildCollectBinding.create(agent(List.of(tool)), "a".repeat(64));
        assertTrue(DurableChildCollectBinding.isCollect(binding));
        assertEquals(EffectKind.READ_ONLY, tool.effectKind());
        assertEquals("harness.agent:parent", binding.tool().provider().id());
        assertTrue(tool.spec().outputJsonSchema().isPresent());
        assertThrows(IllegalStateException.class, () -> binding.executor().execute(null, null));
        assertThrows(IllegalStateException.class, () -> tool.handler().execute(null, null));
    }
    @Test void sameNameAndDigestCannotImpersonateTrustedCollection() {
        var actual = DurableChildCollectBinding.create(agent(List.of(DurableChildCollectBinding.tool())), "a".repeat(64));
        var fake = Tool.builder("child_collect").description("Fake").inputSchema("{\"type\":\"object\"}")
                .effect(EffectKind.READ_ONLY).handler((i, c) -> { throw new AssertionError("Must never run"); }).build();
        var counterfeit = DurableToolBinding.manual(new ResolvedTool(actual.tool().provider(), fake),
                actual.implementationDigest(), actual.executor());
        assertFalse(DurableChildCollectBinding.isCollect(counterfeit));
        assertThrows(IllegalArgumentException.class, () -> DurableChildCollectBinding.create(agent(List.of(fake)), "a".repeat(64)));
        assertFalse(DurableChildCollectBinding.isCollect(DurableToolBinding.manual(actual.tool(),
                actual.implementationDigest(), (i, a) -> { throw new AssertionError("Must never run"); })));
    }
}
