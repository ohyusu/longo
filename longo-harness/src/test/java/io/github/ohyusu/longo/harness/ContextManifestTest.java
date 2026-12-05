package io.github.ohyusu.longo.harness;

import io.github.ohyusu.longo.harness.step.StepMaterializationException;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.JsonOutputSchema;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.step.ContextManifest;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.HarnessStepSnapshot;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ContextManifestTest {
    @Test
    void completeRequestBudgetAcceptsExactBoundaryAndRejectsEveryGrowingInputDomain() {
        var baseline = freeze(AgentHarness.builder().build(), "rules", "question", "tool", "option", "schema");
        long limit = baseline.manifest().requestEvidence().canonicalBytes();
        AgentHarness bounded = AgentHarness.builder().maxRequestBytes(limit).build();
        assertThat(freeze(bounded, "rules", "question", "tool", "option", "schema")
            .manifest()
            .requestEvidence()
            .canonicalBytes())
            .isEqualTo(limit);
        for (String[] input :
                List.of(new String[] {"rules+", "question", "tool", "option", "schema"},
                        new String[] {"rules", "question+", "tool", "option", "schema"},
                        new String[] {"rules", "question", "tool+", "option", "schema"},
                        new String[] {"rules", "question", "tool", "option+", "schema"},
                        new String[] {"rules", "question", "tool", "option", "schema+"})) {
            assertThatThrownBy(() -> freeze(bounded, input[0], input[1], input[2], input[3], input[4]))
                .hasRootCauseInstanceOf(StepMaterializationException.class)
                .hasMessageContaining("canonical evidence byte limit");
        }
        assertThatThrownBy(() -> AgentHarness.builder().maxRequestBytes(0)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void explainsEveryFrozenInputWithoutPrintingPayloads() {
        HarnessStepSnapshot snapshot = freeze(AgentHarness.builder().contextContributor(source()).build(),
                "secret-instructions", "secret-history", "secret-tool-description", "secret-option", "secret-schema");
        ContextManifest manifest = snapshot.manifest();
        assertThat(manifest.stepDigest()).isEqualTo(snapshot.digest());
        assertThat(manifest.messages())
            .extracting(ContextManifest.MessageEntry::origin)
            .containsExactly(ContextManifest.Origin.INSTRUCTIONS, ContextManifest.Origin.CONVERSATION,
                    ContextManifest.Origin.CONTEXT_CONTRIBUTION);
        assertThat(manifest.context())
            .singleElement()
            .satisfies(entry -> {
                assertThat(entry.contributor()).isEqualTo(ContributionIdentity.of("knowledge", "revision-7"));
                assertThat(entry.retainedUnchanged()).isTrue();
            });
        assertThat(manifest.tools())
            .singleElement()
            .satisfies(entry -> {
                assertThat(entry.name()).isEqualTo("lookup");
                assertThat(entry.effect()).isEqualTo(EffectKind.READ_ONLY);
            });
        assertThat(manifest.optionCount()).isEqualTo(1);
        assertThat(manifest.outputSchemaEvidence()).isPresent();
        assertThat(manifest.requestEvidence().canonicalBytes()).isPositive();
        assertThat(manifest.toString() + snapshot.explain()).doesNotContain("secret-");
        assertThatThrownBy(() -> manifest.messages().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void changingEachActualInputChangesRequestEvidence() {
        AgentHarness harness = AgentHarness.builder().contextContributor(source()).build();
        var baseline = freeze(harness, "rules", "question", "lookup description", "option", "schema");
        assertThat(List.of(baseline.manifest().requestEvidence().sha256(),
                freeze(harness, "changed rules", "question", "lookup description", "option", "schema")
                    .manifest()
                    .requestEvidence()
                    .sha256(),
                freeze(harness, "rules", "changed question", "lookup description", "option", "schema")
                    .manifest()
                    .requestEvidence()
                    .sha256(),
                freeze(harness, "rules", "question", "changed description", "option", "schema").manifest().requestEvidence().sha256(),
                freeze(harness, "rules", "question", "lookup description", "changed option", "schema")
                    .manifest()
                    .requestEvidence()
                    .sha256(),
                freeze(harness, "rules", "question", "lookup description", "option", "changed schema")
                    .manifest()
                    .requestEvidence()
                    .sha256()))
            .doesNotHaveDuplicates();
        assertThat(freeze(harness, "rules", "question", "lookup description", "option", "schema").manifest())
            .isEqualTo(baseline.manifest());
    }

    @Test
    void projectedContextCannotClaimOriginalContentWasIncluded() {
        ContextProjector projector = new ContextProjector() {
            public ContributionIdentity identity() {
                return ContributionIdentity.of("summary", "1");
            }

            public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages, HarnessStepContext step) {
                AgentMessage original = messages.get(2);
                return CompletableFuture.completedFuture(List.of(messages.get(0), messages.get(1),
                        AgentMessage.context(original.id(), "secret-summary", original.metadata())));
            }
        };
        var snapshot = freeze(AgentHarness
                    .builder()
                    .contextContributor(source())
                    .contextProjector(projector)
                    .build(), "rules", "question", "lookup", "option", "schema");
        assertThat(snapshot.manifest().messages().get(2).origin()).isEqualTo(ContextManifest.Origin.PROJECTED);
        assertThat(snapshot.manifest().messages().get(2).contributor()).isEmpty();
        assertThat(snapshot.manifest().context().get(0).retainedUnchanged()).isFalse();
        assertThat(snapshot.manifest().omittedMessages()).hasSize(1);
        assertThat(snapshot.manifest().toString() + snapshot.explain()).doesNotContain("secret-");
    }

    private static HarnessStepSnapshot freeze(AgentHarness harness, String rules, String history, String toolDescription,
            String option, String schemaDescription) {
        Tool tool = Tool
            .builder("lookup")
            .description(toolDescription)
            .effect(EffectKind.READ_ONLY)
            .synchronous((call, context) -> ToolResult.success("unused"))
            .build();
        Agent agent = Agent
            .builder()
            .id("manifest-agent")
            .instructions(rules)
            .model(model())
            .tool(tool)
            .modelOptions(Map.of("secret-option-name", option))
            .outputSchema(new JsonOutputSchema("answer", schemaDescription, "{\"type\":\"object\"}"))
            .build();
        HarnessStepContext step = HarnessStepContext
            .builder(AgentId.of("manifest-agent"), RunId.of("manifest-run"), TurnId.of("manifest-turn"),
                    Instant.now().plusSeconds(60))
            .conversation(List.of(AgentMessage.system(MessageId.of("system"), rules),
                    AgentMessage.user(MessageId.of("user"), history)))
            .build();
        return harness.materializeStep(agent, step).toCompletableFuture().join();
    }

    private static ContextContributor source() {
        return new ContextContributor() {
            public ContributionIdentity identity() {
                return ContributionIdentity.of("knowledge", "revision-7");
            }

            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext step) {
                return CompletableFuture.completedFuture(List.of(ContextItem
                    .builder("source-1", "secret-context", Instant.parse("2026-01-01T00:00:00Z"))
                    .metadata("private", "secret-metadata")
                    .build()));
            }
        };
    }

    private static AgentModel model() {
        return new AgentModel() {
            public String id() {
                return "manifest-model";
            }

            public ModelCapabilities capabilities() {
                return new ModelCapabilities(true, true);
            }

            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> events) {
                throw new AssertionError("Materialization must not dispatch model");
            }
        };
    }
}
