package io.github.ohyusu.longo.testkit;

import static org.assertj.core.api.Assertions.assertThat;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.event.AgentEvent;
import io.github.ohyusu.longo.api.event.AgentEventCodes;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.AgentRunners;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/**
 * Runs the real owned loop with deterministic providers; expected hashes are independent fixed resources.
 */
class ContentAuditDigestV2EventContractTest {
    private static final String VERSION = "compileflow.message-content.v2";
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-10-24T00:00:00Z"), ZoneOffset.UTC);
    private static final Properties GOLDEN = load();

    @Test
    void auditsTheCompleteMalformedResponseOnceWithoutConfusingPreviewOrUsageKnowledge() {
        String exact = "prefix:" + new String(new char[] {(char) 0xd800, (char) 0xd83d, (char) 0xde00}) + ":final";
        AgentMessage answer = AgentMessage.assistant(MessageId.of("audit-orphan"), exact, List.of());
        ModelUsage usage = ModelUsage.tokens(7, 11);
        ScriptedModel model = new ScriptedModel("audit-model")
            .enqueue(response(answer, usage), List.of(new ModelStreamEvent.OutputTextDelta("prefix:")));

        Observation observed = run(agent(model).build(), request(RunLimits.defaults()));

        assertThat(observed.result().termination()).isEqualTo(RunTermination.COMPLETED);
        assertThat(observed.result().text()).isEqualTo(exact);
        assertThat(observed.result().usage()).isEqualTo(usage);
        assertThat(model.requests()).hasSize(1);
        assertThat(model.remainingSteps()).isZero();
        assertThat(accepted(observed)).hasSize(1);
        AgentEvent audit = assertAudit(observed, 0, "event-orphan");
        assertThat(audit.attributes().get("contentSha256")).isNotEqualTo(GOLDEN.getProperty("event-preview.sha256"));
        assertThat(audit.attributes())
            .containsEntry("inputTokens", "7")
            .containsEntry("outputTokens", "11")
            .containsEntry("inputTokensReported", "true")
            .containsEntry("outputTokensReported", "true")
            .containsEntry("costReported", "false")
            .containsEntry("usageComplete", "false")
            .containsEntry("responseStatus", "COMPLETE")
            .containsEntry("finishReason", "stop");
        assertThat(audit.attributes().values()).doesNotContain(exact, "prefix:");
        assertThat(observed.events())
            .extracting(AgentEvent::code)
            .containsSubsequence(AgentEventCodes.MODEL_DELTA, AgentEventCodes.MODEL_RESPONSE_OBSERVED,
                    AgentEventCodes.RUN_COMPLETED)
            .doesNotContain(AgentEventCodes.MODEL_OUTCOME_UNKNOWN);
    }

    @Test
    void preservesResourcesAcrossExactlyTwoModelTurnsAndOneToolInvocation() {
        ToolCall call = new ToolCall(ToolCallId.of("audit-call"), "inspect", "{}");
        List<MessageContent> content = List.of(MessageContent.text(
                        "analysis:" + new String(new char[] {(char) 0xd800})),
                MessageContent.resource(ResourceDescriptor.embedded("application/octet-stream",
                        new byte[] {0, (byte) 255, 1}, Optional.of("source.bin"))),
                MessageContent.resource(
                        new ResourceDescriptor.ProviderOwned("p" + new String(new char[] {(char) 0xd800}),
                                "r" + new String(new char[] {(char) 0xdc00}), "application/octet-stream",
                                Optional.empty())));
        AgentMessage resourceTurn = AgentMessage.assistant(MessageId.of("audit-resources"), content, List.of(call));
        AgentMessage finalTurn = AgentMessage.assistant(MessageId.of("audit-final"), "done", List.of());
        ScriptedModel model = new ScriptedModel("audit-tool-model")
            .enqueue(response(resourceTurn, ModelUsage.tokens(2, 3)))
            .enqueue(response(finalTurn, ModelUsage.tokens(5, 7)));
        ScriptedTool tool =
                new ScriptedTool("inspect", "Inspect", "{}", EffectKind.READ_ONLY).enqueue(ToolResult.success("ok"));

        Observation observed = run(agent(model).tool(tool.tool()).build(), request(RunLimits.defaults()));

        assertThat(observed.result().termination()).isEqualTo(RunTermination.COMPLETED);
        assertThat(observed.result().text()).isEqualTo("done");
        assertThat(model.requests()).hasSize(2);
        assertThat(tool.invocations()).hasSize(1);
        assertThat(model.requests().get(1).messages()).contains(resourceTurn);
        assertThat(observed.result().usage()).isEqualTo(ModelUsage.tokens(7, 10));
        assertThat(accepted(observed)).hasSize(2);
        AgentEvent first = assertAudit(observed, 0, "event-tool");
        assertAudit(observed, 1, "event-final");
        assertThat(first.attributes()).containsEntry("toolCalls", "1");
        assertThat(first.attributes().values()).doesNotContain("source.bin", "AP8B");
        assertThat(observed.events()).extracting(AgentEvent::code).doesNotContain(AgentEventCodes.MODEL_OUTCOME_UNKNOWN);
    }

    @Test
    void retainsTheKnownResourceFinalRejectionAfterTheAcceptedAudit() {
        ResourceDescriptor.Reference reference = new ResourceDescriptor.Reference(URI.create(
                        "https://example.invalid/private-marker"), "image/png", Optional.empty(),
                Optional.of("private-name"));
        AgentMessage response = AgentMessage.assistant(MessageId.of("audit-resource-final"),
                List.of(MessageContent.resource(reference)), List.of());
        ScriptedModel model =
                new ScriptedModel("audit-final-model").enqueue(response(response, ModelUsage.tokens(3, 4)));

        Observation observed = run(agent(model).build(), request(RunLimits.defaults()));

        assertThat(model.requests()).hasSize(1);
        assertThat(observed.result().termination()).isEqualTo(RunTermination.MODEL_FAILURE);
        assertThat(observed.result().terminalFailure().orElseThrow().reasonCode()).isEqualTo(
                "model.final-output-non-text");
        assertThat(observed.result().messages()).doesNotContain(response);
        assertThat(observed.result().usage()).isEqualTo(ModelUsage.tokens(3, 4));
        assertThat(accepted(observed)).hasSize(1);
        AgentEvent audit = assertAudit(observed, 0, "event-resource-final");
        assertThat(audit.attributes().values()).doesNotContain("https://example.invalid/private-marker", "private-name");
        assertThat(observed.events())
            .extracting(AgentEvent::code)
            .containsSubsequence(AgentEventCodes.MODEL_RESPONSE_OBSERVED, AgentEventCodes.MODEL_OUTPUT_INVALID,
                    AgentEventCodes.RUN_FAILED)
            .doesNotContain(AgentEventCodes.MODEL_OUTCOME_UNKNOWN);
    }

    @Test
    void keepsUsageAndOneProviderCallWhenTheObservedOutputExceedsTheRunBudget() {
        String exact = "b".repeat(256) + new String(new char[] {(char) 0xd801});
        AgentMessage answer = AgentMessage.assistant(MessageId.of("audit-budget"), exact, List.of());
        ScriptedModel model =
                new ScriptedModel("audit-budget-model").enqueue(response(answer, ModelUsage.tokens(7, 11)));
        RunLimits limits = RunLimits.builder().maxOutputCharacters(128).build();

        Observation observed = run(agent(model).build(), request(limits));

        assertThat(model.requests()).hasSize(1);
        assertThat(observed.result().termination()).isEqualTo(RunTermination.LIMIT_REACHED);
        assertThat(observed.result().terminalFailure().orElseThrow().reasonCode()).isEqualTo("budget.output-characters");
        assertThat(observed.result().usage()).isEqualTo(ModelUsage.tokens(7, 11));
        assertThat(observed.result().messages()).doesNotContain(answer);
        assertThat(accepted(observed)).hasSize(1);
        assertAudit(observed, 0, "event-budget");
        assertThat(observed.events()).extracting(AgentEvent::code).doesNotContain(AgentEventCodes.MODEL_OUTCOME_UNKNOWN);
    }

    private static Agent.Builder agent(ScriptedModel model) {
        return Agent.builder().id("audit-agent").version("1.0.0").instructions("Audit test").model(model);
    }

    private static AgentRequest request(RunLimits limits) {
        return new AgentRequest(List.of(AgentMessage.user(MessageId.of("audit-user"), "answer")), Map.of(), limits);
    }

    private static ModelResponse response(AgentMessage message, ModelUsage usage) {
        return new ModelResponse(message, Optional.empty(), ModelResponseStatus.COMPLETE, "stop", usage, Map.of());
    }

    private static Observation run(Agent definition, AgentRequest request) {
        try (AgentRunner runner = AgentRunners.create(AgentRunnerOptions
            .builder()
            .clock(CLOCK)
            .idGenerator(new DeterministicExecutionIdGenerator())
            .build())) {
            AgentRunHandle handle = runner.start(definition, request);
            AgentResult result = handle.await();
            EventProbe probe = new EventProbe();
            handle.events().subscribe(probe);
            probe.await(Duration.ofSeconds(2));
            return new Observation(result, probe.events());
        }
    }

    private static List<AgentEvent> accepted(Observation observed) {
        return observed
            .events()
            .stream()
            .filter(event -> event.code().equals(AgentEventCodes.MODEL_RESPONSE_OBSERVED))
            .toList();
    }

    private static AgentEvent assertAudit(Observation observed, int index, String id) {
        AgentEvent event = accepted(observed).get(index);
        assertThat(event.schemaVersion()).isEqualTo(2);
        assertThat(event.code().value()).isEqualTo("model.response-observed");
        assertThat(event.attributes())
            .containsEntry("contentDigestVersion", VERSION)
            .containsEntry("contentSha256", GOLDEN.getProperty(id + ".sha256"))
            .containsEntry("contentParts", GOLDEN.getProperty(id + ".parts"))
            .containsEntry("textCharacters", GOLDEN.getProperty(id + ".textUnits"))
            .containsEntry("resourceCount", GOLDEN.getProperty(id + ".resources"))
            .doesNotContainKeys("textSha256", "text", "uri", "data");
        return event;
    }

    private static Properties load() {
        Properties values = new Properties();
        try (InputStream source =
                ContentAuditDigestV2EventContractTest.class.getResourceAsStream("/audit-content-v2/events.properties")) {
            if (source == null) {
                throw new AssertionError("Missing independent event golden");
            }
            values.load(source);
            return values;
        } catch (IOException failure) {
            throw new AssertionError("Could not load independent event golden", failure);
        }
    }

    private record Observation(AgentResult result, List<AgentEvent> events) {}
}
