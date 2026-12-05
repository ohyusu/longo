package io.github.ohyusu.longo.producthost.provider;

import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelExecutionException;
import io.github.ohyusu.longo.api.model.ModelFailureKind;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelResponseStatus;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.producthost.context.ToolResultCompactionProjector.ProjectionReceipt;
import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.math.BigDecimal;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ProductProviderTelemetryModelTest {
    @Test
    void recordsProviderNeutralUsageAndNativeTimingWithoutRetainingContent() {
        ProductModelPricingProfile pricing = new ProductModelPricingProfile("USD", BigDecimal.ONE, new BigDecimal("0.1"),
                BigDecimal.ONE, new BigDecimal("2"), "catalog-v1", URI.create("https://example.com/pricing"));
        ProductProviderTelemetry telemetry =
                new ProductProviderTelemetry(Optional.of(pricing),
                        ProductModelCapabilityProfile.automaticPrefix(1_000_000));
        AtomicInteger clock = new AtomicInteger();
        long[] nanos = {0, 5_000_000, 20_000_000};
        AgentModel delegate = new ImmediateModel(response(), true);
        ProductProviderTelemetryModel model = new ProductProviderTelemetryModel(delegate, ignored -> new ProductProviderUsage(100,
                75, 0, 20, 12, true, true, false, true, true), telemetry, () -> nanos[clock.getAndIncrement()]);
        List<ModelStreamEvent> events = new ArrayList<>();

        ModelResponse observed = model.generate(request(), context(), events::add).toCompletableFuture().join();

        assertThat(observed.message().requireTextOnly()).isEqualTo("private-response-fixture");
        assertThat(events).hasSize(2);
        assertThat(events.get(1)).isInstanceOfSatisfying(ModelStreamEvent.ProviderEvent.class, event -> {
            assertThat(event.code()).isEqualTo(ProductProviderTelemetryModel.EVENT_CODE);
            assertThat(event.attributes())
                .containsEntry("cacheReadInputTokens", "75")
                .containsEntry("reasoningOutputTokens", "12")
                .containsEntry("estimatedCost", "0.0000725")
                .containsEntry("estimatedCostCurrency", "USD")
                .containsEntry("estimatedCostComplete", "true")
                .containsEntry("pricingCatalogRevision", "catalog-v1")
                .containsEntry("pricingSource", "https://example.com/pricing")
                .containsEntry("firstEventMillis", "5")
                .containsEntry("completionMillis", "20")
                .containsEntry("terminationKind", "COMPLETED")
                .containsEntry("failureCode", "")
                .containsEntry("emittedEvent", "true")
                .containsEntry("providerResponseObserved", "true")
                .containsEntry("cancellationRequested", "false")
                .containsEntry("requestShape", "INITIAL")
                .containsEntry("requestShapeChangeReasons", "")
                .containsEntry("contextWindowTokens", "1000000")
                .containsEntry("contextWindowMode", "SHARED")
                .containsEntry("promptCacheMode", "AUTOMATIC_PREFIX")
                .containsEntry("contextManifestSources", "user-input")
                .containsEntry("contextManifestMessages", "1")
                .containsEntry("contextManifestContextMessages", "0")
                .containsEntry("contextManifestProjectionTaggedMessages", "0")
                .containsEntry("contextManifestToolDefinitions", "0")
                .containsEntry("requestMessages", "1");
            assertThat(event.attributes().get("contextManifestDigest")).hasSize(64).matches("[0-9a-f]{64}");
            assertThat(event.toString()).doesNotContain("private-response-fixture");
        });
        assertThat(telemetry.snapshot()).satisfies(snapshot -> {
            assertThat(snapshot.calls()).isEqualTo(1);
            assertThat(snapshot.settledCalls()).isEqualTo(1);
            assertThat(snapshot.unsettledCalls()).isZero();
            assertThat(snapshot.usage().cacheReadInputTokens()).isEqualTo(75);
            assertThat(snapshot.latestCallSettled()).isTrue();
            assertThat(snapshot.latestCallUsage().inputTokens()).isEqualTo(100);
            assertThat(snapshot.latestCallUsage().cacheReadInputTokens()).isEqualTo(75);
            assertThat(snapshot.estimatedCost()).get().extracting(ProductCostQuote::decimalAmount).isEqualTo(
                    "0.0000725");
            assertThat(snapshot.firstEventP95Millis()).isEqualTo(5);
            assertThat(snapshot.completionP95Millis()).isEqualTo(20);
        });
        assertThat(telemetry.evidenceData())
            .containsEntry("estimatedCost", "0.0000725")
            .containsEntry("estimatedCostCurrency", "USD")
            .containsEntry("estimatedCostComplete", true)
            .containsEntry("estimatedPricingCatalogRevision", "catalog-v1")
            .containsEntry("estimatedPricingSource", "https://example.com/pricing")
            .containsEntry("contextWindowTokens", "1000000")
            .containsEntry("contextWindowMode", "SHARED")
            .containsEntry("promptCacheMode", "AUTOMATIC_PREFIX")
            .containsEntry("latestContextManifestSources", List.of("user-input"))
            .containsEntry("latestContextManifestMessages", 1)
            .containsEntry("latestContextManifestContextMessages", 0)
            .containsEntry("latestContextManifestProjectionTaggedMessages", 0)
            .containsEntry("latestContextManifestToolDefinitions", 0)
            .containsEntry("latestCallTerminationKind", "COMPLETED")
            .containsEntry("latestCallFailureCode", "")
            .containsEntry("latestCallEmittedEvent", true)
            .containsEntry("latestCallProviderResponseObserved", true)
            .containsEntry("latestCallCancellationRequested", false)
            .containsEntry("providerCallEvidenceLimit", ProductProviderTelemetry.MAX_CALL_EVIDENCE)
            .containsEntry("providerCallEvidenceOmitted", 0)
            .containsEntry("providerCallEvidenceComplete", true);
        assertThat(telemetry.evidenceData().get("providerCallEvidence")).isInstanceOf(List.class);
        List<?> callEvidence = (List<?>) telemetry.evidenceData().get("providerCallEvidence");
        assertThat(callEvidence).hasSize(1);
        assertThat(callEvidence.get(0)).isInstanceOf(Map.class);
        Map<?, ?> firstCall = (Map<?, ?>) callEvidence.get(0);
        assertThat(firstCall.get("call")).isEqualTo(1);
        assertThat(firstCall.get("modelId")).isEqualTo("fixture");
        assertThat(firstCall.get("runId")).isEqualTo("run");
        assertThat(firstCall.get("turnId")).isEqualTo("turn");
        assertThat(firstCall.get("purpose")).isEqualTo("task");
        assertThat(firstCall.get("terminationKind")).isEqualTo("COMPLETED");
        assertThat(firstCall.get("inputTokens")).isEqualTo("100");
        assertThat(firstCall.get("cacheReadInputTokens")).isEqualTo("75");
        assertThat(firstCall.get("reasoningOutputTokens")).isEqualTo("12");
        assertThat(firstCall.get("firstEventMillisReported")).isEqualTo(true);
        assertThat(firstCall.get("firstEventMillis")).isEqualTo(5L);
        assertThat(firstCall.get("completionMillis")).isEqualTo(20L);
        assertThat(firstCall.get("requestShape")).isEqualTo("INITIAL");
        assertThat(firstCall.get("contextManifestSources")).isEqualTo(List.of("user-input"));
        assertThat(telemetry.evidenceData().toString()).doesNotContain("private-response-fixture");
        assertThat((String) telemetry.evidenceData().get("latestContextManifestDigest")).hasSize(64).matches(
                "[0-9a-f]{64}");
    }

    @Test
    void stripsProductPurposeBeforeProviderAndIsolatesAuxiliaryRequestShapeHistory() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        List<ModelRequest> observedRequests = new ArrayList<>();
        AgentModel delegate = new AgentModel() {
            @Override
            public String id() {
                return "recording-provider";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                observedRequests.add(request);
                return CompletableFuture.completedFuture(response());
            }
        };
        ProductProviderTelemetryModel model =
                new ProductProviderTelemetryModel(delegate, ProductProviderUsageNormalizer.totalsOnly(), telemetry);
        AgentMessage first = AgentMessage.user(MessageId.of("user-first"), "first");
        AgentMessage second = AgentMessage.assistant(MessageId.of("assistant-second"), "second", List.of());
        ModelRequest taskStart = new ModelRequest(List.of(first), List.of(), Map.of());
        ModelRequest compaction = new ModelRequest(List.of(first), List.of(),
                Map.of(ProductProviderTelemetryModel.PURPOSE_OPTION, "conversation-compaction", "maxTokens", 4_096));
        ModelRequest taskContinuation = new ModelRequest(List.of(first, second), List.of(), Map.of());

        model
            .generate(taskStart, context(), ignored -> {})
            .toCompletableFuture()
            .join();
        model
            .generate(compaction, context(), ignored -> {})
            .toCompletableFuture()
            .join();
        model
            .generate(taskContinuation, context(), ignored -> {})
            .toCompletableFuture()
            .join();

        assertThat(observedRequests).hasSize(3);
        assertThat(observedRequests.get(1).options())
            .doesNotContainKey(ProductProviderTelemetryModel.PURPOSE_OPTION)
            .containsEntry("maxTokens", 4_096);
        List<?> calls = (List<?>) telemetry.evidenceData().get("providerCallEvidence");
        List<String> purposes = calls
            .stream()
            .map(call -> String.valueOf(((Map<?, ?>) call).get("purpose")))
            .toList();
        List<String> shapes =
                calls
            .stream()
            .map(call -> String.valueOf(((Map<?, ?>) call).get("requestShape")))
            .toList();
        assertThat(purposes).containsExactly("task", "conversation-compaction", "task");
        assertThat(shapes).containsExactly("INITIAL", "INITIAL", "APPEND_ONLY");
        assertThat(telemetry.evidenceData())
            .containsEntry("requestTransitions", 1)
            .containsEntry("appendOnlyRequestTransitions", 1)
            .containsEntry("requestShapeChanges", 0);
    }

    @Test
    void retainsOnlyTheBoundedNewestProviderCallEvidence() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        ProductProviderTelemetryModel model = new ProductProviderTelemetryModel(new ImmediateModel(response(), false),
                ProductProviderUsageNormalizer.totalsOnly(), telemetry);

        for (int call = 0; call < ProductProviderTelemetry.MAX_CALL_EVIDENCE + 1; call++) {
            model
                .generate(request(), context(), ignored -> {})
                .toCompletableFuture()
                .join();
        }

        Map<String, Object> evidence = telemetry.evidenceData();
        assertThat(evidence)
            .containsEntry("providerCallEvidenceOmitted", 1)
            .containsEntry("providerCallEvidenceComplete", false);
        assertThat(evidence.get("providerCallEvidence")).isInstanceOf(List.class);
        List<?> calls = (List<?>) evidence.get("providerCallEvidence");
        assertThat(calls).hasSize(ProductProviderTelemetry.MAX_CALL_EVIDENCE);
        assertThat(((Map<?, ?>) calls.get(0)).get("call")).isEqualTo(2);
        assertThat(((Map<?, ?>) calls.get(calls.size() - 1)).get("call"))
            .isEqualTo(ProductProviderTelemetry.MAX_CALL_EVIDENCE + 1);
        assertThat(AppProtocol.boundedJsonObject(evidence, "providerCallEvidence"))
            .containsEntry("providerCallEvidenceComplete", false);
    }

    @Test
    void invalidOptionalNormalizationCannotChangeTheAuthoritativeResponse() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        AtomicInteger clock = new AtomicInteger();
        long[] nanos = {0, 2_000_000};
        ProductProviderTelemetryModel model = new ProductProviderTelemetryModel(new ImmediateModel(response(), false),
                ignored -> {
                    throw new IllegalArgumentException("broken optional observation");
                }, telemetry, () -> nanos[clock.getAndIncrement()]);

        ModelResponse observed = model
            .generate(request(), context(), ignored -> {})
            .toCompletableFuture()
            .join();

        assertThat(observed).isEqualTo(response());
        assertThat(telemetry.snapshot()).satisfies(snapshot -> {
            assertThat(snapshot.normalizationFailures()).isEqualTo(1);
            assertThat(snapshot.usage().inputTokens()).isEqualTo(100);
            assertThat(snapshot.usage().cacheReadInputTokensReported()).isFalse();
        });
    }

    @Test
    void cancellationPropagatesToTheProviderStage() {
        CompletableFuture<ModelResponse> provider = new CompletableFuture<>();
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        List<ModelStreamEvent> events = new ArrayList<>();
        AgentModel delegate = new AgentModel() {
            @Override
            public String id() {
                return "pending";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return provider;
            }
        };
        ProductProviderTelemetryModel model =
                new ProductProviderTelemetryModel(delegate, ProductProviderUsageNormalizer.totalsOnly(), telemetry);

        CompletableFuture<ModelResponse> observed =
                model.generate(request(), context(), events::add).toCompletableFuture();

        assertThat(observed.cancel(true)).isTrue();
        assertThat(provider.isCancelled()).isTrue();
        assertThat(events)
            .singleElement()
            .isInstanceOfSatisfying(ModelStreamEvent.ProviderEvent.class, event -> assertThat(event.attributes())
                .containsEntry("terminationKind", "CALLER_CANCELLED")
                .containsEntry("failureCode", "CANCELLED")
                .containsEntry("emittedEvent", "false")
                .containsEntry("cancellationRequested", "true"));
        assertThat(telemetry.evidenceData())
            .containsEntry("latestCallTerminationKind", "CALLER_CANCELLED")
            .containsEntry("latestCallCancellationRequested", true)
            .containsEntry("latestCallFailureCode", "CANCELLED");
    }

    @Test
    void providerStageCancellationIsNotMisreportedAsCallerCancellation() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        AgentModel delegate = new AgentModel() {
            @Override
            public String id() {
                return "stage-cancelled";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                return CompletableFuture.failedFuture(new CancellationException("provider stage cancelled"));
            }
        };
        ProductProviderTelemetryModel model =
                new ProductProviderTelemetryModel(delegate, ProductProviderUsageNormalizer.totalsOnly(), telemetry);
        List<ModelStreamEvent> events = new ArrayList<>();

        assertThatThrownBy(() -> model.generate(request(), context(), events::add).toCompletableFuture().join())
            .isInstanceOf(CancellationException.class);

        assertThat(events)
            .singleElement()
            .isInstanceOfSatisfying(ModelStreamEvent.ProviderEvent.class, event -> assertThat(event.attributes())
                .containsEntry("terminationKind", "STAGE_CANCELLED")
                .containsEntry("cancellationRequested", "false"));
    }

    @Test
    void synchronousProviderFailureIsRecordedAsAnUnsettledLatestCall() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        AtomicInteger clock = new AtomicInteger();
        long[] nanos = {0, 3_000_000};
        AgentModel delegate = new AgentModel() {
            @Override
            public String id() {
                return "synchronous-failure";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                throw new IllegalStateException("provider rejected before returning a stage");
            }
        };
        ProductProviderTelemetryModel model = new ProductProviderTelemetryModel(delegate, ProductProviderUsageNormalizer.totalsOnly(), telemetry, () -> nanos[clock.getAndIncrement()]);
        List<ModelStreamEvent> events = new ArrayList<>();

        assertThatThrownBy(() -> model.generate(request(), context(), events::add)).isInstanceOf(
                IllegalStateException.class);

        assertThat(events)
            .singleElement()
            .isInstanceOfSatisfying(ModelStreamEvent.ProviderEvent.class, event -> assertThat(event.attributes())
                .containsEntry("outcome", "UNSETTLED")
                .containsEntry("terminationKind", "UNCLASSIFIED_FAILURE")
                .containsEntry("failureCode", "UNCLASSIFIED_PROVIDER_FAILURE")
                .containsEntry("emittedEvent", "false"));
        assertThat(telemetry.snapshot()).satisfies(snapshot -> {
            assertThat(snapshot.calls()).isEqualTo(1);
            assertThat(snapshot.unsettledCalls()).isEqualTo(1);
            assertThat(snapshot.latestCallSettled()).isFalse();
            assertThat(snapshot.latestCallUsage().inputTokensReported()).isFalse();
        });
    }

    @Test
    void preservesContentFreeProviderFailureIdentityAfterAStreamEvent() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        AtomicInteger clock = new AtomicInteger();
        long[] nanos = {0, 4_000_000, 12_000_000};
        AgentModel delegate = new AgentModel() {
            @Override
            public String id() {
                return "failed-stream";
            }

            @Override
            public ModelCapabilities capabilities() {
                return ModelCapabilities.minimal();
            }

            @Override
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                eventSink.accept(new ModelStreamEvent.OutputTextDelta("private partial output"));
                return CompletableFuture.failedFuture(
                        new ModelExecutionException(ModelFailureKind.UNKNOWN, "FIXTURE_TIMEOUT_OUTCOME_UNKNOWN",
                                "private provider diagnostic", null, Optional.of("private-provider-response-id")));
            }
        };
        ProductProviderTelemetryModel model = new ProductProviderTelemetryModel(delegate, ProductProviderUsageNormalizer.totalsOnly(), telemetry, () -> nanos[clock.getAndIncrement()]);
        List<ModelStreamEvent> events = new ArrayList<>();

        assertThatThrownBy(() -> model.generate(request(), context(), events::add).toCompletableFuture().join())
            .hasCauseInstanceOf(ModelExecutionException.class);

        assertThat(events).hasSize(2);
        assertThat(events.get(1)).isInstanceOfSatisfying(ModelStreamEvent.ProviderEvent.class, event -> {
            assertThat(event.attributes())
                .containsEntry("outcome", "UNSETTLED")
                .containsEntry("terminationKind", "MODEL_OUTCOME_UNKNOWN")
                .containsEntry("failureCode", "FIXTURE_TIMEOUT_OUTCOME_UNKNOWN")
                .containsEntry("emittedEvent", "true")
                .containsEntry("providerResponseObserved", "true")
                .containsEntry("cancellationRequested", "false")
                .containsEntry("firstEventMillis", "4")
                .containsEntry("completionMillis", "12");
            assertThat(event.toString())
                .doesNotContain("private partial output", "private provider diagnostic", "private-provider-response-id");
        });
        assertThat(telemetry.evidenceData())
            .containsEntry("latestCallTerminationKind", "MODEL_OUTCOME_UNKNOWN")
            .containsEntry("latestCallFailureCode", "FIXTURE_TIMEOUT_OUTCOME_UNKNOWN")
            .containsEntry("latestCallEmittedEvent", true)
            .containsEntry("latestCallProviderResponseObserved", true)
            .containsEntry("latestCallCancellationRequested", false);
    }

    @Test
    void validatesSubsetRelationshipsAndPreservesUnknownFactsWhenAccumulating() {
        ProductProviderUsage first = new ProductProviderUsage(100, 60, 10, 20, 8, true, true, true, true, true);
        ProductProviderUsage second = new ProductProviderUsage(40, 0, 0, 5, 0, true, false, false, true, false);

        ProductProviderUsage combined = first.plus(second);

        assertThat(combined.inputTokens()).isEqualTo(140);
        assertThat(combined.cacheReadInputTokens()).isEqualTo(60);
        assertThat(combined.cacheWriteInputTokens()).isEqualTo(10);
        assertThat(combined.cacheReadInputTokensReported()).isFalse();
        assertThat(combined.cacheWriteInputTokensReported()).isFalse();
        assertThat(combined.reasoningOutputTokensReported()).isFalse();
    }

    @Test
    void aggregatesContentFreeContextProjectionEvidence() {
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        telemetry.recordContextProjection(
                new ProjectionReceipt(Optional.empty(), "run", "turn", "capacity-v1", "APPLIED", "CAPACITY_PRESSURE", 10,
                        10, 3, 2_000, 1_200, 800, "a".repeat(64), "b".repeat(64),
                        List.of("tool-call:one:sha256:" + "c".repeat(64)), false));
        new ProductProviderTelemetryModel(new ImmediateModel(response(), false),
                ProductProviderUsageNormalizer.totalsOnly(), telemetry)
            .generate(request(), context(), ignored -> {})
            .toCompletableFuture()
            .join();

        assertThat(telemetry.snapshot()).satisfies(snapshot -> {
            assertThat(snapshot.contextProjectionDecisions()).isEqualTo(1);
            assertThat(snapshot.contextProjectionApplications()).isEqualTo(1);
            assertThat(snapshot.projectedToolResults()).isEqualTo(3);
            assertThat(snapshot.contextProjectionSavedTokenEstimate()).isEqualTo(800);
        });
        assertThat(telemetry.evidenceData())
            .containsEntry("contextProjectionDecisions", 1)
            .containsEntry("contextProjectionApplications", 1)
            .containsEntry("projectedToolResults", 3)
            .containsEntry("contextProjectionSavedTokenEstimate", "800")
            .containsEntry("latestContextProjectionInputSha256", "a".repeat(64))
            .doesNotContainValue("tool-call:one:sha256:" + "c".repeat(64));
        List<?> calls = (List<?>) telemetry.evidenceData().get("providerCallEvidence");
        Map<?, ?> call = (Map<?, ?>) calls.get(0);
        assertThat(call.get("contextProjectionCount")).isEqualTo(1);
        List<?> projections = (List<?>) call.get("contextProjections");
        Map<?, ?> projection = (Map<?, ?>) projections.get(0);
        assertThat(projection.get("revision")).isEqualTo("capacity-v1");
        assertThat(projection.get("reason")).isEqualTo("CAPACITY_PRESSURE");
        assertThat(projection.get("savedTokenEstimate")).isEqualTo("800");
        assertThat(projection.get("sourceRefCount")).isEqualTo(1);
        assertThat(telemetry.evidenceData().toString()).doesNotContain("tool-call:one:sha256:" + "c".repeat(64));
    }

    @Test
    void observerErrorCannotHideAnAsynchronousSuccessfulResponse() {
        CompletableFuture<ModelResponse> upstream = new CompletableFuture<>();
        AssertionError observerFailure = new AssertionError("observer failed");
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        var model = new ProductProviderTelemetryModel(new DeferredModel(upstream),
                ProductProviderUsageNormalizer.totalsOnly(), telemetry);
        var result = model.generate(request(), context(), ignored -> { throw observerFailure; }).toCompletableFuture();
        ModelResponse response = response();

        upstream.complete(response);

        assertThat(result).isDone();
        assertThat(result.join()).isSameAs(response);
        assertThat(telemetry.snapshot().settledCalls()).isEqualTo(1);
    }

    @Test
    void observerErrorCannotHideAnAsynchronousProviderFailure() {
        CompletableFuture<ModelResponse> upstream = new CompletableFuture<>();
        AssertionError observerFailure = new AssertionError("observer failed");
        ModelExecutionException providerFailure = new ModelExecutionException(
                ModelFailureKind.KNOWN_FAILURE, "PROVIDER_REJECTED", "provider rejected");
        ProductProviderTelemetry telemetry = new ProductProviderTelemetry();
        var model = new ProductProviderTelemetryModel(new DeferredModel(upstream),
                ProductProviderUsageNormalizer.totalsOnly(), telemetry);
        var result = model.generate(request(), context(), ignored -> { throw observerFailure; }).toCompletableFuture();

        upstream.completeExceptionally(providerFailure);

        assertThat(result).isDone();
        assertThatThrownBy(result::join).hasCause(providerFailure);
        assertThat(telemetry.snapshot().unsettledCalls()).isEqualTo(1);
    }

    @Test
    void normalizerErrorCannotHideAnAlreadyKnownProviderResponse() {
        CompletableFuture<ModelResponse> upstream = new CompletableFuture<>();
        AssertionError normalizerFailure = new AssertionError("normalizer failed");
        var model = new ProductProviderTelemetryModel(new DeferredModel(upstream),
                ignored -> { throw normalizerFailure; }, new ProductProviderTelemetry());
        var result = model.generate(request(), context(), ignored -> {}).toCompletableFuture();
        ModelResponse response = response();

        upstream.complete(response);

        assertThat(result).isDone();
        assertThat(result.join()).isSameAs(response);
    }

    @Test
    void observerErrorCannotReplaceASynchronousProviderFailure() {
        ModelExecutionException providerFailure = new ModelExecutionException(
                ModelFailureKind.KNOWN_FAILURE, "PROVIDER_REJECTED", "provider rejected");
        AssertionError observerFailure = new AssertionError("observer failed");
        AgentModel delegate = new AgentModel() {
            public String id() { return "synchronous-rejected"; }
            public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
            public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                throw providerFailure;
            }
        };
        var model = new ProductProviderTelemetryModel(delegate, ProductProviderUsageNormalizer.totalsOnly(),
                new ProductProviderTelemetry());

        assertThatThrownBy(() -> model.generate(request(), context(), ignored -> { throw observerFailure; }))
                .isSameAs(providerFailure);
    }

    private record DeferredModel(CompletableFuture<ModelResponse> response) implements AgentModel {
        public String id() { return "deferred"; }
        public ModelCapabilities capabilities() { return ModelCapabilities.minimal(); }
        public CompletionStage<ModelResponse> generate(ModelRequest request, ModelCallContext context,
                Consumer<ModelStreamEvent> eventSink) {
            return response;
        }
    }

    private static ModelRequest request() {
        return new ModelRequest(List.of(AgentMessage.user(MessageId.of("user"), "fixture")), List.of(), Map.of());
    }

    private static ModelCallContext context() {
        return new ModelCallContext(RunId.of("run"), TurnId.of("turn"), Instant.now().plusSeconds(10), () -> false);
    }

    private static ModelResponse response() {
        return new ModelResponse(AgentMessage.assistant(MessageId.of("assistant"), "private-response-fixture", List.of()),
                Optional.of("provider-response"), ModelResponseStatus.COMPLETE, "stop", ModelUsage.tokens(100, 20),
                Map.of());
    }

    private record ImmediateModel(ModelResponse response, boolean stream) implements AgentModel {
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
            if (stream) {
                eventSink.accept(new ModelStreamEvent.OutputTextDelta("visible"));
            }
            return CompletableFuture.completedFuture(response);
        }
    }
}
