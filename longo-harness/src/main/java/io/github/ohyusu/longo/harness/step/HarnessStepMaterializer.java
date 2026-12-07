package io.github.ohyusu.longo.harness.step;

import io.github.ohyusu.longo.core.interpreter.RunStepAuthority;
import io.github.ohyusu.longo.harness.session.SessionAppendRejectedException;
import java.util.function.Function;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.identity.TurnId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentCancellationException;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.CancellationToken;
import io.github.ohyusu.longo.core.interpreter.RunStepBinding;
import io.github.ohyusu.longo.core.interpreter.RunStepMaterializationException;
import io.github.ohyusu.longo.core.interpreter.RunStepMaterializer;
import io.github.ohyusu.longo.harness.session.SessionId;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

/**
 * First-party bridge from the typed Harness snapshot to the causal engine.
 */
public final class HarnessStepMaterializer implements RunStepMaterializer {
    private final AgentHarness harness;
    private final Optional<SessionId> sessionId;
    private final Optional<StepSourceResolver> sources;
    private final Function<HarnessStepContext,List<ToolTextPreviewGroup>> previewSources;

    /**
     * Creates a bridge bound to one Harness and optional Session.
     *
     * @param harness typed Harness snapshot owner
     * @param sessionId optional Session identity
     */
    public HarnessStepMaterializer(AgentHarness harness, Optional<SessionId> sessionId) {
        this(harness, sessionId, Optional.empty());
    }

    /**
     * Creates a first-party owner-bound source bridge. @hidden
     * No original READ-preview proof reader is configured by this overload.
     *
     * @param harness typed Harness snapshot owner
     * @param sessionId optional original Session identity
     * @param sources optional original Session authority bridge for preparation and snapshot binding
     */
    public HarnessStepMaterializer(AgentHarness harness, Optional<SessionId> sessionId, Optional<StepSourceResolver> sources) {
        this(harness,sessionId,sources,ignored->List.of());
    }

    /**
     * First-party original journal proof reader; never passed to plugin contributions. @hidden
     * The reader is used only when the composition requests Tool text previews.
     *
     * @param harness typed Harness snapshot owner
     * @param sessionId optional original Session identity
     * @param sources optional original Session authority bridge for preparation and snapshot binding
     * @param previewSources owner-supplied reader of the exact original settled READ groups for the current Step
     */
    public HarnessStepMaterializer(AgentHarness harness, Optional<SessionId> sessionId, Optional<StepSourceResolver> sources,
            Function<HarnessStepContext,List<ToolTextPreviewGroup>> previewSources) {
        this.previewSources=Objects.requireNonNull(previewSources,"previewSources");
        this.sources = Objects.requireNonNull(sources, "sources");
        this.harness = Objects.requireNonNull(harness, "harness");
        this.sessionId = Objects.requireNonNull(sessionId, "sessionId");
    }

    @Override
    public CompletionStage<RunStepBinding> materialize(Agent baseAgent, AgentRequest request, RunId runId, TurnId turnId,
            int providerTurnNumber, List<AgentMessage> causalConversation, ModelUsage cumulativeUsage, Instant deadline,
            CancellationToken cancellationToken) {
        HarnessStepContext.Builder context = HarnessStepContext
            .builder(baseAgent.id(), runId, turnId, deadline)
            .providerTurnNumber(providerTurnNumber)
            .conversation(causalConversation)
            .priorUserMessageIds(priorUserMessages(causalConversation, request))
            .cumulativeUsage(cumulativeUsage)
            .requestMetadata(request.metadata())
            .runLimits(request.limits())
            .cancellationToken(cancellationToken);
        sessionId.ifPresent(context::sessionId);
        CompletionStage<HarnessStepSnapshot> materialized;
        PreparedSourceContext prepared;
        try {
            HarnessStepContext original = context.build();
            prepared = sources.map(value -> Objects.requireNonNull(value.prepare(original), "prepared sources"))
                    .orElseGet(() -> new PreparedSourceContext(original, List.of(), StepSourceEvidence.NONE));
            HarnessStepContext providerContext = HarnessSourceProjection.project(original, prepared);
            var groups=harness.usesToolTextPreviews()?List.copyOf(previewSources.apply(prepared.context())):List.<ToolTextPreviewGroup>of();
            materialized = harness.materializeStep(baseAgent, providerContext, prepared.contextItems(), prepared.evidence(),groups);
        } catch (RuntimeException failure) {
            return CompletableFuture.failedFuture(classify(failure, cancellationToken));
        }
        return materialized.handle((lease, failure) -> {
            if (failure != null) {
                throw new CompletionException(classify(unwrap(failure), cancellationToken));
            }
            return bind(baseAgent, lease, prepared, cancellationToken);
        });
    }

    private RunStepBinding bind(Agent baseAgent, HarnessStepSnapshot snapshot, PreparedSourceContext prepared,
            CancellationToken cancellationToken) {
        try {
            LocalSourcePermit permit = sources.map(value -> Objects.requireNonNull(value.bind(prepared, snapshot), "source permit")).orElse(null);
            if (permit != null && !permit.sourceEvidence().equals(snapshot.sourceEvidence()))
                throw new IllegalArgumentException("Source permit must bind the exact snapshot evidence");
            Agent.Builder builder = Agent
                .builder()
                .id(baseAgent.id())
                .version(baseAgent.version())
                .instructions(baseAgent.instructions())
                .model(snapshot.model().model())
                .tools(permit == null ? snapshot.executableTools() : snapshot.executableTools().stream()
                    .map(tool -> SourceGuardedTools.bind(tool, permit)).toList())
                .modelOptions(snapshot.providerRequest().options())
                .metadata(baseAgent.metadata());
            baseAgent.outputSchema().ifPresent(builder::outputSchema);
            Agent stepAgent = builder.build();
            return new RunStepBinding(stepAgent, snapshot.effectiveConversation(), snapshot.providerRequest(),
                    snapshot.digest(), sessionId.map(SessionId::value), permit == null
                        ? RunStepAuthority.UNRESTRICTED : permit);
        } catch (RuntimeException failure) {
            throw classify(failure, cancellationToken);
        }
    }

    private static Set<MessageId> priorUserMessages(List<AgentMessage> conversation, AgentRequest request) {
        // The kernel restores the causal prefix, appends the entire request, then any steering or follow-up inputs.
        Set<MessageId> prior = new HashSet<>();
        MessageId firstInput = request.messages().get(0).id();
        for (AgentMessage message : conversation) {
            if (message.id().equals(firstInput)) {
                return prior;
            }
            if (message.role() == MessageRole.USER) {
                prior.add(message.id());
            }
        }
        return Set.of();
    }

    private static RuntimeException classify(Throwable failure, CancellationToken cancellationToken) {
        if (failure instanceof AgentCancellationException cancelled && cancellationToken.isCancellationRequested()) {
            return cancelled;
        }
        if (failure instanceof SessionAppendRejectedException rejected) {
            return new RunStepMaterializationException(rejected.reasonCode(), rejected.getMessage(), rejected);
        }
        if (failure instanceof RunStepMaterializationException classified) {
            return classified;
        }
        if (failure instanceof StepMaterializationException classified) {
            return new RunStepMaterializationException(classified.code(), classified.getMessage(), classified);
        }
        return new RunStepMaterializationException("harness.step-failed",
                Objects.toString(failure.getMessage(), failure.getClass().getSimpleName()), failure);
    }

    private static Throwable unwrap(Throwable failure) {
        Throwable current = failure;
        while (current instanceof CompletionException && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
