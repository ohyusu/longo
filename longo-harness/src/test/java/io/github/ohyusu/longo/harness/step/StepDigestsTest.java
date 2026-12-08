package io.github.ohyusu.longo.harness.step;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelAttemptPolicy;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelTool;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.core.model.ModelAttemptEvidence;
import io.github.ohyusu.longo.harness.HarnessRuntimeIdentity;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.context.ResolvedContextItem;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.tool.ResolvedTool;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class StepDigestsTest {
    private static final Instant NOW = Instant.parse("1990-01-01T00:00:00Z");
    private static final ContributionIdentity PROVIDER = ContributionIdentity.of("context", "v1");
    private static final HarnessRuntimeIdentity RUNTIME = new HarnessRuntimeIdentity(1, "0".repeat(64));
    private static final ModelRequest REQUEST = new ModelRequest(List.of(AgentMessage.user(MessageId.of("u"),
                    "same projected request")), List.of(), Map.of());

    @Test
    void metadataCannotImpersonateAdditionalContextProvenance() {
        Map<String, String> metadata = Map.of("0", "v1", "1".repeat(64), "item2", "2", "1999-01-01T00:00:00Z",
                "2000-01-01T00:00:00Z", "context3", "2001", "", "2002", "content3", "2003-01-01T00:00:00Z", "");
        var one = List.of(item("first", "content", metadata));
        var three = List.of(item("first", "content", Map.of()),
                new ResolvedContextItem(new ContributionIdentity("0", "v1", Optional.of("1".repeat(64))),
                        ContextItem
                            .builder("item2", "2", Instant.parse("1999-01-01T00:00:00Z"))
                            .expiresAt(Instant.parse("2000-01-01T00:00:00Z"))
                            .build()),
                new ResolvedContextItem(ContributionIdentity.of("context3", "2001"),
                        ContextItem.builder("2002", "content3", Instant.parse("2003-01-01T00:00:00Z")).build()));
        // A trusted projector may drop non-system Context messages. Even with the same legal
        // provider request, the exact materialized provenance must remain distinguishable.
        assertNotEquals(snapshot(model(), one, List.of(), REQUEST, List.of()).digest(),
                snapshot(model(), three, List.of(), REQUEST, List.of()).digest());
    }

    @Test
    void acceptedUtf16ProvenanceDoesNotCollapseThroughReplacementEncoding() {
        var first = List.of(item("first", "content", Map.of("source", "\ud800")));
        var second = List.of(item("first", "content", Map.of("source", "\ud801")));
        var replacement = List.of(item("first", "content", Map.of("source", "?")));
        assertNotEquals(digest(first), digest(second));
        assertNotEquals(digest(first), digest(replacement));
    }

    @Test
    void mapInsertionOrderIsCanonicalButContextAndDiagnosticOrderRemainExact() {
        var forward = new LinkedHashMap<String, String>();
        forward.put("a", "one");
        forward.put("b", "two");
        var reverse = new LinkedHashMap<String, String>();
        reverse.put("b", "two");
        reverse.put("a", "one");
        assertEquals(digest(List.of(item("first", "content", forward))),
                digest(List.of(item("first", "content", reverse))));

        var first = item("first", "content", Map.of());
        var second = item("second", "content", Map.of());
        assertNotEquals(digest(List.of(first, second)), digest(List.of(second, first)));
        var problem = new StepProblem(PROVIDER, "first", "first omitted contribution");
        var other = new StepProblem(PROVIDER, "second", "second omitted contribution");
        assertNotEquals(snapshot(model(), List.of(), List.of(), REQUEST, List.of(problem, other)).digest(),
                snapshot(model(), List.of(), List.of(), REQUEST, List.of(other, problem)).digest());
    }

    @Test
    void toolCompletionAndOptionalContextEvidenceRemainDistinct() {
        var ordinary = tool(false);
        var completing = tool(true);
        var request = new ModelRequest(REQUEST.messages(), List.of(ModelTool.from(ordinary.tool().spec())), Map.of());
        assertNotEquals(snapshot(model(), List.of(), List.of(ordinary), request, List.of()).digest(),
                snapshot(model(), List.of(), List.of(completing), request, List.of()).digest());

        var original = item("first", "content", Map.of());
        var expiring = new ResolvedContextItem(PROVIDER,
                ContextItem.builder("first", "content", NOW).expiresAt(NOW.plusSeconds(1)).build());
        var attested = new ResolvedContextItem(new ContributionIdentity(PROVIDER.id(), PROVIDER.revision(),
                        Optional.of("1".repeat(64))), original.item());
        assertNotEquals(digest(List.of(original)), digest(List.of(expiring)));
        assertNotEquals(digest(List.of(original)), digest(List.of(attested)));
    }

    @Test
    void frozenAccountingPolicyIsStepProvenanceWithoutReadingAcceptedOutcomes() {
        var ordinary = snapshot(model(), List.of(), List.of(), REQUEST, List.of()).digest();
        var first = snapshot(accounted("policy-v1"), List.of(), List.of(), REQUEST, List.of()).digest();
        var second = snapshot(accounted("policy-v2"), List.of(), List.of(), REQUEST, List.of()).digest();
        assertNotEquals(ordinary, first);
        assertNotEquals(first, second);
    }

    private static ResolvedContextItem item(String id, String content, Map<String, String> metadata) {
        return new ResolvedContextItem(PROVIDER, ContextItem.builder(id, content, NOW).metadata(metadata).build());
    }

    private static String digest(List<ResolvedContextItem> items) {
        return snapshot(model(), items, List.of(), REQUEST, List.of()).digest();
    }

    private static HarnessStepSnapshot snapshot(ResolvedModel model, List<ResolvedContextItem> items,
            List<ResolvedTool> tools, ModelRequest request, List<StepProblem> problems) {
        return new HarnessStepSnapshot(NOW, RUNTIME, model, items, tools, request.messages(), request, problems);
    }

    private static ResolvedTool tool(boolean completesRun) {
        var builder = Tool
            .builder("lookup")
            .description("Look up a value")
            .effect(EffectKind.READ_ONLY)
            .handler((invocation, context) -> {
                throw new AssertionError("Digest must not execute a Tool");
            });
        if (completesRun) {
            builder.completesRun();
        }
        return new ResolvedTool(ContributionIdentity.of("tools", "v1"), builder.build());
    }

    @Test
    void modelExecutionScopeChangesStepIdentityAndRejectsUnscopedEvidence() {
        var first = scopedModel(Optional.of("a".repeat(64)));
        var same = scopedModel(Optional.of("a".repeat(64)));
        var other = scopedModel(Optional.of("b".repeat(64)));
        assertEquals(snapshot(first, List.of(), List.of(), REQUEST, List.of()).digest(),
                snapshot(same, List.of(), List.of(), REQUEST, List.of()).digest());
        assertNotEquals(snapshot(first, List.of(), List.of(), REQUEST, List.of()).digest(),
                snapshot(other, List.of(), List.of(), REQUEST, List.of()).digest());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () ->
                new ResolvedModel(first.provider(), first.model(), accounted("policy-v1").attemptEvidence()));
    }

    private static ResolvedModel model() {
        return scopedModel(Optional.empty());
    }

    private static ResolvedModel scopedModel(Optional<String> scope) {
        return new ResolvedModel(ContributionIdentity.of("model", "v1"), new AgentModel() {
            public String id() {
                return "model";
            }

            public Optional<String> executionScope() {
                return scope;
            }

            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> events) {
                throw new AssertionError("Digest must not call a model");
            }
        });
    }

    private static ResolvedModel accounted(String identity) {
        var model = model();
        var policy = new ModelAttemptPolicy(identity, ModelAttemptPolicy.CostMode.STRICT, true, Duration.ofMinutes(1), 1,
                Set.of());
        return new ResolvedModel(model.provider(), model.model(), Optional.of(new ModelAttemptEvidence() {
            public String modelId() {
                return model.modelId();
            }

            public ModelAttemptPolicy policy() {
                return policy;
            }

            public Optional<AcceptedOutcome> acceptedOutcome(ModelRequest request, ModelCallContext context) {
                throw new AssertionError("Digest must not read accepted outcomes");
            }
        }));
    }
}
