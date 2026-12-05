package io.github.ohyusu.longo.producthost;

import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.*;
import io.github.ohyusu.longo.api.runtime.*;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.core.model.*;
import io.github.ohyusu.longo.governance.approval.ApprovalDecision;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductModelFactory;
import io.github.ohyusu.longo.producthost.provider.ProductProviderUsageNormalizer;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProductModelAccountingHostTest {
    @TempDir
    Path workspace;
    @TempDir
    Path state;

    @Test
    void customAccountingCannotSilentlyReceiveOuterPhysicalRetriesThroughLegacyAssembly() {
        class CustomAccounted implements AgentModel, ModelAttemptEvidence {
            public String id() {
                return "custom-accounting";
            }

            public String modelId() {
                return id();
            }

            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            public ModelAttemptPolicy policy() {
                return new ModelAttemptPolicy("custom", ModelAttemptPolicy.CostMode.STRICT, true, Duration.ofSeconds(5),
                        2, Set.of());
            }

            public Optional<AcceptedOutcome> acceptedOutcome(ModelRequest request, ModelCallContext context) {
                return Optional.empty();
            }

            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                throw new AssertionError("assembly cannot dispatch");
            }
        }
        assertThatThrownBy(() -> ProductModelHandle.borrowed(new CustomAccounted()))
            .isInstanceOf(IllegalArgumentException.class)
            .hasMessageContaining("explicit physical Provider assembly");
    }

    @Test
    void actualHostAssemblyKeepsAccountingVisibleAndProductRetriesInsideItsBudget() {
        actualHostAssembly(false, 2);
    }

    @Test
    void explicitAssemblyPreservesLogicalDecoratorAndSeparateEvidenceWithOneReservationPerPhysicalCall() {
        actualHostAssembly(true, 2);
    }

    @Test
    void workspaceBindingCannotAddPhysicalRetriesBeyondTheAccountingBudget() {
        actualHostAssembly(false, 1);
    }

    private void actualHostAssembly(boolean decorated, int maximumAttempts) {
        var calls = new AtomicInteger();
        AgentModel raw = new AgentModel() {
            public String id() {
                return "accounted-product-fixture";
            }

            public ModelCapabilities capabilities() {
                return ModelCapabilities.toolCallingModel();
            }

            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                assertThat(context.singlePhysicalAttempt()).isTrue();
                if (calls.incrementAndGet() == 1) {
                    return CompletableFuture.failedFuture(
                            new ModelExecutionException(ModelFailureKind.KNOWN_FAILURE, "OPENAI_HTTP_429", "limited"));
                }
                return CompletableFuture.completedFuture(
                        new ModelResponse(AgentMessage.assistant(MessageId.of("answer"), "No change requested",
                                        List.of()), Optional.of("response"), ModelResponseStatus.COMPLETE, "stop",
                                new ModelUsage(1, 1, new BigDecimal("0.1")), Map.of()));
            }
        };
        var ledger = new InMemoryModelAttemptStore(Clock.systemUTC());
        var accounted = new AccountedAgentModel(raw, ledger,
                new ModelAttemptPolicy("product-test", ModelAttemptPolicy.CostMode.STRICT, true, Duration.ofSeconds(5),
                        maximumAttempts, Set.of("OPENAI_HTTP_429")), ignored -> new ModelAttemptCost(new BigDecimal("0.2"), true),
                Clock.systemUTC());
        assertThatThrownBy(() -> ProductModelHandle.borrowed(accounted))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("explicit physical Provider assembly");
        var traced = new AtomicInteger();        UnaryOperator<AgentModel> logical =
                delegate -> new AgentModel() {
            public String id() {
                return delegate.id();
            }

            public ModelCapabilities capabilities() {
                return delegate.capabilities();
            }

            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> sink) {
                traced.incrementAndGet();
                assertThat(context.singlePhysicalAttempt()).isFalse();
                return delegate.generate(request, context, sink);
            }
        };
        var evidenceReads = new AtomicInteger();
        var configuration = ProductHostConfiguration.fromEnvironment(Map.of("LONGO_PROVIDER", "openai",
                        "LONGO_MODEL", "fixture-model", "OPENAI_API_KEY", "fixture-secret",
                        "LONGO_WORKSPACE", workspace.toString(), "LONGO_SESSION_DIRECTORY",
                        state.resolve("sessions").toString()), workspace);
        var host = new LongoCodeProductHost(configuration,
                selected -> {
                    if (!decorated) {
                        return ProductModelHandle.owned(accounted, instrument -> {
                            var assembled = accounted.decorateProvider(instrument);
                            return new ProductModelHandle.Invocation(assembled, Optional.of(assembled));
                        }, ProductProviderUsageNormalizer.totalsOnly(),
                                ProductModelFactory.builtInCapabilityProfile(selected), Optional.empty(), () -> {});
                    }                    return ProductModelHandle.owned(logical.apply(accounted),
                            instrument -> {
                                var assembled = accounted.decorateProvider(instrument);
                                ModelAttemptEvidence reader = new ModelAttemptEvidence() {
                                    public String modelId() {
                                        return assembled.id();
                                    }

                                    public ModelAttemptPolicy policy() {
                                        return assembled.policy();
                                    }

                                    public Optional<AcceptedOutcome> acceptedOutcome(ModelRequest request,
                                            ModelCallContext context) {
                                        evidenceReads.incrementAndGet();
                                        return assembled.acceptedOutcome(request, context);
                                    }
                                };
                                return new ProductModelHandle.Invocation(logical.apply(assembled), Optional.of(reader));
                            }, ProductProviderUsageNormalizer.totalsOnly(),
                            ProductModelFactory.builtInCapabilityProfile(selected), Optional.empty(), () -> {});
                }, ProductModelFactory::builtInCapabilityProfile, Optional.empty()) {
            @Override
            protected AgentRunner createTaskRunner(ProductTaskRuntime runtime) {
                AgentRunner actual = super.createTaskRunner(runtime);
                return new AgentRunner() {
                    public AgentRunHandle start(Agent agent, AgentRequest request) {
                        var invocation = runtime.modelInvocation().orElseThrow();
                        assertThat(invocation.model()).isSameAs(agent.model());
                        assertThat(invocation.attemptEvidence()).isPresent();
                        if (decorated) {
                            assertThat(agent.model()).isNotInstanceOf(ModelAttemptEvidence.class);
                        } else {
                            assertThat(agent.model()).isInstanceOf(ModelAttemptEvidence.class);
                            ModelAttemptEvidence bound = (ModelAttemptEvidence) agent.model();
                            assertThat(bound.modelId()).isEqualTo(invocation.attemptEvidence().orElseThrow().modelId());
                            assertThat(bound.policy()).isEqualTo(invocation.attemptEvidence().orElseThrow().policy());
                        }
                        return actual.start(agent, request);
                    }

                    public void close() {
                        actual.close();
                    }
                };
            }
        };
        try (var task = host.open(CodeTaskRequest.normal(request -> CompletableFuture.completedFuture(
                new ApprovalDecision(ApprovalDecision.Outcome.REJECTED, "test", "No tool expected", Instant.now()))))) {
            AgentResult result = task.start(AgentRequest.text("Inspect only")).await().runtimeResult();
            assertThat(calls).hasValue(maximumAttempts);
            if (maximumAttempts == 1) {
                assertThat(result.termination()).isNotEqualTo(RunTermination.COMPLETED);
            } else {
                assertThat(result.termination()).isEqualTo(RunTermination.COMPLETED);
            }
            if (decorated) {
                assertThat(traced).hasValue(1);
                assertThat(evidenceReads).hasValue(0);
            }
        }
    }
}
