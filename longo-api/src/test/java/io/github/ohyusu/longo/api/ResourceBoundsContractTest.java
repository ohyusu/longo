package io.github.ohyusu.longo.api;

import org.junit.jupiter.api.Timeout;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.EffectKind;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.AbstractList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ResourceBoundsContractTest {
    @Test
    void runBudgetRejectsConfigurationThatWouldMakeLocalStateUnbounded() {
        assertThatThrownBy(() -> RunLimits.builder().maxProviderTurns(4_097).build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("maxProviderTurns");
        assertThatThrownBy(() -> RunLimits.builder().maxDuration(Duration.ofDays(8)).build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("maxDuration");
        assertThatThrownBy(() -> RunLimits.builder().maxCost(new BigDecimal("0.0000000000000000001")).build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("maxCost");
    }

    @Test
    void providerMessagesHaveAHardToolCallShapeLimit() {
        ToolCall call = new ToolCall(ToolCallId.of("call_1"), "lookup", "{}");

        assertThatThrownBy(() -> AgentMessage.assistant(MessageId.of("message_1"), "", Collections.nCopies(4_097, call)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("at most 4096 calls");
    }

    @Test
    void oneRequestCannotBypassInputBoundsWithAnUnboundedList() {
        AgentMessage message = AgentMessage.user(MessageId.of("message_1"), "hello");

        assertThatThrownBy(() -> new AgentRequest(Collections.nCopies(4_097, message), Map.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("at most 4096 messages");
    }

    @Test
    void oneAgentDefinitionCannotExposeAnUnboundedToolList() {
        Tool tool = Tool
            .builder("lookup")
            .description("Look up an order")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success("unused"))
            .build();

        assertThatThrownBy(() -> Agent
            .builder()
            .id("oversized-agent")
            .instructions("Use tools")
            .model(toolCallingModel())
            .tools(Collections.nCopies(4_097, tool))
            .build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("at most 4096 tools");
    }

    @Test
    void requestMessageLimitIsCheckedBeforeReadingOrCopyingTheList() {
        assertThatThrownBy(() -> new AgentRequest(unreadableList(Integer.MAX_VALUE), Map.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("at most 4096 messages");
    }

    @Test
    void messageContentLimitIsCheckedBeforeReadingOrCopyingTheList() {
        assertThatThrownBy(() -> AgentMessage.user(MessageId.of("oversized-content"),
                unreadableList(Integer.MAX_VALUE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("at most 256 parts");
    }

    @Test
    void messageToolCallLimitIsCheckedBeforeReadingOrCopyingTheList() {
        assertThatThrownBy(() -> AgentMessage.assistant(MessageId.of("oversized-calls"), "",
                unreadableList(Integer.MAX_VALUE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("at most 4096 calls");
    }

    @Test
    void agentToolLimitIsCheckedBeforeReadingOrCopyingTheCollection() {
        assertThatThrownBy(() -> Agent.builder().tools(unreadableList(Integer.MAX_VALUE)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("at most 4096 tools");
    }

    @Test
    void agentToolCollectionsAreCheckedAgainstRemainingCapacityBeforeCopying() {
        Tool existing = Tool.builder("existing")
            .description("Existing tool")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success("unused"))
            .build();
        Agent.Builder builder = Agent.builder().tool(existing);

        assertThatThrownBy(() -> builder.tools(unreadableList(4_096)))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("at most 4096 tools");
    }

    @Test
    @Timeout(15)
    void requestMessageLimitStillChecksTheImmutableSnapshot() throws Exception {
        CountDownLatch copyingStarted = new CountDownLatch(1);
        CountDownLatch copyAllowed = new CountDownLatch(1);
        List<AgentMessage> messages = new CopyOnWriteArrayList<>() {
            @Override
            public Object[] toArray() {
                copyingStarted.countDown();
                try {
                    if (!copyAllowed.await(5, TimeUnit.SECONDS)) {
                        throw new AssertionError("Test did not release the immutable copy");
                    }
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(failure);
                }
                return super.toArray();
            }
        };
        AgentMessage message = AgentMessage.user(MessageId.of("growing-list"), "hello");
        messages.add(message);
        FutureTask<AgentRequest> construction = new FutureTask<>(() -> new AgentRequest(messages, Map.of()));
        Thread thread = new Thread(construction, "request-snapshot-boundary");
        thread.start();
        try {
            assertThat(copyingStarted.await(5, TimeUnit.SECONDS)).isTrue();
            messages.addAll(Collections.nCopies(4_096, message));
            copyAllowed.countDown();

            assertThatThrownBy(() -> construction.get(5, TimeUnit.SECONDS))
                .isInstanceOf(ExecutionException.class)
                .hasCauseInstanceOf(IllegalArgumentException.class)
                .hasRootCauseMessage("Agent request must contain at most 4096 messages");
        } finally {
            copyAllowed.countDown();
            thread.interrupt();
            thread.join(2_000);
            assertThat(thread.isAlive()).isFalse();
        }
    }

    private static <T> List<T> unreadableList(int size) {
        return new AbstractList<>() {
            @Override
            public int size() {
                return size;
            }

            @Override
            public T get(int index) {
                throw new AssertionError("Oversized input must be rejected before reading elements");
            }

            @Override
            public Object[] toArray() {
                throw new AssertionError("Oversized input must be rejected before allocating an array");
            }

            @Override
            public <A> A[] toArray(A[] target) {
                throw new AssertionError("Oversized input must be rejected before copying");
            }
        };
    }

    private static AgentModel toolCallingModel() {
        return new AgentModel() {
            @Override
            public String id() {
                return "tool-model";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return CompletableFuture.failedFuture(new AssertionError("model must not run"));
            }
        };
    }
}
