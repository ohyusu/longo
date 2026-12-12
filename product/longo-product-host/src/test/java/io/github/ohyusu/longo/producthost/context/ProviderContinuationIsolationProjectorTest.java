package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.deepseek.DeepSeekChatCompletionsModel;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;

class ProviderContinuationIsolationProjectorTest {
    private static final String TARGET_MODEL = "deepseek-current";
    private static final String ROUTE = "a".repeat(64);

    @Test
    void omitsIncompatiblePrivateContinuationFromTheEffectivePlainReply() {
        for (ProviderContinuation source : List.of(
                new ProviderContinuation("deepseek", Optional.of("prior-model"),
                        DeepSeekChatCompletionsModel.CONTINUATION_PROTOCOL, "private"),
                new ProviderContinuation("prior-provider", Optional.of(TARGET_MODEL),
                        DeepSeekChatCompletionsModel.CONTINUATION_PROTOCOL, "private"),
                new ProviderContinuation("deepseek", Optional.of(TARGET_MODEL), "prior.protocol", "private"))) {
            AgentMessage original = AgentMessage.builder(MessageId.of("reply"), MessageRole.ASSISTANT)
                .text("Visible answer")
                .metadata(Map.of("origin", "session"))
                .providerContinuation(source)
                .build();

            AgentMessage effective = transform(List.of(original)).get(0);

            assertThat(effective.id()).isEqualTo(original.id());
            assertThat(effective.role()).isEqualTo(original.role());
            assertThat(effective.content()).isEqualTo(original.content());
            assertThat(effective.metadata()).isEqualTo(original.metadata());
            assertThat(effective.toolCalls()).isEmpty();
            assertThat(effective.providerContinuation()).isEmpty();
            assertThat(original.providerContinuation()).contains(source);
        }
    }

    @Test
    void preservesPlainRepliesWithCompatibleOrAbsentContinuation() {
        String protocol = DeepSeekChatCompletionsModel.CONTINUATION_PROTOCOL;
        List<AgentMessage> original = List.of(
                AgentMessage.assistantWithContinuation(MessageId.of("exact"), "Answer", List.of(),
                        new ProviderContinuation("deepseek", Optional.of(TARGET_MODEL), protocol, "exact", Optional.of(ROUTE))),
                AgentMessage.assistant(MessageId.of("plain"), "Answer", List.of()));

        assertThat(transform(original)).isSameAs(original);
    }

    @Test
    void withholdsIncompatiblePrivateContinuationWithoutMutatingSessionFact() {
        ProviderContinuation sourceContinuation = new ProviderContinuation("deepseek", Optional.of("deepseek-prior"),
                DeepSeekChatCompletionsModel.CONTINUATION_PROTOCOL, "PRIVATE_PRIOR_REASONING");
        AgentMessage original = assistant(sourceContinuation);

        List<AgentMessage> effective = transform(List.of(original));

        assertThat(effective).hasSize(1);
        assertThat(effective.get(0)).isNotSameAs(original);
        assertThat(effective.get(0).id()).isEqualTo(original.id());
        assertThat(effective.get(0).toolCalls()).isEqualTo(original.toolCalls());
        assertThat(effective.get(0).metadata()).isEqualTo(original.metadata());
        assertThat(effective.get(0).providerContinuation()).hasValueSatisfying(continuation -> {
            assertThat(continuation.providerId()).isEqualTo("deepseek");
            assertThat(continuation.modelId()).contains(TARGET_MODEL);
            assertThat(continuation.protocol()).isEqualTo(DeepSeekChatCompletionsModel.WITHHELD_CONTINUATION_PROTOCOL);
            assertThat(continuation.payload()).isEmpty();
            assertThat(continuation.routeFingerprint()).contains(ROUTE);
        });
        assertThat(original.providerContinuation()).contains(sourceContinuation);
    }

    @Test
    void sameModelDifferentRouteAndLegacyStateAreWithheldInsteadOfRebound() {
        for (var scope : List.of(Optional.<String>empty(), Optional.of("b".repeat(64)))) {
            var source = new ProviderContinuation("deepseek", Optional.of(TARGET_MODEL),
                    DeepSeekChatCompletionsModel.CONTINUATION_PROTOCOL, "PRIVATE_OLD_ROUTE", scope);
            var original = assistant(source);
            var effective = transform(List.of(original)).get(0);
            assertThat(effective.providerContinuation()).hasValueSatisfying(continuation -> {
                assertThat(continuation.protocol()).isEqualTo(DeepSeekChatCompletionsModel.WITHHELD_CONTINUATION_PROTOCOL);
                assertThat(continuation.routeFingerprint()).contains(ROUTE);
                assertThat(continuation.payload()).isEmpty();
            });
            assertThat(original.providerContinuation()).contains(source);
        }
    }

    @Test
    void suppliesNeutralContinuationForProviderNeutralToolHistory() {
        ToolCall call = new ToolCall(ToolCallId.of("call-neutral"), "read_file", "{}");
        AgentMessage original = AgentMessage
            .builder(MessageId.of("assistant-neutral"), MessageRole.ASSISTANT)
            .text("")
            .toolCalls(List.of(call))
            .build();

        assertThat(transform(List.of(original)).get(0).providerContinuation()).isPresent();
        assertThat(original.providerContinuation()).isEmpty();
    }

    @Test
    void preservesMatchingAndProviderOmittedContinuationExactly() {
        AgentMessage exact = assistant(
                new ProviderContinuation("deepseek", Optional.of(TARGET_MODEL),
                        DeepSeekChatCompletionsModel.CONTINUATION_PROTOCOL, "exact", Optional.of(ROUTE)));
        AgentMessage omitted = assistant(
                new ProviderContinuation("deepseek", Optional.of(TARGET_MODEL),
                        DeepSeekChatCompletionsModel.OMITTED_CONTINUATION_PROTOCOL, "provider-omitted", Optional.of(ROUTE)));
        List<AgentMessage> original = List.of(exact, omitted);

        assertThat(transform(original)).isSameAs(original);
    }

    private static AgentMessage assistant(ProviderContinuation continuation) {
        ToolCall call = new ToolCall(ToolCallId.of("call-profile"), "read_file", "{}");
        return AgentMessage
            .builder(MessageId.of("assistant-profile"), MessageRole.ASSISTANT)
            .text("")
            .toolCalls(List.of(call))
            .providerContinuation(continuation)
            .metadata(Map.of("origin", "session"))
            .build();
    }

    private static List<AgentMessage> transform(List<AgentMessage> messages) {
        return new ProviderContinuationIsolationProjector(TARGET_MODEL, ROUTE)
            .project(messages,
                    HarnessStepContext
                        .builder(AgentId.of("test-agent"), RunId.of("profile-transition-run"),
                                TurnId.of("profile-transition-turn"), Instant.parse("2026-08-10T00:00:00Z"))
                        .build())
            .toCompletableFuture()
            .join();
    }
}
