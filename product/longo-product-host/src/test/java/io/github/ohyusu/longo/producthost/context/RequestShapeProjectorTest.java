package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class RequestShapeProjectorTest {
    private final RequestShapeProjector projection =
            new RequestShapeProjector(RequestShapeProjector.Mode.STABLE_TASK_PREFIX);

    @Test
    void keepsImmutableTaskContextAsAnExactPrefixAcrossToolSteps() {
        AgentMessage system = AgentMessage.system(MessageId.of("system"), "system");
        AgentMessage user = AgentMessage.user(MessageId.of("user"), "fix it");
        AgentMessage environment = context("hctx_turn-1_0", "workspace-execution-environment", "env-v1");
        AgentMessage instructions = context("hctx_turn-1_1", "repository-instructions", "rules-v1");
        List<AgentMessage> first = transform(List.of(system, user, environment, instructions));

        List<AgentMessage> secondCanonical = new ArrayList<>(List.of(system, user));
        secondCanonical.add(AgentMessage.assistant(MessageId.of("assistant"), "checking", List.of()));
        secondCanonical.add(AgentMessage.user(MessageId.of("tool-fact"), "tool result"));
        secondCanonical.add(context("hctx_turn-1_0", "workspace-execution-environment", "env-v1"));
        secondCanonical.add(context("hctx_turn-1_1", "repository-instructions", "rules-v1"));
        List<AgentMessage> second = transform(secondCanonical);

        assertThat(first)
            .extracting(AgentMessage::role)
            .containsExactly(MessageRole.SYSTEM, MessageRole.CONTEXT, MessageRole.CONTEXT, MessageRole.USER);
        assertThat(second.subList(0, first.size())).isEqualTo(first);
        assertThat(first.get(1).id().value()).startsWith("pctx_");
        assertThat(first.get(1).metadata()).containsEntry("product.request-shape", "stable-task-prefix-v1");
    }

    @Test
    void leavesDynamicContextAtTheRequestTail() {
        AgentMessage dynamic = context("dynamic", "product-recovery-boundary", "recover safely");

        List<AgentMessage> effective = transform(List.of(AgentMessage.system(MessageId.of("system"), "system"),
                AgentMessage.user(MessageId.of("user"), "continue"),
                context("stable", "workspace-execution-environment", "env"), dynamic));

        assertThat(effective.get(1).metadata()).containsEntry("harness.provider.id", "workspace-execution-environment");
        assertThat(effective.get(effective.size() - 1)).isSameAs(dynamic);
    }

    @Test
    void canonicalArmIsAnIdentityProjection() {
        RequestShapeProjector canonical = new RequestShapeProjector(RequestShapeProjector.Mode.CANONICAL);
        List<AgentMessage> messages = List.of(AgentMessage.user(MessageId.of("user"), "hello"));

        assertThat(canonical.project(messages, context()).toCompletableFuture().join()).isSameAs(messages);
    }

    private List<AgentMessage> transform(List<AgentMessage> messages) {
        return projection.project(messages, context()).toCompletableFuture().join();
    }

    private static AgentMessage context(String id, String provider, String text) {
        return AgentMessage.context(MessageId.of(id), text,
                Map.of("harness.provider.id", provider, "harness.provider.revision", "1-digest"));
    }

    private static HarnessStepContext context() {
        return HarnessStepContext
            .builder(AgentId.of("agent"), RunId.of("run"), TurnId.of("turn"), Instant.parse("2026-08-24T00:00:00Z"))
            .build();
    }
}
