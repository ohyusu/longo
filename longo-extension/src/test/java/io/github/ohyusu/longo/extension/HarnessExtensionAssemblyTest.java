package io.github.ohyusu.longo.extension;

import io.github.ohyusu.longo.api.tool.ToolSpec;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.identity.AgentId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.tool.ToolResult;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.context.ContextContributor;
import io.github.ohyusu.longo.harness.context.ContextItem;
import io.github.ohyusu.longo.harness.HarnessRuntimeIdentity;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.HarnessStepSnapshot;
import io.github.ohyusu.longo.harness.model.ModelOptionsContributor;
import io.github.ohyusu.longo.harness.model.ModelSelectionContext;
import io.github.ohyusu.longo.harness.step.ContributionIdentity;
import io.github.ohyusu.longo.harness.model.ResolvedModel;
import io.github.ohyusu.longo.harness.model.StepModelSelector;
import io.github.ohyusu.longo.harness.tool.ToolExposurePolicy;
import io.github.ohyusu.longo.harness.tool.ToolProvider;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HarnessExtensionAssemblyTest {
    private static final Instant NOW = Instant.parse("2026-08-14T10:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final String HOST_DIGEST = "a".repeat(64);

    @Test
    void immutableBundleContributesTypedDomainsWithHostArtifactEvidence() {
        ContributionIdentity declared =
                new ContributionIdentity("jira-tools", "provider-v1", Optional.of("b".repeat(64)));
        HarnessExtension extension = HarnessExtension
            .builder(descriptor())
            .contextContributor(context("jira-context", "issue facts"))
            .toolProvider(tools(declared, tool("jira_get")))
            .build();
        AgentHarness.Builder builder = AgentHarness.builder().clock(CLOCK).runtimeGeneration(42L);
        HarnessExtensionAssembly.assembleInto(builder, List.of(resolved(extension)));

        AgentHarness harness = builder.build();
        {
            HarnessStepSnapshot snapshot = harness.materializeStep(agent(), step()).toCompletableFuture().join();
            assertThat(snapshot.contextItems())
                .singleElement()
                .satisfies(value -> {
                    assertThat(value.item().content()).isEqualTo("issue facts");
                    assertThat(value.contributor().artifactDigest()).contains(HOST_DIGEST);
                });
            assertThat(snapshot.tools())
                .singleElement()
                .satisfies(value -> {
                    assertThat(value.tool().spec().name()).isEqualTo("jira_get");
                    assertThat(value.provider().artifactDigest()).contains(HOST_DIGEST);
                    assertThat(value.provider().artifactDigest()).isNotEqualTo(Optional.of("b".repeat(64)));
                });
            assertThat(snapshot.runtime().generation()).isEqualTo(42L);
        }
    }

    @Test
    void harnessFaceDeliversTypedSelectionPresentationAndOptions() {
        StepModelSelector selector = new StepModelSelector() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("selector", "1");
            }

            @Override
            public CompletionStage<ContributionIdentity> select(ModelSelectionContext context) {
                assertThat(context.tools()).isEmpty();
                return CompletableFuture.completedFuture(context.candidates().get(0).provider());
            }
        };
        ToolExposurePolicy hideAll = new ToolExposurePolicy() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("hide-all", "1");
            }

            @Override
            public CompletionStage<Set<String>> exposedToolNames(
                    List<ToolSpec> tools, HarnessStepContext context) {
                return CompletableFuture.completedFuture(Set.of());
            }
        };
        ModelOptionsContributor options = new ModelOptionsContributor() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of("options", "1");
            }

            @Override
            public CompletionStage<Map<String, Object>> contribute(ResolvedModel model,
                    Map<String, Object> lockedOptions, HarnessStepContext context) {
                return CompletableFuture.completedFuture(Map.of("temperature", 0.25));
            }
        };
        HarnessExtension extension = HarnessExtension
            .builder(descriptor())
            .toolProvider(tools(ContributionIdentity.of("tools", "1"), tool("hidden")))
            .toolExposurePolicy(hideAll)
            .modelSelector(selector)
            .modelOptionsContributor(options)
            .build();
        AgentHarness.Builder builder = AgentHarness.builder().clock(CLOCK);
        HarnessExtensionAssembly.assembleInto(builder, List.of(resolved(extension)));

        AgentHarness harness = builder.build();
        {
            HarnessStepSnapshot snapshot = harness.materializeStep(agent(), step()).toCompletableFuture().join();

            assertThat(snapshot.tools()).isEmpty();
            assertThat(snapshot.providerRequest().options()).containsEntry("temperature", 0.25);
            assertThat(snapshot.runtime().capabilityDigest()).matches("[0-9a-f]{64}");
        }
    }

    @Test
    void invalidProfileDoesNotPartiallyMutateHarnessBuilder() {
        HarnessExtension first = HarnessExtension
            .builder(descriptor())
            .toolProvider(tools(ContributionIdentity.of("first", "1"), tool("first")))
            .build();
        HarnessExtension duplicate = HarnessExtension
            .builder(new ExtensionDescriptor("io.test.jira", "2"))
            .toolProvider(tools(ContributionIdentity.of("second", "1"), tool("second")))
            .build();
        AgentHarness.Builder builder = AgentHarness.builder().clock(CLOCK);

        assertThatThrownBy(() -> HarnessExtensionAssembly.assembleInto(builder,
                List.of(resolved(first), resolved(duplicate))))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Duplicate Extension id");

        AgentHarness harness = builder.build();
        {
            HarnessStepSnapshot snapshot = harness.materializeStep(agent(), step()).toCompletableFuture().join();
            assertThat(snapshot.tools()).isEmpty();
            assertThat(snapshot.contextItems()).isEmpty();
        }
    }

    @Test
    void selectorCollisionDoesNotApplyAdditiveContributions() {
        StepModelSelector existing = selector("existing-selector");
        HarnessExtension extension = HarnessExtension
            .builder(descriptor())
            .toolProvider(tools(ContributionIdentity.of("extension-tools", "1"), tool("must_not_leak")))
            .modelSelector(selector("extension-selector"))
            .build();
        AgentHarness.Builder builder = AgentHarness.builder().clock(CLOCK).modelSelector(existing);

        assertThatThrownBy(() -> HarnessExtensionAssembly.assembleInto(builder, List.of(resolved(extension))))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("Only one StepModelSelector");

        HarnessStepSnapshot snapshot = builder.build().materializeStep(agent(), step()).toCompletableFuture().join();
        assertThat(snapshot.tools()).isEmpty();
    }

    @Test
    void duplicateTypedProviderIdIsRejectedEvenAcrossRevisions() {
        ToolProvider first = tools(ContributionIdentity.of("same", "1"), tool("first"));
        ToolProvider second = tools(ContributionIdentity.of("same", "2"), tool("second"));

        assertThatThrownBy(() -> HarnessExtension
            .builder(descriptor())
            .toolProvider(first)
            .toolProvider(second)
            .build())
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Duplicate ToolProvider id: same");
    }

    @Test
    void resolvedArtifactMustMatchAuthorDescriptor() {
        HarnessExtension extension = HarnessExtension.builder(descriptor()).build();
        ResolvedExtensionArtifact other = new ResolvedExtensionArtifact(manifest(
                        new ExtensionDescriptor("io.test.other", "1")), HOST_DIGEST, "maven:io.test:other:1");

        assertThatThrownBy(() -> new ResolvedHarnessExtension(extension, other))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("descriptor does not match");
    }

    @Test
    void resolvedArtifactMustDeclareTheHarnessFace() {
        HarnessExtension extension = HarnessExtension.builder(descriptor()).build();
        ExtensionPackageManifest uiOnly = new ExtensionPackageManifest(
                ExtensionPackageManifest.SCHEMA_VERSION, descriptor(), "0.1.x",
                Map.of("ui", "io.test.UiExtension"));
        ResolvedExtensionArtifact artifact = new ResolvedExtensionArtifact(uiOnly, HOST_DIGEST, "maven:io.test:ui:1");

        assertThatThrownBy(() -> new ResolvedHarnessExtension(extension, artifact))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("does not declare a Harness entrypoint");
    }

    @Test
    void revisionFramesPreserveFieldBoundariesEvenWithEmbeddedNewlines() {
        HarnessExtension first = HarnessExtension.builder(new ExtensionDescriptor("io.test.jira", "a"))
            .toolProvider(tools(ContributionIdentity.of("tools", "b\ntools\nc"), tool("jira_get")))
            .build();
        HarnessExtension second = HarnessExtension.builder(new ExtensionDescriptor("io.test.jira", "a\ntools\nb"))
            .toolProvider(tools(ContributionIdentity.of("tools", "c"), tool("jira_get")))
            .build();

        assertThat(providerId(first, "jira_get")).isEqualTo(providerId(second, "jira_get"));
        assertThat(runtime(first).capabilityDigest()).isNotEqualTo(runtime(second).capabilityDigest());
    }

    @Test
    void sameResolvedProfileHasDeterministicRuntimeCapabilityDigest() {
        HarnessExtension extension = HarnessExtension
            .builder(descriptor())
            .toolProvider(tools(ContributionIdentity.of("jira-tools", "1"), tool("jira_get")))
            .build();

        HarnessRuntimeIdentity first = runtime(extension);
        HarnessRuntimeIdentity second = runtime(extension);

        assertThat(first.capabilityDigest()).isEqualTo(second.capabilityDigest());
    }

    @Test
    void authorArtifactAssertionCannotChangeHostResolvedRuntimeIdentity() {
        HarnessExtension first = HarnessExtension
            .builder(descriptor())
            .toolProvider(
                    tools(new ContributionIdentity("jira-tools", "1", Optional.of("b".repeat(64))), tool("jira_get")))
            .build();
        HarnessExtension second = HarnessExtension
            .builder(descriptor())
            .toolProvider(
                    tools(new ContributionIdentity("jira-tools", "1", Optional.of("c".repeat(64))), tool("jira_get")))
            .build();

        assertThat(runtime(first).capabilityDigest()).isEqualTo(runtime(second).capabilityDigest());
    }

    @Test
    void providerIdentityDoesNotDependOnItsListPosition() {
        HarnessExtension original = HarnessExtension
            .builder(descriptor())
            .toolProvider(tools(ContributionIdentity.of("jira-tools", "1"), tool("jira_get")))
            .build();
        HarnessExtension extended = HarnessExtension
            .builder(descriptor())
            .toolProvider(tools(ContributionIdentity.of("new-tools", "1"), tool("new_tool")))
            .toolProvider(tools(ContributionIdentity.of("jira-tools", "1"), tool("jira_get")))
            .build();

        assertThat(providerId(original, "jira_get")).isEqualTo(providerId(extended, "jira_get"));
    }

    @Test
    void distinctExactProviderIdsRemainDistinctAfterAssembly() {
        ContributionIdentity first = ContributionIdentity.of(String.valueOf((char) 0xD800), "1");
        ContributionIdentity second = ContributionIdentity.of(String.valueOf((char) 0xD801), "1");
        HarnessExtension extension = HarnessExtension
            .builder(descriptor())
            .toolProvider(tools(first, tool("first")))
            .toolProvider(tools(second, tool("second")))
            .build();
        AgentHarness.Builder builder = AgentHarness.builder().clock(CLOCK);
        HarnessExtensionAssembly.assembleInto(builder, List.of(resolved(extension)));

        HarnessStepSnapshot snapshot = builder.build().materializeStep(agent(), step()).toCompletableFuture().join();

        assertThat(snapshot.tools()).hasSize(2);
        ContributionIdentity firstWrapped = snapshot.findTool("first").orElseThrow().provider();
        ContributionIdentity secondWrapped = snapshot.findTool("second").orElseThrow().provider();
        assertThat(firstWrapped.id()).isNotEqualTo(secondWrapped.id());
        assertThat(firstWrapped.revision()).isNotEqualTo(secondWrapped.revision());
        assertThat(firstWrapped.artifactDigest()).contains(HOST_DIGEST);
        assertThat(secondWrapped.artifactDigest()).contains(HOST_DIGEST);
    }

    @Test
    void providerIdentityRetainsTheCompleteDeclaredIdDigest() {
        HarnessExtension extension = HarnessExtension
            .builder(descriptor())
            .toolProvider(tools(ContributionIdentity.of("jira-tools", "1"), tool("jira_get")))
            .build();

        assertThat(providerId(extension, "jira_get"))
            .isEqualTo(
                    "extension.io.test.jira.tools." + "5c27b9f162a6af29ab638a4cf6cb37d9" + "10798a869ae7b17ef5978fe57bc39b1d");
    }

    @Test
    void packageManifestStaysACompatibilityEnvelopeNotAnAuthorityModel() {
        assertThat(List.of(ExtensionPackageManifest.class.getRecordComponents()))
            .extracting(component -> component.getName())
            .containsExactly("schemaVersion", "descriptor", "requiresAgentApi", "entrypoints");

        assertThatThrownBy(() -> new ExtensionPackageManifest(ExtensionPackageManifest.SCHEMA_VERSION + 1, descriptor(),
                "0.1.x", Map.of("harness", "io.test.JiraHarnessExtension")))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("Unsupported");
        assertThatThrownBy(() -> new ExtensionPackageManifest(ExtensionPackageManifest.SCHEMA_VERSION, descriptor(),
                "0.1.x", Map.of()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("entrypoints");

        ExtensionPackageManifest manifest = manifest(descriptor());
        assertThat(manifest.entrypoints()).containsExactly(Map.entry("harness", "io.test.JiraHarnessExtension"));
    }

    @Test
    void publicSpiHasNoPluginRuntimeOrLifecycleCallbackSurface() {
        Set<Class<?>> publicTypes = Set.of(ExtensionDescriptor.class, ExtensionPackageManifest.class,
                HarnessExtension.class, HarnessExtension.Builder.class, ResolvedExtensionArtifact.class,
                ResolvedHarnessExtension.class, HarnessExtensionAssembly.class);

        assertThat(publicTypes)
            .extracting(Class::getSimpleName)
            .noneMatch(name -> name.matches(
                    ".*(ContributionType|ExtensionPoint|ServiceKey|" + "PluginContext|Registry|Registrar|Loader|Runtime).*"));
        assertThat(publicTypes
            .stream()
            .flatMap(type -> List.of(type.getMethods()).stream())
            .map(method -> method.getName().toLowerCase()))
            .noneMatch(name -> name.matches(
                    "install|activate|deactivate|unload|reload|lookup|" + "register|require|emit|subscribe"));
    }

    @Test
    void suppliedStatefulCapabilityIsBorrowedNotSilentlyClosed() {
        AtomicInteger closes = new AtomicInteger();
        CloseAwareToolProvider provider = new CloseAwareToolProvider(closes);
        HarnessExtension extension = HarnessExtension.builder(descriptor()).toolProvider(provider).build();
        AgentHarness.Builder builder = AgentHarness.builder().clock(CLOCK);
        HarnessExtensionAssembly.assembleInto(builder, List.of(resolved(extension)));

        AgentHarness harness = builder.build();
        {
            assertThat(harness
                .materializeStep(agent(), step())
                .toCompletableFuture()
                .join()
                .findTool("owned_elsewhere"))
                .isPresent();
        }

        assertThat(closes).as("Step, Harness and assembly must not close borrowed providers").hasValue(0);
        provider.close();
        provider.close();
        assertThat(closes).as("the explicit owner closes its provider exactly once").hasValue(1);
    }

    private static HarnessRuntimeIdentity runtime(HarnessExtension extension) {
        AgentHarness.Builder builder = AgentHarness.builder().clock(CLOCK).runtimeGeneration(7L);
        HarnessExtensionAssembly.assembleInto(builder, List.of(resolved(extension)));
        AgentHarness harness = builder.build();
        {
            return harness.materializeStep(agent(), step()).toCompletableFuture().join().runtime();
        }
    }

    private static String providerId(HarnessExtension extension, String toolName) {
        AgentHarness.Builder builder = AgentHarness.builder().clock(CLOCK).runtimeGeneration(7L);
        HarnessExtensionAssembly.assembleInto(builder, List.of(resolved(extension)));
        AgentHarness harness = builder.build();
        {
            return harness
                .materializeStep(agent(), step())
                .toCompletableFuture()
                .join()
                .findTool(toolName)
                .orElseThrow()
                .provider()
                .id();
        }
    }

    private static ResolvedHarnessExtension resolved(HarnessExtension extension) {
        return new ResolvedHarnessExtension(extension,
                new ResolvedExtensionArtifact(manifest(extension.descriptor()), HOST_DIGEST,
                        "maven:io.test:jira:" + extension.descriptor().version()));
    }

    private static ExtensionDescriptor descriptor() {
        return new ExtensionDescriptor("io.test.jira", "1");
    }

    private static ExtensionPackageManifest manifest(ExtensionDescriptor descriptor) {
        return ExtensionPackageManifest.harness(descriptor, "0.1.x", "io.test.JiraHarnessExtension");
    }

    private static StepModelSelector selector(String id) {
        return new StepModelSelector() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of(id, "1");
            }

            @Override
            public CompletionStage<ContributionIdentity> select(ModelSelectionContext context) {
                return CompletableFuture.completedFuture(context.candidates().get(0).provider());
            }
        };
    }

    private static ContextContributor context(String id, String value) {
        return new ContextContributor() {
            @Override
            public ContributionIdentity identity() {
                return ContributionIdentity.of(id, "1");
            }

            @Override
            public CompletionStage<List<ContextItem>> contribute(HarnessStepContext step) {
                return CompletableFuture.completedFuture(List.of(ContextItem.builder(id, value, NOW).build()));
            }
        };
    }

    private static ToolProvider tools(ContributionIdentity identity, Tool tool) {
        return new ToolProvider() {
            @Override
            public ContributionIdentity identity() {
                return identity;
            }

            @Override
            public CompletionStage<List<Tool>> tools(HarnessStepContext step) {
                return CompletableFuture.completedFuture(List.of(tool));
            }
        };
    }

    private static Tool tool(String name) {
        return Tool
            .builder(name)
            .description("Test tool")
            .effect(EffectKind.READ_ONLY)
            .synchronous((invocation, context) -> ToolResult.success("ok"))
            .build();
    }

    private static final class CloseAwareToolProvider implements ToolProvider, AutoCloseable {
        private final AtomicInteger closes;

        private CloseAwareToolProvider(AtomicInteger closes) {
            this.closes = closes;
        }

        @Override
        public ContributionIdentity identity() {
            return ContributionIdentity.of("close-aware", "1");
        }

        @Override
        public CompletionStage<List<Tool>> tools(HarnessStepContext step) {
            return CompletableFuture.completedFuture(List.of(tool("owned_elsewhere")));
        }

        @Override
        public void close() {
            closes.compareAndSet(0, 1);
        }
    }

    private static HarnessStepContext step() {
        return HarnessStepContext
            .builder(AgentId.of("test-agent"), RunId.of("run-1"), TurnId.of("turn-1"), NOW.plusSeconds(60))
            .conversation(List.of(AgentMessage.system(MessageId.of("system"), "Test instructions"),
                    AgentMessage.user(MessageId.of("request"), "request")))
            .build();
    }

    private static Agent agent() {
        return Agent
            .builder()
            .id("test-agent")
            .instructions("Test instructions")
            .model(new AgentModel() {
                @Override
                public String id() {
                    return "test-model";
                }

                @Override
                public ModelCapabilities capabilities() {
                    return ModelCapabilities.toolCallingModel();
                }

                @Override
                public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                        Consumer<ModelStreamEvent> sink) {
                    throw new AssertionError("materialization must not call model");
                }
            })
            .build();
    }
}
