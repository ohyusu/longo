package io.github.ohyusu.longo.durable.child;

import io.github.ohyusu.longo.durable.runtime.DurableManagedProcess;
import io.github.ohyusu.longo.durable.runtime.DurableManagedWaitDescriptionProvider;
import io.github.ohyusu.longo.durable.admission.DurableAgentWaitDescriptionProvider;
import io.github.ohyusu.longo.durable.context.DurableContextContinuation;
import io.github.ohyusu.longo.durable.protocol.DurableAgentProcess;
import com.alibaba.compileflow.common.extension.ExtensionManager;
import com.alibaba.compileflow.durable.spi.wait.DurableWaitDescriptionContext;
import com.alibaba.compileflow.durable.spi.wait.DurableWaitDescriptionProvider;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** Real service declaration and pure detached-state descriptions; no evidence authority exists here. */
class DurableManagedWaitExtensionTest {
    private static final String RUN = UUID.randomUUID().toString(), FRAME = "e".repeat(64);
    private static final Instant DEADLINE = Instant.parse("2026-11-05T00:01:23.456Z");
    private final DurableManagedWaitDescriptionProvider provider = new DurableManagedWaitDescriptionProvider();

    @Test void oneDeclaredAggregateIsManagerOwnedAndNeverDiscoversItsPrivateHelpers() {
        try (var manager = new ExtensionManager(getClass().getClassLoader())) {
            var declarations = manager.getExtensions(DurableWaitDescriptionProvider.EXT_CODE, DurableWaitDescriptionProvider.class);
            assertThat(declarations).singleElement().isInstanceOf(DurableManagedWaitDescriptionProvider.class);
            assertThat(manager.getExtensions(DurableWaitDescriptionProvider.EXT_CODE, DurableWaitDescriptionProvider.class))
                    .containsExactlyElementsOf(declarations);
        }
    }

    @Test void supportCoversExactlyTheBundledWaitNodesAndNeverClaimsAnotherProcess() {
        String approval = DurableAgentWaitDescriptionProvider.TOOL_APPROVAL_NODE;
        String question = DurableAgentWaitDescriptionProvider.USER_QUESTION_NODE;
        Map<String, Set<String>> nodes = Map.of(
                DurableAgentProcess.DEFINITION.code(), Set.of(approval, question),
                DurableManagedProcess.DEFINITION.code(), Set.of(approval, question, DurableManagedProcess.CONTEXT_WAIT_NODE,
                        DurableManagedProcess.CHILD_WAIT_NODE, DurableManagedProcess.COLLECT_WAIT_NODE));
        for (var process : nodes.entrySet()) {
            for (String node : process.getValue()) assertThat(provider.support(context(process.getKey(), node, Map.of()))).isTrue();
            assertThat(provider.support(context(process.getKey(), "unknownWait", Map.of()))).isFalse();
        }
        assertThat(provider.support(context("somebody-elses-process", approval, Map.of()))).isFalse();
        assertThat(provider.support(context(DurableAgentProcess.DEFINITION.code(), DurableManagedProcess.CHILD_WAIT_NODE, Map.of()))).isFalse();
    }

    @Test void originalTypedStateProvidesExactDeadlinesWithoutAnyEvidenceStore() throws Exception {
        // FRAME is intentionally not retained anywhere: a callback that tries to resolve it cannot succeed.
        for (String code : List.of(DurableManagedProcess.DEFINITION.code())) {
            var state = Map.<String,Object>of("contextController", new DurableContextContinuation(RUN,FRAME,"WAIT",RUN),
                    "contextDeadline", DEADLINE);
            assertThat(provider.describeWait(context(code, DurableManagedProcess.CONTEXT_WAIT_NODE, state)))
                    .containsEntry("runId", RUN).containsEntry("controllerFrameRef", FRAME)
                    .containsEntry("deadline", DEADLINE.toString());
        }
        var state = Map.<String,Object>of("childController", new DurableChildContinuation(RUN,FRAME,"WAIT",RUN),
                "childDeadline", DEADLINE);
        assertThat(provider.describeWait(context(DurableManagedProcess.DEFINITION.code(), DurableManagedProcess.CHILD_WAIT_NODE, state)))
                .containsEntry("runId", RUN).containsEntry("controllerFrameRef", FRAME)
                .containsEntry("deadline", DEADLINE.toString());
    }

    @Test void supportedWaitRejectsMissingWrongOrNonMillisecondDeadlineAndNeverBorrowsAnotherBranch() {
        for (boolean child : List.of(false, true)) {
            String key = child ? "childDeadline" : "contextDeadline";
            String node = child ? DurableManagedProcess.CHILD_WAIT_NODE : DurableManagedProcess.CONTEXT_WAIT_NODE;
            var state = new HashMap<String,Object>();
            state.put(child ? "childController" : "contextController", child
                    ? new DurableChildContinuation(RUN,FRAME,"WAIT",RUN) : new DurableContextContinuation(RUN,FRAME,"WAIT",RUN));
            state.put(child ? "contextDeadline" : "childDeadline", DEADLINE);
            assertThatThrownBy(() -> provider.describeWait(context(DurableManagedProcess.DEFINITION.code(), node, state)))
                    .isInstanceOf(IllegalStateException.class);
            for (Object invalid : List.of(DEADLINE.toString(), DEADLINE.plusNanos(1))) {
                state.put(key, invalid);
                assertThatThrownBy(() -> provider.describeWait(context(DurableManagedProcess.DEFINITION.code(), node, state)))
                        .isInstanceOf(IllegalStateException.class);
            }
        }
        assertThatThrownBy(() -> provider.describeWait(context(DurableManagedProcess.DEFINITION.code(),
                DurableManagedProcess.CONTEXT_WAIT_NODE, Map.of("contextController", new DurableContextContinuation(RUN,FRAME,"LOAD",null),
                        "contextDeadline", DEADLINE)))).isInstanceOf(IllegalStateException.class);
    }

    private static DurableWaitDescriptionContext context(String process, String node, Map<String,Object> state) {
        return new DurableWaitDescriptionContext(process, "a".repeat(64), node, state, Map.of());
    }
}
