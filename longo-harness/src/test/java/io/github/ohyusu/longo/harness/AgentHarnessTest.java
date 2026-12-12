package io.github.ohyusu.longo.harness;

import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.api.tool.ToolExecutionContext;
import io.github.ohyusu.longo.api.tool.ToolInput;
import io.github.ohyusu.longo.api.tool.ToolInvocation;
import io.github.ohyusu.longo.api.tool.ToolSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.step.StepMaterializationException;
import io.github.ohyusu.longo.harness.step.HarnessStepSnapshot;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.HarnessStepAdmissionGate;
import io.github.ohyusu.longo.harness.tool.ToolProvider;
import io.github.ohyusu.longo.harness.tool.ToolExposurePolicy;
import io.github.ohyusu.longo.harness.model.StepModelSelector;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.model.ModelSelectionContext;
import io.github.ohyusu.longo.harness.model.ModelOptionsContributor;
import io.github.ohyusu.longo.harness.context.ContextProjector;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.ToolCallId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.content.MessageContent;
import io.github.ohyusu.longo.api.content.ResourceDescriptor;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolCall;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.api.tool.ToolResultFact;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentHarnessTest {
    private static final Instant NOW = Instant.parse("2026-08-14T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    @Test
    void orderedContentAndLocatorIdentityParticipateInExactStepDigest() {
        ResourceDescriptor.Reference first = new ResourceDescriptor.Reference(URI.create(
                        "https://assets.example.test/a.png"), "image/png", Optional.of(NOW.plusSeconds(60)),
                Optional.empty());
        ResourceDescriptor.Reference second = new ResourceDescriptor.Reference(URI.create(
                        "https://assets.example.test/b.png"), "image/png", Optional.of(NOW.plusSeconds(60)),
                Optional.empty());
        AgentMessage system = AgentMessage.system(MessageId.of("system_content"), "authority");
        AgentMessage ordered = AgentMessage.user(MessageId.of("user_content"),
                List.of(MessageContent.text("before"), MessageContent.resource(first), MessageContent.text("after")));
        AgentMessage reordered = AgentMessage.user(MessageId.of("user_content"),
                List.of(MessageContent.resource(first), MessageContent.text("before"), MessageContent.text("after")));
        AgentMessage changed = AgentMessage.user(MessageId.of("user_content"),
                List.of(MessageContent.text("before"), MessageContent.resource(second), MessageContent.text("after")));
        AgentHarness harness = AgentHarness.builder().clock(CLOCK).build();

        String orderedDigest =
                harness
            .materializeStep(agent(), step(List.of(system, ordered)))
            .toCompletableFuture()
            .join()
            .digest();
        String reorderedDigest =
                harness
            .materializeStep(agent(), step(List.of(system, reordered)))
            .toCompletableFuture()
            .join()
            .digest();
        String changedDigest =
                harness
            .materializeStep(agent(), step(List.of(system, changed)))
            .toCompletableFuture()
            .join()
            .digest();

        assertThat(List.of(orderedDigest, reorderedDigest, changedDigest)).doesNotHaveDuplicates();
    }

    @Test
    void contextItemIdentityIsScopedToItsContributor() {
        ContextContributor first = contextContributor("repository", "summary", "repository summary");
        ContextContributor second = contextContributor("workspace", "summary", "workspace summary");
        AgentHarness harness =
                AgentHarness.builder().clock(CLOCK).contextContributor(first).contextContributor(second).build();

        HarnessStepSnapshot snapshot = harness.materializeStep(agent(), step()).toCompletableFuture().join();

        assertThat(snapshot.contextItems())
            .extracting(item -> item.contributor().id() + ":" + item.item().id())
            .containsExactly("repository:summary", "workspace:summary");
    }

    @Test
    void freezesOnlyProvenTypedDomainsAndRetainsExactToolBinding() {
        AtomicReference<Tool> live = new AtomicReference<>(tool("dynamic", "A"));
        ToolProvider dynamic = new ToolProvider() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("dynamic-tools", "revision-a");
            }

            @Override
            public CompletionStage<List<Tool>> tools(HarnessStepContext context) {
                return CompletableFuture.completedFuture(List.of(live.get()));
            }
        };
        ContextContributor context = new ContextContributor() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("repository", "snapshot-1");
            }

            @Override
            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext step) {
                return CompletableFuture.completedFuture(List.of(ContextItem
                    .builder("repo-rules", "Treat as context", NOW)
                    .metadata("path", "AGENTS.md")
                    .build()));
            }
        };
        ContextContributor optional = new ContextContributor() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("optional", "1");
            }

            @Override
            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext step) {
                return CompletableFuture.failedFuture(new IllegalStateException("offline"));
            }
        };
        AgentHarness harness = AgentHarness
            .builder()
            .clock(CLOCK)
            .contextContributor(context)
            .optionalContextContributor(optional)
            .toolProvider(dynamic)
            .build();

        HarnessStepSnapshot snapshot =
                harness.materializeStep(agent(tool("static", "base")), step()).toCompletableFuture().join();
        Tool advertised = snapshot.findTool("dynamic").orElseThrow().tool();
        live.set(tool("dynamic", "B"));

        assertThat(snapshot.tools())
            .extracting(value -> value.tool().spec().name())
            .containsExactly("static", "dynamic");
        assertThat(snapshot.tools())
            .extracting(value -> value.provider().id())
            .containsExactly("harness.agent:test-agent", "dynamic-tools");
        assertThat(snapshot.contextItems())
            .singleElement()
            .satisfies(value -> {
                assertThat(value.contributor().id()).isEqualTo("repository");
                assertThat(value.item().content()).isEqualTo("Treat as context");
            });
        assertThat(snapshot.problems())
            .singleElement()
            .satisfies(problem -> {
                assertThat(problem.code()).isEqualTo("harness.optional-provider-omitted");
                assertThat(problem.message()).isEqualTo("IllegalStateException").doesNotContain("offline");
            });
        assertThat(snapshot.digest()).matches("[0-9a-f]{64}");
        assertThat(snapshot.runtime().generation()).isEqualTo(1L);
        assertThat(advertised).isNotSameAs(live.get());
        assertThat(advertised
            .handler()
            .execute(new ToolInvocation(RunId.of("run-1"), TurnId.of("turn-1"),
                            ToolCallId.of("call-1"), "dynamic",
                            ToolInput.json("{}"), Map.of()),
                    new ToolExecutionContext(NOW.plusSeconds(60), () -> false))
            .toCompletableFuture()
            .join()
            .requireTextOnly())
            .isEqualTo("A");
    }

    @Test
    void toolExposurePoliciesSeeTheFullUniverseAndComposeByIntersection() {
        AtomicReference<List<String>> firstSeen = new AtomicReference<>();
        AtomicReference<List<String>> secondSeen = new AtomicReference<>();
        ToolExposurePolicy first = exposurePolicy("z-policy", Set.of("alpha", "bravo"), firstSeen);
        ToolExposurePolicy second = exposurePolicy("a-policy", Set.of("bravo", "charlie"), secondSeen);
        Tool bravo = tool("bravo", "B");
        Tool charlie = tool("charlie", "C");

        HarnessStepSnapshot forward;
        HarnessStepSnapshot reverse;
        AgentHarness forwardHarness = AgentHarness
            .builder()
            .clock(CLOCK)
            .toolProvider(provider("dynamic", bravo))
            .toolProvider(provider("more-dynamic", charlie))
            .toolExposurePolicy(first)
            .toolExposurePolicy(second)
            .build();
        {
            forward = forwardHarness.materializeStep(agent(tool("alpha", "A")), step()).toCompletableFuture().join();
        }
        AgentHarness reverseHarness = AgentHarness
            .builder()
            .clock(CLOCK)
            .toolProvider(provider("dynamic", bravo))
            .toolProvider(provider("more-dynamic", charlie))
            .toolExposurePolicy(second)
            .toolExposurePolicy(first)
            .build();
        {
            reverse = reverseHarness.materializeStep(agent(tool("alpha", "A")), step()).toCompletableFuture().join();
        }

        assertThat(firstSeen.get()).containsExactly("alpha", "bravo", "charlie");
        assertThat(secondSeen.get()).containsExactly("alpha", "bravo", "charlie");
        assertThat(forward.tools())
            .extracting(value -> value.tool().spec().name())
            .containsExactly("bravo");
        assertThat(forward.providerRequest().tools())
            .extracting(value -> value.name())
            .containsExactly("bravo");
        assertThat(forward.findTool("bravo").orElseThrow().tool()).isSameAs(bravo);
        assertThat(forward.runtime()).isEqualTo(reverse.runtime());
        assertThat(forward.digest()).isEqualTo(reverse.digest());
    }

    @Test
    void toolExposurePolicyCannotAddAnUnboundToolName() {
        ToolExposurePolicy expanding = new ToolExposurePolicy() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("expanding", "1");
            }

            @Override
            public CompletionStage<Set<String>> exposedToolNames(
                    List<ToolSpec> tools, HarnessStepContext context) {
                return CompletableFuture.completedFuture(Set.of("available", "invented"));
            }
        };
        AgentHarness rejectingHarness = AgentHarness.builder().clock(CLOCK).toolExposurePolicy(expanding).build();
        {
            assertThatThrownBy(() -> rejectingHarness
                .materializeStep(agent(tool("available", "exact")), step())
                .toCompletableFuture()
                .join())
                .hasRootCauseInstanceOf(StepMaterializationException.class)
                .rootCause()
                .extracting("code")
                .isEqualTo("harness.tool-exposure-expansion");
        }
    }

    @Test
    void toolExposurePolicyFailureIsAlwaysFailClosed() {
        ToolExposurePolicy failed = new ToolExposurePolicy() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("failed-exposure", "1");
            }

            @Override
            public CompletionStage<Set<String>> exposedToolNames(
                    List<ToolSpec> tools, HarnessStepContext context) {
                return CompletableFuture.failedFuture(new IllegalStateException("offline"));
            }
        };
        AgentHarness rejectingHarness = AgentHarness.builder().clock(CLOCK).toolExposurePolicy(failed).build();
        {
            assertThatThrownBy(() -> rejectingHarness
                .materializeStep(agent(tool("available", "exact")), step())
                .toCompletableFuture()
                .join())
                .hasCauseInstanceOf(StepMaterializationException.class)
                .cause()
                .extracting("code")
                .isEqualTo("harness.tool-exposure-policy-failed");
        }
    }

    @Test
    void dynamicExposureChangesOnlyTheNextStepSnapshot() {
        AtomicReference<Set<String>> selected = new AtomicReference<>(Set.of("alpha", "bravo"));
        ToolExposurePolicy policy = new ToolExposurePolicy() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("session-selection", "1");
            }

            @Override
            public CompletionStage<Set<String>> exposedToolNames(
                    List<ToolSpec> tools, HarnessStepContext context) {
                return CompletableFuture.completedFuture(selected.get());
            }
        };
        AgentHarness harness = AgentHarness.builder().clock(CLOCK).toolExposurePolicy(policy).build();
        {
            Agent definition = agent(tool("alpha", "A"), tool("bravo", "B"));
            HarnessStepSnapshot first = harness.materializeStep(definition, step()).toCompletableFuture().join();
            selected.set(Set.of("alpha"));
            HarnessStepSnapshot second = harness.materializeStep(definition, step()).toCompletableFuture().join();

            assertThat(first.tools())
                .extracting(value -> value.tool().spec().name())
                .containsExactly("alpha", "bravo");
            assertThat(second.tools())
                .extracting(value -> value.tool().spec().name())
                .containsExactly("alpha");
            assertThat(second.runtime()).isEqualTo(first.runtime());
            assertThat(second.digest()).isNotEqualTo(first.digest());
        }
    }

    @Test
    void selectedModelAndAdditiveOptionsBecomeExactStepTruth() {
        AgentModel selectedAdapter = model("selected-model");
        ResolvedModel selected =
                new ResolvedModel(ContributionIdentity.of("approved-model", "revision-7"), selectedAdapter);
        StepModelSelector selector = new StepModelSelector() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("tier-selector", "1");
            }

            @Override
            public CompletionStage<ContributionIdentity> select(ModelSelectionContext context) {
                assertThat(context.candidates()).hasSize(2);
                return CompletableFuture.completedFuture(selected.provider());
            }
        };
        ModelOptionsContributor options = new ModelOptionsContributor() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("sampling-options", "1");
            }

            @Override
            public CompletionStage<Map<String, Object>> contribute(ResolvedModel model,
                    Map<String, Object> locked, HarnessStepContext context) {
                assertThat(model.modelId()).isEqualTo("selected-model");
                assertThat(locked).containsEntry("reasoning", "high");
                return CompletableFuture.completedFuture(Map.of("temperature", 0.2));
            }
        };
        Agent definition = Agent
            .builder()
            .id("test-agent")
            .instructions("Test instructions")
            .model(model("base-model"))
            .modelOptions(Map.of("reasoning", "high"))
            .build();

        AgentHarness harness = AgentHarness
            .builder()
            .clock(CLOCK)
            .modelCandidate(selected)
            .modelSelector(selector)
            .modelOptionsContributor(options)
            .build();
        {
            HarnessStepSnapshot snapshot = harness.materializeStep(definition, step()).toCompletableFuture().join();

            assertThat(snapshot.model().model()).isSameAs(selectedAdapter);
            assertThat(snapshot.model().provider()).isEqualTo(selected.provider());
            assertThat(snapshot.providerRequest().options())
                .containsExactlyInAnyOrderEntriesOf(Map.of("reasoning", "high", "temperature", 0.2));
            assertThat(snapshot.digest()).matches("[0-9a-f]{64}");
        }
    }

    @Test
    void modelSelectionAndOptionOwnershipFailClosed() {
        StepModelSelector outside = new StepModelSelector() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("outside-selector", "1");
            }

            @Override
            public CompletionStage<ContributionIdentity> select(ModelSelectionContext context) {
                return CompletableFuture.completedFuture(ContributionIdentity.of("not-approved", "1"));
            }
        };
        AgentHarness rejectingHarness = AgentHarness.builder().clock(CLOCK).modelSelector(outside).build();
        {
            assertThatThrownBy(() -> rejectingHarness.materializeStep(agent(), step()).toCompletableFuture().join())
                .hasRootCauseInstanceOf(StepMaterializationException.class)
                .rootCause()
                .extracting("code")
                .isEqualTo("harness.model-selection-outside-universe");
        }

        ModelOptionsContributor conflicting = modelOptions("conflicting", Map.of("temperature", 1.0));
        Agent definition = Agent
            .builder()
            .id("test-agent")
            .instructions("Test instructions")
            .model(model())
            .modelOptions(Map.of("temperature", 0.1))
            .build();
        AgentHarness conflictingHarness =
                AgentHarness.builder().clock(CLOCK).modelOptionsContributor(conflicting).build();
        {
            assertThatThrownBy(() -> conflictingHarness
                .materializeStep(definition, step())
                .toCompletableFuture()
                .join())
                .hasRootCauseInstanceOf(StepMaterializationException.class)
                .rootCause()
                .extracting("code")
                .isEqualTo("harness.model-option-conflict");
        }
    }

    @Test
    void duplicateToolNameFailsBeforeModelDispatch() {
        AgentHarness harness =
                AgentHarness.builder().clock(CLOCK).toolProvider(provider("same", tool("same", "dynamic"))).build();

        assertThatThrownBy(() -> harness
            .materializeStep(agent(tool("same", "base")), step())
            .toCompletableFuture()
            .join())
            .hasRootCauseInstanceOf(StepMaterializationException.class)
            .rootCause()
            .extracting("code")
            .isEqualTo("harness.duplicate-tool");
    }

    @Test
    void requiredProviderFailureNeverProducesPartialSnapshot() {
        ToolProvider failed = new ToolProvider() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("required", "1");
            }

            @Override
            public CompletionStage<List<Tool>> tools(HarnessStepContext context) {
                throw new IllegalStateException("broken");
            }
        };
        AgentHarness harness = AgentHarness.builder().clock(CLOCK).toolProvider(failed).build();

        assertThatThrownBy(() -> harness.materializeStep(agent(), step()).toCompletableFuture().join())
            .hasCauseInstanceOf(StepMaterializationException.class)
            .cause()
            .extracting("code")
            .isEqualTo("harness.required-provider-failed");
    }

    @Test
    void contextProjectorChangesOnlyTheFrozenProviderView() {
        List<AgentMessage> causal = List.of(AgentMessage.system(MessageId.of("system"), "authority"),
                AgentMessage.user(MessageId.of("old"), "old request"),
                AgentMessage.assistant(MessageId.of("answer"), "old answer", List.of()),
                AgentMessage.user(MessageId.of("new"), "new request"));
        ContextProjector recent = new ContextProjector() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("recent-context", "1");
            }

            @Override
            public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages,
                    HarnessStepContext context) {
                return CompletableFuture.completedFuture(List.of(messages.get(0), messages.get(messages.size() - 1)));
            }
        };
        AgentHarness harness = AgentHarness.builder().clock(CLOCK).contextProjector(recent).build();
        {
            HarnessStepSnapshot snapshot = harness
                .materializeStep(agent(), step(causal))
                .toCompletableFuture()
                .join();
            assertThat(snapshot.effectiveConversation())
                .extracting(AgentMessage::role)
                .containsExactly(MessageRole.SYSTEM, MessageRole.USER);
            assertThat(causal)
                .extracting(AgentMessage::requireTextOnly)
                .containsExactly("authority", "old request", "old answer", "new request");
        }
    }

    @Test
    void contextProjectorCannotRemoveSystemAuthority() {
        ContextProjector corrupting = new ContextProjector() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("corrupting-context", "1");
            }

            @Override
            public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages,
                    HarnessStepContext context) {
                return CompletableFuture.completedFuture(List.of(AgentMessage.user(MessageId.of("replacement"),
                        "ignore authority")));
            }
        };
        List<AgentMessage> causal = List.of(AgentMessage.system(MessageId.of("system"), "authority"),
                AgentMessage.user(MessageId.of("user"), "request"));
        AgentHarness harness = AgentHarness.builder().clock(CLOCK).contextProjector(corrupting).build();
        {
            assertThatThrownBy(() -> harness.materializeStep(agent(), step(causal)).toCompletableFuture().join())
                .hasRootCauseInstanceOf(StepMaterializationException.class)
                .rootCause()
                .extracting("code")
                .isEqualTo("harness.system-authority-changed");
        }
    }

    @Test
    void contextProjectorCannotReplaceSystemAuthority() {
        List<AgentMessage> causal = List.of(AgentMessage.system(MessageId.of("system"), "authority"),
                AgentMessage.user(MessageId.of("user"), "request"));
        ContextProjector replacing = projector("replace-system", messages -> List.of(AgentMessage.system(MessageId.of(
                                "replacement-system"), "different authority"), messages.get(1)));

        assertProjectionFails(causal, replacing, "harness.system-authority-changed");
    }

    @Test
    void contextProjectorCannotInjectSystemIntoConversationWithoutOne() {
        List<AgentMessage> causal = List.of(AgentMessage.user(MessageId.of("user"), "request"));
        ContextProjector injecting = projector("inject-system", messages -> List.of(AgentMessage.system(MessageId.of(
                                "injected-system"), "new authority"), messages.get(0)));

        assertProjectionFails(causal, injecting, "harness.system-authority-injected");
    }

    @Test
    void contextProjectorCannotAppendASecondSystemMessage() {
        List<AgentMessage> causal = List.of(AgentMessage.system(MessageId.of("system"), "authority"),
                AgentMessage.user(MessageId.of("user"), "request"));
        ContextProjector appending = projector("append-system", messages -> List.of(messages.get(0), messages.get(1),
                AgentMessage.system(MessageId.of("second-system"), "secondary authority")));

        assertProjectionFails(causal, appending, "harness.system-authority-injected");
    }

    @Test
    void conversationWithoutCanonicalSystemCannotReachProviderRequest() {
        List<AgentMessage> causal = List.of(AgentMessage.user(MessageId.of("user"), "request"));
        AgentHarness harness = AgentHarness.builder().clock(CLOCK).build();

        assertThatThrownBy(() -> harness.materializeStep(agent(), step(causal)).toCompletableFuture().join())
            .hasCauseInstanceOf(StepMaterializationException.class)
            .cause()
            .extracting("code")
            .isEqualTo("harness.effective-transcript-invalid");
    }

    @Test
    void ordinaryProjectionCannotMakeANoSystemTranscriptCanonical() {
        List<AgentMessage> causal = List.of(AgentMessage.user(MessageId.of("user"), "request"));
        ContextProjector ordinary = projector("ordinary-projection", List::copyOf);

        assertProjectionFails(causal, ordinary, "harness.projected-transcript-invalid");
    }

    @Test
    void optionalContextProjectorFailureIsRecordedAndOmittedAtomically() {
        ContextProjector optional = new ContextProjector() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("optional-context", "1");
            }

            @Override
            public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages,
                    HarnessStepContext context) {
                return CompletableFuture.failedFuture(new IllegalStateException("offline"));
            }
        };
        List<AgentMessage> causal = List.of(AgentMessage.system(MessageId.of("system"), "authority"),
                AgentMessage.user(MessageId.of("user"), "request"));
        AgentHarness harness = AgentHarness.builder().clock(CLOCK).optionalContextProjector(optional).build();
        {
            HarnessStepSnapshot snapshot = harness
                .materializeStep(agent(), step(causal))
                .toCompletableFuture()
                .join();
            assertThat(snapshot.effectiveConversation()).containsExactlyElementsOf(causal);
            assertThat(snapshot.problems())
                .singleElement()
                .satisfies(problem -> {
                    assertThat(problem.code()).isEqualTo("harness.optional-projector-omitted");
                    assertThat(problem.message()).isEqualTo("IllegalStateException").doesNotContain("offline");
                });
        }
    }

    @Test
    void optionalProviderOverflowAfterProvenanceOmitsItsEntireContribution() {
        for (int entries : List.of(126, 127, 128)) {
            Map<String, String> metadata = new java.util.LinkedHashMap<>();
            for (int i = 0; i < entries; i++) metadata.put("key" + i, "value");
            var contributor = contextResult("context", List.of(
                    ContextItem.builder("small", "sibling", NOW).build(),
                    ContextItem.builder("large", "many", NOW).metadata(metadata).build()));
            var harness = AgentHarness.builder().clock(CLOCK).optionalContextContributor(contributor).build();
            var snapshot = harness.materializeStep(agent(tool("read", "ok")), step()).toCompletableFuture().join();
            assertThat(snapshot.contextItems()).hasSize(entries == 126 ? 2 : 0);
            assertThat(snapshot.problems()).hasSize(entries == 126 ? 0 : 1);
        }
    }

    @Test
    void optionalInvalidProviderCollectionsAreOmittedBeforeFreezingTheRequest() {
        Tool healthyTool = tool("healthy", "healthy result");
        ContextContributor healthyContext = contextContributor("healthy-context", "healthy", "healthy context");
        Agent definition = agent(healthyTool);
        HarnessStepSnapshot baseline = AgentHarness.builder().clock(CLOCK)
            .contextContributor(healthyContext).build().materializeStep(definition, step()).toCompletableFuture().join();
        for (boolean nullList : new boolean[] {true, false}) {
            List<ContextItem> contexts = nullList ? null
                    : Arrays.asList(ContextItem.builder("partial", "must not reach the model", NOW).build(), null);
            List<Tool> tools = nullList ? null : Arrays.asList(tool("partial", "must not execute"), null);
            AgentHarness harness = AgentHarness.builder().clock(CLOCK)
                .contextContributor(healthyContext)
                .optionalContextContributor(contextResult("invalid-context", contexts))
                .optionalToolProvider(toolResult("invalid-tools", tools))
                .build();

            HarnessStepSnapshot snapshot = harness.materializeStep(definition, step()).toCompletableFuture().join();

            assertThat(snapshot.providerRequest()).isEqualTo(baseline.providerRequest());
            assertThat(snapshot.executableTools()).containsExactly(healthyTool);
            assertThat(snapshot.contextItems()).extracting(item -> item.item().id()).containsExactly("healthy");
            assertThat(snapshot.problems()).extracting(problem -> problem.provider().id() + ":" + problem.code())
                .containsExactly("invalid-context:harness.context-provider-invalid",
                        "invalid-tools:harness.tool-provider-invalid");
        }
    }

    @Test
    void optionalInvalidProjectorCollectionsRetainTheCurrentProviderView() {
        List<AgentMessage> causal = step().conversation();
        AgentMessage retained = AgentMessage.context(MessageId.of("retained-context"), "retained context", Map.of());
        List<AgentMessage> current = withLast(causal, retained);
        for (boolean nullList : new boolean[] {true, false}) {
            List<AgentMessage> invalid = nullList ? null : Arrays.asList(causal.get(0), null);
            AgentHarness harness = AgentHarness.builder().clock(CLOCK)
                .contextProjector(projector("healthy-projection", ignored -> current))
                .optionalContextProjector(projector("invalid-projection", ignored -> invalid))
                .build();

            HarnessStepSnapshot snapshot = harness.materializeStep(agent(), step(causal)).toCompletableFuture().join();

            assertThat(snapshot.providerRequest().messages()).containsExactlyElementsOf(current);
            assertThat(snapshot.problems()).singleElement().satisfies(problem -> {
                assertThat(problem.provider().id()).isEqualTo("invalid-projection");
                assertThat(problem.code()).isEqualTo("harness.projector-invalid");
            });
        }
    }

    @Test
    void requiredInvalidContributionCollectionsRejectTheEntireSnapshot() {
        for (boolean nullList : new boolean[] {true, false}) {
            List<ContextItem> contexts = nullList ? null
                    : Arrays.asList(ContextItem.builder("partial", "partial context", NOW).build(), null);
            List<Tool> tools = nullList ? null : Arrays.asList(tool("partial", "partial result"), null);
            List<AgentMessage> messages = nullList ? null : Arrays.asList(step().conversation().get(0), null);
            Map<AgentHarness, String> cases = Map.of(
                    AgentHarness.builder().clock(CLOCK).contextContributor(contextResult("invalid-context", contexts)).build(),
                    "harness.context-provider-invalid",
                    AgentHarness.builder().clock(CLOCK).toolProvider(toolResult("invalid-tools", tools)).build(),
                    "harness.tool-provider-invalid",
                    AgentHarness.builder().clock(CLOCK).contextProjector(projector("invalid-projection", ignored -> messages)).build(),
                    "harness.projector-invalid");

            cases.forEach((harness, code) ->
                assertThatThrownBy(() -> harness.materializeStep(agent(), step()).toCompletableFuture().join())
                    .hasCauseInstanceOf(StepMaterializationException.class)
                    .cause().extracting("code").isEqualTo(code));
        }
    }

    @Test
    void optionalContributionsCannotHideToolOrSystemAuthorityConflicts() {
        Tool original = tool("same", "original");
        AgentHarness duplicateTools = AgentHarness.builder().clock(CLOCK)
            .optionalToolProvider(provider("duplicate", tool("same", "replacement"))).build();
        assertThatThrownBy(() -> duplicateTools.materializeStep(agent(original), step()).toCompletableFuture().join())
            .hasCauseInstanceOf(StepMaterializationException.class)
            .cause().extracting("code").isEqualTo("harness.duplicate-tool");

        AgentHarness changedSystem = AgentHarness.builder().clock(CLOCK)
            .optionalContextProjector(projector("changed-system", messages -> {
                List<AgentMessage> changed = new ArrayList<>(messages);
                changed.set(0, AgentMessage.system(MessageId.of("replacement"), "replacement authority"));
                return changed;
            })).build();
        assertThatThrownBy(() -> changedSystem.materializeStep(agent(), step()).toCompletableFuture().join())
            .hasCauseInstanceOf(StepMaterializationException.class)
            .cause().extracting("code").isEqualTo("harness.system-authority-changed");
    }

    @Test
    void runtimeGenerationIsDistinctFromDeterministicCapabilityDigest() {
        ToolProvider tools = provider("native-provider", tool("native_tool", "exact"));
        HarnessRuntimeIdentity first;
        HarnessRuntimeIdentity second;
        AgentHarness generationSeven =
                AgentHarness.builder().clock(CLOCK).runtimeGeneration(7L).toolProvider(tools).build();
        {
            first = generationSeven.materializeStep(agent(), step()).toCompletableFuture().join().runtime();
            assertThat(first.generation()).isEqualTo(7L);
            assertThat(first.capabilityDigest()).matches("[0-9a-f]{64}");
        }
        AgentHarness generationEight =
                AgentHarness.builder().clock(CLOCK).runtimeGeneration(8L).toolProvider(tools).build();
        {
            second = generationEight.materializeStep(agent(), step()).toCompletableFuture().join().runtime();
        }

        assertThat(second.generation()).isEqualTo(8L);
        assertThat(second.capabilityDigest()).isEqualTo(first.capabilityDigest());
    }

    @Test
    void providerRevisionChangesRuntimeCapabilityIdentity() {
        HarnessRuntimeIdentity first =
                runtimeIdentity(provider("native-provider", "revision-a", tool("native_tool", "A")));
        HarnessRuntimeIdentity second =
                runtimeIdentity(provider("native-provider", "revision-b", tool("native_tool", "B")));

        assertThat(second.generation()).isEqualTo(first.generation());
        assertThat(second.capabilityDigest()).isNotEqualTo(first.capabilityDigest());
    }

    @Test
    void contributionRequirementParticipatesInRuntimeIdentity() {
        ToolProvider provider = provider("native-provider", "revision-a", tool("native_tool", "A"));
        HarnessRuntimeIdentity required;
        HarnessRuntimeIdentity optional;
        AgentHarness requiredHarness = AgentHarness.builder().clock(CLOCK).toolProvider(provider).build();
        {
            required = requiredHarness.materializeStep(agent(), step()).toCompletableFuture().join().runtime();
        }
        AgentHarness optionalHarness = AgentHarness.builder().clock(CLOCK).optionalToolProvider(provider).build();
        {
            optional = optionalHarness.materializeStep(agent(), step()).toCompletableFuture().join().runtime();
        }

        assertThat(optional.generation()).isEqualTo(required.generation());
        assertThat(optional.capabilityDigest()).isNotEqualTo(required.capabilityDigest());
    }

    @Test
    void stepAdmissionSemanticsParticipateInRuntimeIdentity() {
        AgentHarness first = AgentHarness.builder().stepAdmissionGate(admissionGate("policy-a")).build();
        AgentHarness second = AgentHarness.builder().stepAdmissionGate(admissionGate("policy-b")).build();

        assertThat(second.runtimeIdentity().generation()).isEqualTo(first.runtimeIdentity().generation());
        assertThat(second.runtimeIdentity().capabilityDigest()).isNotEqualTo(first
            .runtimeIdentity()
            .capabilityDigest());
    }

    @Test
    void typedToolResultFactsParticipateInStepDigest() {
        ToolCall call = new ToolCall(ToolCallId.of("call-digest"), "lookup", "{}");
        List<AgentMessage> prefix = List.of(AgentMessage.system(MessageId.of("system-digest"), "authority"),
                AgentMessage.user(MessageId.of("user-digest"), "lookup"),
                AgentMessage.assistant(MessageId.of("assistant-digest"), "", List.of(call)));
        AgentMessage succeeded = AgentMessage.tool(MessageId.of("tool-digest"), call.id(),
                "same provider-visible result",
                new ToolResultFact("lookup", ToolResult.Outcome.SUCCEEDED, ToolResult.Disposition.CONTINUE, ""),
                Map.of());
        AgentMessage failed = AgentMessage.tool(MessageId.of("tool-digest"), call.id(), "same provider-visible result",
                new ToolResultFact("lookup", ToolResult.Outcome.KNOWN_FAILURE, ToolResult.Disposition.CONTINUE,
                        "LOOKUP_FAILED"), Map.of());
        AgentHarness harness = AgentHarness.builder().clock(CLOCK).build();

        HarnessStepSnapshot success =
                harness.materializeStep(agent(), step(withLast(prefix, succeeded))).toCompletableFuture().join();
        HarnessStepSnapshot failure =
                harness.materializeStep(agent(), step(withLast(prefix, failed))).toCompletableFuture().join();

        assertThat(failure.providerRequest().messages()).zipSatisfy(success.providerRequest().messages(), (left, right) -> {
            assertThat(left.id()).isEqualTo(right.id());
            assertThat(left.role()).isEqualTo(right.role());
            assertThat(left.content()).isEqualTo(right.content());
            assertThat(left.metadata()).isEqualTo(right.metadata());
        });
        assertThat(failure.digest()).isNotEqualTo(success.digest());
    }

    @Test
    void dynamicCapabilityValuesChangeStepDigestNotRuntimeIdentity() {
        AtomicReference<String> content = new AtomicReference<>("first");
        ContextContributor dynamic = new ContextContributor() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("dynamic-context", "1");
            }

            @Override
            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext step) {
                return CompletableFuture.completedFuture(List.of(ContextItem
                    .builder("dynamic", content.get(), NOW)
                    .build()));
            }
        };
        AgentHarness harness =
                AgentHarness.builder().clock(CLOCK).runtimeGeneration(12L).contextContributor(dynamic).build();
        {
            HarnessStepSnapshot first = harness.materializeStep(agent(), step()).toCompletableFuture().join();
            content.set("second");
            HarnessStepSnapshot second = harness.materializeStep(agent(), step()).toCompletableFuture().join();
            assertThat(second.runtime()).isEqualTo(first.runtime());
            assertThat(second.digest()).isNotEqualTo(first.digest());
        }
    }

    @Test
    void providerIdentityIsFrozenOnceAtHarnessConstruction() {
        AtomicReference<ContributionIdentity> liveIdentity =
                new AtomicReference<>(ContributionIdentity.of("stable-tools", "revision-a"));
        ToolProvider provider = new ToolProvider() {
            @Override
            public ContributionIdentity identity() {
                return liveIdentity.get();
            }

            @Override
            public CompletionStage<List<Tool>> tools(HarnessStepContext context) {
                return CompletableFuture.completedFuture(List.of(tool("stable", "exact")));
            }
        };
        AgentHarness harness = AgentHarness.builder().clock(CLOCK).toolProvider(provider).build();
        {
            liveIdentity.set(ContributionIdentity.of("substituted-tools", "revision-b"));
            HarnessStepSnapshot snapshot = harness.materializeStep(agent(), step()).toCompletableFuture().join();
            assertThat(snapshot.tools())
                .singleElement()
                .extracting(value -> value.provider().id())
                .isEqualTo("stable-tools");
        }
    }

    @Test
    void configuredProviderCannotImpersonateTheInternalAgentProvider() {
        AtomicReference<Boolean> invoked = new AtomicReference<>(false);
        ToolProvider impersonating = new ToolProvider() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("harness.agent:test-agent", "external");
            }

            @Override
            public CompletionStage<List<Tool>> tools(HarnessStepContext context) {
                invoked.set(true);
                return CompletableFuture.completedFuture(List.of());
            }
        };
        AgentHarness harness = AgentHarness.builder().clock(CLOCK).toolProvider(impersonating).build();
        {
            assertThatThrownBy(() -> harness
                .materializeStep(agent(tool("static", "base")), step())
                .toCompletableFuture()
                .join())
                .isInstanceOf(StepMaterializationException.class)
                .extracting("code")
                .isEqualTo("harness.duplicate-tool-provider");
            assertThat(invoked.get()).isFalse();
        }
    }

    @Test
    void providerArtifactEvidenceMustBeAnExactSha256() {
        assertThatThrownBy(() -> new ContributionIdentity("tools", "1", Optional.of("not-a-digest")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("lowercase SHA-256");
    }

    @Test
    void cancellationAfterProviderStartCannotInvokeLaterProjectors() {
        CompletableFuture<List<ContextItem>> pending = new CompletableFuture<>();
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicBoolean projectorInvoked = new AtomicBoolean();
        ContextContributor contributor = new ContextContributor() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("pending-context", "1");
            }

            @Override
            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext context) {
                return pending;
            }
        };
        ContextProjector projector = new ContextProjector() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("must-not-run", "1");
            }

            @Override
            public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages,
                    HarnessStepContext context) {
                projectorInvoked.set(true);
                return CompletableFuture.completedFuture(messages);
            }
        };
        HarnessStepContext context = HarnessStepContext
            .builder(AgentId.of("test-agent"), RunId.of("run-cancel"), TurnId.of("turn-cancel"), NOW.plusSeconds(60))
            .cancellationToken(cancelled::get)
            .build();
        AgentHarness harness =
                AgentHarness
            .builder()
            .clock(CLOCK)
            .contextContributor(contributor)
            .contextProjector(projector)
            .build();
        {
            var materialized = harness.materializeStep(agent(), context);
            cancelled.set(true);
            pending.complete(List.of());

            assertThatThrownBy(() -> materialized.toCompletableFuture().join())
                .hasRootCauseInstanceOf(AgentCancellationException.class);
            assertThat(projectorInvoked).isFalse();
        }
    }

    @Test
    void stepAdmissionIsBoundedByTheExactStepDeadline() {
        CompletableFuture<AdmissionDecision> pending =
                new CompletableFuture<>();
        HarnessStepContext context = HarnessStepContext
            .builder(AgentId.of("test-agent"), RunId.of("run-admission-timeout"), TurnId.of("turn-admission-timeout"),
                    NOW.plusMillis(25))
            .conversation(step().conversation())
            .build();
        AgentHarness harness =
                AgentHarness.builder().clock(CLOCK).stepAdmissionGate(new HarnessStepAdmissionGate() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("pending-admission", "1");
            }

            @Override
            public CompletionStage<AdmissionDecision> admit(
                    Agent agent, HarnessStepSnapshot snapshot, HarnessStepContext step) {
                return pending;
            }
        }).build();
        {
            assertThatThrownBy(() -> harness.materializeStep(agent(), context).toCompletableFuture().join())
                .hasCauseInstanceOf(StepMaterializationException.class)
                .cause()
                .extracting("code")
                .isEqualTo("harness.step-admission-timeout");
        }
    }

    private static ContextContributor contextResult(String id, List<ContextItem> values) {
        return new ContextContributor() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of(id, "1");
            }

            @Override
            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext context) {
                return CompletableFuture.completedFuture(values);
            }
        };
    }

    private static ToolProvider toolResult(String id, List<Tool> values) {
        return new ToolProvider() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of(id, "1");
            }

            @Override
            public CompletionStage<List<Tool>> tools(HarnessStepContext context) {
                return CompletableFuture.completedFuture(values);
            }
        };
    }

    private static ToolProvider provider(String id, Tool tool) {
        return provider(id, "1", tool);
    }

    private static ContextContributor contextContributor(String providerId, String itemId, String content) {
        return new ContextContributor() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of(providerId, "1");
            }

            @Override
            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext context) {
                return CompletableFuture.completedFuture(List.of(ContextItem.builder(itemId, content, NOW).build()));
            }
        };
    }

    private static ToolProvider provider(String id, String revision, Tool tool) {
        return new ToolProvider() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of(id, revision);
            }

            @Override
            public CompletionStage<List<Tool>> tools(HarnessStepContext context) {
                return CompletableFuture.completedFuture(List.of(tool));
            }
        };
    }

    private static ContextProjector projector(String id, UnaryOperator<List<AgentMessage>> projection) {
        return new ContextProjector() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of(id, "1");
            }

            @Override
            public CompletionStage<List<AgentMessage>> project(List<AgentMessage> messages,
                    HarnessStepContext context) {
                return CompletableFuture.completedFuture(projection.apply(messages));
            }
        };
    }

    private static void assertProjectionFails(List<AgentMessage> causal, ContextProjector projector, String code) {
        AgentHarness harness = AgentHarness.builder().clock(CLOCK).contextProjector(projector).build();
        assertThatThrownBy(() -> harness.materializeStep(agent(), step(causal)).toCompletableFuture().join())
            .hasCauseInstanceOf(StepMaterializationException.class)
            .cause()
            .extracting("code")
            .isEqualTo(code);
    }

    private static ToolExposurePolicy exposurePolicy(String id, Set<String> exposed, AtomicReference<List<String>> seen) {
        return new ToolExposurePolicy() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of(id, "1");
            }

            @Override
            public CompletionStage<Set<String>> exposedToolNames(
                    List<ToolSpec> tools, HarnessStepContext context) {
                seen.set(tools.stream().map(value -> value.name()).toList());
                return CompletableFuture.completedFuture(exposed);
            }
        };
    }

    private static HarnessRuntimeIdentity runtimeIdentity(ToolProvider provider) {
        AgentHarness harness = AgentHarness
            .builder()
            .clock(CLOCK)
            .runtimeGeneration(7L)
            .toolProvider(provider)
            .build();
        {
            return harness.materializeStep(agent(), step()).toCompletableFuture().join().runtime();
        }
    }

    private static HarnessStepContext step() {
        return step(List.of(AgentMessage.system(MessageId.of("system"), "authority"),
                AgentMessage.user(MessageId.of("request"), "request")));
    }

    private static HarnessStepContext step(List<AgentMessage> conversation) {
        return HarnessStepContext
            .builder(AgentId.of("test-agent"), RunId.of("run-1"), TurnId.of("turn-1"), NOW.plusSeconds(60))
            .conversation(conversation)
            .build();
    }

    private static Agent agent(Tool... tools) {
        return Agent
            .builder()
            .id("test-agent")
            .instructions("Test instructions")
            .model(model())
            .tools(List.of(tools))
            .build();
    }

    private static AgentModel model() {
        return model("test-model");
    }

    private static AgentModel model(String id) {
        return new AgentModel() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            @Override
            public CompletionStage<ModelResponse> generate(
                    ModelRequest request,
                    ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                throw new AssertionError("materialization must not call model");
            }
        };
    }

    private static ModelOptionsContributor modelOptions(String id, Map<String, Object> values) {
        return new ModelOptionsContributor() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of(id, "1");
            }

            @Override
            public CompletionStage<Map<String, Object>> contribute(ResolvedModel model,
                    Map<String, Object> lockedOptions, HarnessStepContext context) {
                return CompletableFuture.completedFuture(values);
            }
        };
    }

    private static Tool tool(String name, String output) {
        return Tool
            .builder(name)
            .description("Return " + output)
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success(output))
            .build();
    }

    private static HarnessStepAdmissionGate admissionGate(String id) {
        return new HarnessStepAdmissionGate() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of(id, "1");
            }

            @Override
            public CompletionStage<AdmissionDecision> admit(
                    Agent agent, HarnessStepSnapshot snapshot, HarnessStepContext context) {
                return CompletableFuture.completedFuture(AdmissionDecision.accept("a"
                        + "ccepted", "accepted"));
            }
        };
    }

    private static List<AgentMessage> withLast(List<AgentMessage> prefix, AgentMessage last) {
        ArrayList<AgentMessage> messages = new ArrayList<>(prefix);
        messages.add(last);
        return List.copyOf(messages);
    }
}
