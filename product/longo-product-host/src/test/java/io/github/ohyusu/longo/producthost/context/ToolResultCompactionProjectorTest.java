package io.github.ohyusu.longo.producthost.context;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.assertj.core.api.Assertions.assertThat;

class ToolResultCompactionProjectorTest {
    @Test
    void capacityPressureProjectsOnlyStaleKnownToolResultsAndPreservesPrivateContinuation() {
        ToolResultCompactionProjector projection = new ToolResultCompactionProjector(1_500, 800, 2, 16);
        List<AgentMessage> original = transcript(List.of(new Result("SUCCEEDED", "old-" + "a".repeat(4_000)),
                new Result("FAILED", "middle-" + "b".repeat(500)), new Result("SUCCEEDED", "recent-" + "c".repeat(500)),
                new Result("SUCCEEDED", "newest-" + "d".repeat(500))));

        List<AgentMessage> effective = transform(projection, original);

        assertThat(effective).hasSize(original.size());
        assertThat(effective.get(2).toolResultPayload().orElseThrow().requireTextOnly())
            .contains("projected prior tool result")
            .contains("tool=read_file")
            .contains("original_sha256=")
            .contains("head_preview:")
            .contains("tail_preview:");
        assertThat(effective.get(2).toolResultPayload().orElseThrow().structuredJson()).isEmpty();
        assertThat(effective.get(4).toolResultPayload().orElseThrow().requireTextOnly())
            .contains("projected prior tool result");
        assertThat(effective.get(6)).isSameAs(original.get(6));
        assertThat(effective.get(8)).isSameAs(original.get(8));
        assertThat(effective.get(1).providerContinuation()).isEqualTo(original.get(1).providerContinuation());
        assertThat(original.get(2).toolResultPayload().orElseThrow().structuredJson()).isPresent();
        assertThat(original.get(2).toolResultPayload().orElseThrow().requireTextOnly())
            .doesNotContain("projected prior tool result");
        assertThat(original.get(4).toolResultPayload().orElseThrow().requireTextOnly())
            .doesNotContain("projected prior tool result");
    }

    @Test
    void leavesSmallTranscriptsUnchanged() {
        ToolResultCompactionProjector projection = new ToolResultCompactionProjector(10_000, 8_000, 2, 16);
        List<AgentMessage> original = transcript(List.of(new Result("SUCCEEDED", "small")));

        assertThat(transform(projection, original)).isSameAs(original);
    }

    @Test
    void providerCalibratedPressureBothPreventsPrematureProjectionAndClosesUnderestimation() {
        List<AgentMessage> original = transcript(List.of(new Result("SUCCEEDED", "old-" + "a".repeat(4_000)),
                new Result("SUCCEEDED", "recent-" + "b".repeat(500)),
                new Result("SUCCEEDED", "newest-" + "c".repeat(500))));

        ToolResultCompactionProjector belowProviderThreshold =
                new ToolResultCompactionProjector(1_500, 800, 2, 16, ignored -> 1_400);
        ToolResultCompactionProjector aboveProviderThreshold =
                new ToolResultCompactionProjector(1_500, 800, 2, 16, ignored -> 2_000);

        assertThat(transform(belowProviderThreshold, original)).isSameAs(original);
        assertThat(transform(aboveProviderThreshold, original)
            .get(2)
            .toolResultPayload()
            .orElseThrow()
            .requireTextOnly())
            .contains("projected prior tool result");
    }

    @Test
    void capacityUsesTokensRatherThanTreatingAsciiBytesAsTokens() {
        List<AgentMessage> original = transcript(List.of(new Result("SUCCEEDED", "a".repeat(4_000))));

        long bytes = ToolResultCompactionProjector.estimatedProviderBytes(original);
        long tokens = ToolResultCompactionProjector.estimatedProviderTokens(original);

        assertThat(tokens).isGreaterThanOrEqualTo(1_000).isLessThan(bytes / 2);
        assertThat(transform(new ToolResultCompactionProjector(2_000, 1_500, 1, 16), original)).isSameAs(original);
    }

    @Test
    void cjkEstimateRetainsAtLeastOneTokenPerCodePoint() {
        List<AgentMessage> original = transcript(List.of(new Result("SUCCEEDED", "修复订单服务".repeat(500))));

        assertThat(ToolResultCompactionProjector.estimatedProviderTokens(original)).isGreaterThanOrEqualTo(3_000);
    }

    @Test
    void neverProjectsUnknownOutcomes() {
        ToolResultCompactionProjector projection = new ToolResultCompactionProjector(600, 300, 1, 8);
        List<AgentMessage> original = transcript(List.of(new Result("UNKNOWN", "unknown-" + "a".repeat(500)),
                new Result("SUCCEEDED", "recent-" + "b".repeat(500))));

        assertThat(transform(projection, original)).isSameAs(original);
    }

    @Test
    void preservesUnpairedUtf16ResultsWithoutInventingUtf8Evidence() {
        for (String malformed : List.of("\uD800", "\uDC00", "\uD800x")) {
            ToolResultCompactionProjector projection = new ToolResultCompactionProjector(700, 350, 1, 20);
            List<AgentMessage> original = transcript(List.of(
                    new Result("SUCCEEDED", "old-" + "a".repeat(4_000) + malformed),
                    new Result("SUCCEEDED", "recent-" + "b".repeat(500))));

            assertThat(transform(projection, original)).isSameAs(original);
            assertThat(original.get(2).metadata()).doesNotContainKey("context.original-sha256");
            assertThat(original.get(2).toolResultPayload().orElseThrow().requireTextOnly()).endsWith(malformed);
        }
    }

    @Test
    void producesDeterministicUnicodeSafeProjection() {
        ToolResultCompactionProjector projection = new ToolResultCompactionProjector(700, 350, 1, 20);
        List<AgentMessage> original = transcript(List.of(new Result("SUCCEEDED", "前🙂中🙂后".repeat(100)),
                new Result("SUCCEEDED", "recent".repeat(100))));

        List<AgentMessage> first = transform(projection, original);
        List<AgentMessage> second = transform(projection, original);

        assertThat(first).isEqualTo(second);
        assertThat(first.get(2).toolResultPayload().orElseThrow().requireTextOnly())
            .contains("前🙂")
            .contains("🙂后")
            .doesNotContain("�");
    }

    @Test
    void emitsContentFreeProjectionReceiptsWithExactSavingsAndSourceReferences() {
        List<ToolResultCompactionProjector.ProjectionReceipt> receipts = new ArrayList<>();
        ToolResultCompactionProjector projection =
                new ToolResultCompactionProjector(80_000, 8_192, ToolResultCompactionProjector.Mode.CAPACITY,
                        receipts::add);
        List<AgentMessage> original = transcript(List.of(new Result("SUCCEEDED", "large-" + "x".repeat(48_000)),
                new Result("SUCCEEDED", "recent-" + "y".repeat(48_000)),
                new Result("SUCCEEDED", "newest-" + "z".repeat(48_000))));

        List<AgentMessage> effective = transform(projection, original);

        assertThat(receipts)
            .singleElement()
            .satisfies(receipt -> {
                assertThat(receipt.status()).isEqualTo("APPLIED");
                assertThat(receipt.reason()).isEqualTo("CONTEXT_CAPACITY");
                assertThat(receipt.projectedToolResults()).isEqualTo(1);
                assertThat(receipt.inputTokenEstimate()).isGreaterThan(receipt.outputTokenEstimate());
                assertThat(receipt.savedTokenEstimate()).isEqualTo(
                        receipt.inputTokenEstimate() - receipt.outputTokenEstimate());
                assertThat(receipt.inputSha256()).hasSize(64).isNotEqualTo(receipt.outputSha256());
                assertThat(receipt.sourceRefs()).singleElement().asString().contains("tool-call:call-0:sha256:");
                assertThat(receipt.sourceRefsTruncated()).isFalse();
            });
        assertThat(effective).isNotSameAs(original);
        assertThat(receipts.get(0).toString()).doesNotContain("large-").doesNotContain("xxxxxxxx");
    }

    @Test
    void brokenProjectionObserverCannotChangeTheProviderView() {
        ToolResultCompactionProjector projection = new ToolResultCompactionProjector(80_000, 8_192, ToolResultCompactionProjector.Mode.CAPACITY, ignored -> {
            throw new IllegalStateException("observer failed");
        });
        List<AgentMessage> original = transcript(List.of(new Result("SUCCEEDED", "large-" + "x".repeat(48_000)),
                new Result("SUCCEEDED", "recent-" + "y".repeat(48_000)),
                new Result("SUCCEEDED", "newest-" + "z".repeat(48_000))));

        assertThat(transform(projection, original).get(2).toolResultPayload().orElseThrow().requireTextOnly())
            .contains("projected prior tool result");
    }

    @Test
    void budgetAwareModeUsesCumulativeRunUsageBeforeContextCapacity() {
        ToolResultCompactionProjector projection =
                new ToolResultCompactionProjector(1_000_000, 8_192, ToolResultCompactionProjector.Mode.BUDGET_AWARE);
        List<AgentMessage> original = transcript(List.of(new Result("SUCCEEDED", "old-" + "a".repeat(20_000)),
                new Result("SUCCEEDED", "middle-" + "b".repeat(20_000)),
                new Result("SUCCEEDED", "recent-" + "c".repeat(2_000)),
                new Result("SUCCEEDED", "newest-" + "d".repeat(2_000))));
        HarnessStepContext context = HarnessStepContext
            .builder(AgentId.of("test-agent"), RunId.of("projection-run"), TurnId.of("projection-turn"), Instant.MAX)
            .providerTurnNumber(8)
            .conversation(original)
            .cumulativeUsage(ModelUsage.tokens(980_000, 1_000))
            .runLimits(RunLimits.builder().maxProviderTurns(16).maxInputTokens(1_000_000).build())
            .build();

        List<AgentMessage> effective = projection.project(original, context).toCompletableFuture().join();

        assertThat(effective.get(2).toolResultPayload().orElseThrow().requireTextOnly())
            .contains("projected prior tool result");
        assertThat(effective.get(4).toolResultPayload().orElseThrow().requireTextOnly())
            .contains("projected prior tool result");
        assertThat(effective.get(6)).isSameAs(original.get(6));
        assertThat(effective.get(8)).isSameAs(original.get(8));
    }

    private static List<AgentMessage> transform(ToolResultCompactionProjector projection, List<AgentMessage> messages) {
        return projection
            .project(messages,
                    HarnessStepContext
                        .builder(AgentId.of("test-agent"), RunId.of("projection-run"), TurnId.of("projection-turn"),
                                Instant.parse("2026-08-10T00:00:00Z"))
                        .build())
            .toCompletableFuture()
            .join();
    }

    private static List<AgentMessage> transcript(List<Result> results) {
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system(MessageId.of("system"), "system instructions"));
        for (int index = 0; index < results.size(); index++) {
            ToolCallId callId = ToolCallId.of("call-" + index);
            messages.add(AgentMessage.assistantWithContinuation(MessageId.of("assistant-" + index), "",
                    List.of(new ToolCall(callId, "read_file", "{\"path\":\"Main.java\"}")),
                    new ProviderContinuation("deepseek", Optional.of("deepseek-v4-pro"), "deepseek.reasoning-content/1",
                            "reasoning-" + index)));
            Result result = results.get(index);
            ToolResult.Outcome outcome = switch (result.outcome()) {
                case "SUCCEEDED" -> ToolResult.Outcome.SUCCEEDED;
                case "UNKNOWN" -> ToolResult.Outcome.UNKNOWN;
                default -> ToolResult.Outcome.KNOWN_FAILURE;
            };
            messages.add(AgentMessage.toolStructured(MessageId.of("tool-" + index), callId, result.content(),
                    "{\"content\":\"" + result.content() + "\"}",
                    new ToolResultFact("read_file", outcome,
                            outcome == ToolResult.Outcome.UNKNOWN ? ToolResult.Disposition.STOP : ToolResult.Disposition.CONTINUE,
                            outcome == ToolResult.Outcome.SUCCEEDED ? "" : "TEST_FAILURE"), Map.of()));
        }
        return List.copyOf(messages);
    }

    private record Result(String outcome, String content) {}
}
