package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.ProviderContinuation;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.producthost.context.ToolResultCompactionProjector;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class ProductRequestShapeIdentityTest {
    @Test
    void changedUtf16TextCannotReuseAnEarlierProviderCalibration() throws Exception {
        var ledger = new ProductProviderTelemetry();
        var model = observedModel(ledger);
        var original = AgentMessage.user(MessageId.of("user"), String.valueOf((char) 0xD800));
        var changed = AgentMessage.user(original.id(), "?");
        observe(model, original);
        var originalDigest = ledger.evidenceData().get("latestContextManifestDigest");
        assertEquals(100, ledger.estimateTaskInputTokens(List.of(original)));

        assertEquals(ToolResultCompactionProjector.estimatedProviderTokens(List.of(changed)),
                ledger.estimateTaskInputTokens(List.of(changed)),
                "Changed exact history must use local estimation instead of an unrelated Provider measurement");
        observe(model, changed);

        assertEquals(1, ledger.snapshot().requestShapeChanges());
        assertNotEquals(originalDigest, ledger.evidenceData().get("latestContextManifestDigest"));
    }

    @Test
    void distinctUnpairedContinuationPayloadsRemainDistinctHistory() throws Exception {
        var ledger = new ProductProviderTelemetry();
        var model = observedModel(ledger);
        var original = continuation(String.valueOf((char) 0xD800));
        var changed = continuation(String.valueOf((char) 0xDC00));
        observe(model, original);
        var originalDigest = ledger.evidenceData().get("latestContextManifestDigest");

        observe(model, changed);

        assertEquals(1, ledger.snapshot().requestShapeChanges());
        assertNotEquals(originalDigest, ledger.evidenceData().get("latestContextManifestDigest"));
    }

    @Test
    void equalUnicodeContentRetainsItsExactCalibrationAcrossMessageInstances() throws Exception {
        var ledger = new ProductProviderTelemetry();
        var model = observedModel(ledger);
        String text = "prefix " + Character.toString(0x1F600);
        var original = AgentMessage.user(MessageId.of("user"), text);
        var same = AgentMessage.user(original.id(), new String(text));
        observe(model, original);
        var originalDigest = ledger.evidenceData().get("latestContextManifestDigest");

        assertEquals(100, ledger.estimateTaskInputTokens(List.of(same)));
        observe(model, same);

        assertEquals(0, ledger.snapshot().requestShapeChanges());
        assertEquals(1, ledger.snapshot().appendOnlyRequestTransitions());
        assertEquals(originalDigest, ledger.evidenceData().get("latestContextManifestDigest"));
    }

    private static AgentMessage continuation(String payload) {
        return AgentMessage.assistantWithContinuation(MessageId.of("assistant"), "working", List.of(),
                new ProviderContinuation("fixture", Optional.of("model"), "continuation-v1", payload));
    }

    private static AgentModel observedModel(ProductProviderTelemetry ledger) {
        return new ProductProviderTelemetryModel(new AgentModel() {
            @Override
            public String id() {
                return "fixture";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return CompletableFuture.completedFuture(new ModelResponse(
                        AgentMessage.assistant(MessageId.of("answer"), "done", List.of()), Optional.of("response"),
                        ModelResponseStatus.COMPLETE, "stop", ModelUsage.tokens(100, 0), Map.of()));
            }
        }, ProductProviderUsageNormalizer.totalsOnly(), ledger);
    }

    private static void observe(AgentModel model, AgentMessage message) throws Exception {
        model.generate(new ModelRequest(List.of(message), List.of(), Map.of()),
                new ModelCallContext(RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(10), () -> false),
                ignored -> {}).toCompletableFuture().get(2, TimeUnit.SECONDS);
    }
}
