package io.github.ohyusu.longo.producthost.provider;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.stream.IntStream;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.tool.ToolCall;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class ProductRequestShapeTelemetryTest {
    @Test
    void distinguishesInitialAppendOnlyAndRewrittenHistoryWithoutExposingContent() {
        ProductRequestShapeTelemetry telemetry = new ProductRequestShapeTelemetry();
        AgentMessage system = AgentMessage.system(MessageId.of("system"), "stable instructions");
        AgentMessage user = AgentMessage.user(MessageId.of("user"), "private request");

        ProductRequestShapeTelemetry.Observation initial = telemetry.observe(request(List.of(system, user)));
        ProductRequestShapeTelemetry.Observation appended = telemetry.observe(
                request(List.of(system, user,
                        AgentMessage.assistant(MessageId.of("assistant"), "private answer", List.of()))));
        ProductRequestShapeTelemetry.Observation rewritten = telemetry.observe(
                request(List.of(AgentMessage.system(MessageId.of("system"), "changed instructions"), user)));

        assertThat(initial.state()).isEqualTo(ProductRequestShapeTelemetry.State.INITIAL);
        assertThat(initial.contextManifest()).satisfies(manifest -> {
            assertThat(manifest.digest()).hasSize(64).matches("[0-9a-f]{64}");
            assertThat(manifest.sources()).containsExactly("system-authority", "user-input");
            assertThat(manifest.messages()).isEqualTo(2);
            assertThat(manifest.contextMessages()).isZero();
            assertThat(manifest.projectionTaggedMessages()).isZero();
            assertThat(manifest.toolDefinitions()).isZero();
        });
        assertThat(appended.state()).isEqualTo(ProductRequestShapeTelemetry.State.APPEND_ONLY);
        assertThat(appended.commonPrefixMessages()).isEqualTo(2);
        assertThat(rewritten.state()).isEqualTo(ProductRequestShapeTelemetry.State.CHANGED);
        assertThat(rewritten.reasons()).containsExactly("system", "history_rewrite");
        assertThat(rewritten.toString()).doesNotContain("private request", "private answer", "stable instructions");
        assertThat(initial.contextManifest().toString()).doesNotContain("private request", "stable instructions");
    }

    @Test
    void retainsOnlyBoundedFingerprintsInsteadOfThePreviousProviderRequest() throws ReflectiveOperationException {
        String privatePromptMarker = "private-prompt-83c74a";
        String privatePrompt = privatePromptMarker + "x".repeat(3_000_000);
        String privateContinuation = "private-continuation-57d0b1";
        String privateOption = "private-option-4f2a0c";
        AgentMessage assistant = AgentMessage.assistantWithContinuation(MessageId.of("assistant"), "working",
                List.of(new ToolCall(ToolCallId.of("call"), "read_file", "{\"path\":\"Secret.java\"}")),
                new ProviderContinuation("provider", Optional.of("model"), "continuation-v1", privateContinuation));
        ProductRequestShapeTelemetry telemetry = new ProductRequestShapeTelemetry();
        telemetry.observe(
                new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), privatePrompt), assistant), List.of(),
                        Map.of("private", privateOption)));

        Field previous = ProductRequestShapeTelemetry.class.getDeclaredField("previousByPurpose");
        previous.setAccessible(true);
        Map<?, ?> retainedByPurpose = (Map<?, ?>) previous.get(telemetry);
        Object retained = retainedByPurpose.get(ProductProviderTelemetryModel.DEFAULT_PURPOSE);
        String retainedDescription = retained.toString();

        assertThat(retainedDescription)
            .doesNotContain(privatePromptMarker, privateContinuation, privateOption, "Secret.java")
            .hasSizeLessThan(1_000)
            .matches(".*[0-9a-f]{64}.*");
        assertThat(List.of(retained.getClass().getRecordComponents()))
            .allSatisfy(component -> assertThat(component.getType())
                .isNotEqualTo(AgentMessage.class)
                .isNotEqualTo(ModelRequest.class)
                .isNotEqualTo(ModelTool.class)
                .isNotEqualTo(Map.class));
    }

    @Test
    void treatsPrivateProviderContinuationChangesAsHistoryRewritesWithoutRetainingEitherPayload() {
        ProductRequestShapeTelemetry telemetry = new ProductRequestShapeTelemetry();
        AgentMessage first = AgentMessage.assistantWithContinuation(MessageId.of("assistant"), "working",
                List.of(new ToolCall(ToolCallId.of("call"), "read_file", "{}")),
                new ProviderContinuation("provider", Optional.of("model"), "continuation-v1", "opaque-first"));
        AgentMessage changed = AgentMessage.assistantWithContinuation(MessageId.of("assistant"), "working",
                first.toolCalls(),
                new ProviderContinuation("provider", Optional.of("model"), "continuation-v1", "opaque-second"));

        telemetry.observe(request(List.of(first)));
        ProductRequestShapeTelemetry.Observation observation = telemetry.observe(request(List.of(changed)));

        assertThat(observation.state()).isEqualTo(ProductRequestShapeTelemetry.State.CHANGED);
        assertThat(observation.reasons()).containsExactly("history_rewrite");
    }

    @Test
    void fingerprintsAnAppendOnlyHistoryIncrementallyWithoutStronglyCachingMessages() {
        ProductRequestShapeTelemetry telemetry = new ProductRequestShapeTelemetry();
        List<AgentMessage> original = IntStream
            .range(0, 1_000)
            .mapToObj(index -> AgentMessage.user(MessageId.of("user-" + index), "context-" + index + "x".repeat(1_000)))
            .toList();

        telemetry.observe(request(original));
        List<AgentMessage> appended = new ArrayList<>(original);
        appended.add(AgentMessage.user(MessageId.of("user-appended"), "one new message"));
        ProductRequestShapeTelemetry.Observation observation = telemetry.observe(request(List.copyOf(appended)));

        assertThat(observation.state()).isEqualTo(ProductRequestShapeTelemetry.State.APPEND_ONLY);
        assertThat(observation.commonPrefixMessages()).isEqualTo(1_000);
        assertThat(telemetry.computedMessageFingerprints()).isEqualTo(1_001);
        assertThat(Arrays.stream(ProductRequestShapeTelemetry.class.getDeclaredFields()).map(Field::getType))
            .doesNotContain(AgentMessage.class, ModelRequest.class);
    }

    @Test
    void attributesToolAndOptionShapeChangesIndependently() {
        ProductRequestShapeTelemetry telemetry = new ProductRequestShapeTelemetry();
        ModelRequest first = new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), "task")),
                List.of(new ModelTool("read_file", "Read a file", "{\"type\":\"object\"}")), Map.of("maxTokens", 10));
        ModelRequest second = new ModelRequest(first.messages(),
                List.of(new ModelTool("search", "Search files", "{\"type\":\"object\"}")), Map.of("maxTokens", 20));

        telemetry.observe(first);
        ProductRequestShapeTelemetry.Observation changed = telemetry.observe(second);

        assertThat(changed.reasons()).containsExactly("tools", "options");
        assertThat(changed.commonPrefixMessages()).isEqualTo(1);
    }

    @Test
    void manifestsContextProvenanceAndProjectionTagsWithoutRetainingContextContent() {
        ProductRequestShapeTelemetry telemetry = new ProductRequestShapeTelemetry();
        AgentMessage repository = AgentMessage.context(MessageId.of("repository"), "private repository rules",
                Map.of("harness.provider.id", "repository-instructions", "product.request-shape",
                        "stable-task-prefix-v1"));

        ProductRequestShapeTelemetry.ContextManifest manifest = telemetry
            .observe(
                    request(List.of(AgentMessage.system(MessageId.of("system"), "private system instructions"),
                            repository, AgentMessage.user(MessageId.of("user"), "private task"))))
            .contextManifest();

        assertThat(manifest.sources()).containsExactly("context:repository-instructions", "system-authority",
                "user-input");
        assertThat(manifest.contextMessages()).isEqualTo(1);
        assertThat(manifest.projectionTaggedMessages()).isEqualTo(1);
        assertThat(manifest.toString())
            .doesNotContain("private repository rules", "private task", "private system instructions");
    }

    @Test
    void hashesUnsafeContextSourceLabelsBeforeTheyReachTelemetry() {
        ProductRequestShapeTelemetry telemetry = new ProductRequestShapeTelemetry();
        AgentMessage context = AgentMessage.context(MessageId.of("context"), "private content",
                Map.of("context.kind", "private source,label"));

        ProductRequestShapeTelemetry.ContextManifest manifest =
                telemetry.observe(request(List.of(context))).contextManifest();

        assertThat(manifest.sources()).singleElement().asString().startsWith("context:sha256:").hasSize(79);
        assertThat(manifest.toString()).doesNotContain("private source,label", "private content");
    }

    private static ModelRequest request(List<AgentMessage> messages) {
        return new ModelRequest(messages, List.of(), Map.of());
    }
}
