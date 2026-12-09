package io.github.ohyusu.longo.producthost;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.model.ModelCallContext;
import io.github.ohyusu.longo.api.model.ModelCapabilities;
import io.github.ohyusu.longo.api.model.ModelRequest;
import io.github.ohyusu.longo.api.model.ModelResponse;
import io.github.ohyusu.longo.api.model.ModelStreamEvent;
import io.github.ohyusu.longo.appserver.session.CodeProjectTaskMatch;
import io.github.ohyusu.longo.appserver.session.CodeSessionContinuation;
import io.github.ohyusu.longo.appserver.store.WorkspaceChangeRevertService;
import io.github.ohyusu.longo.producthost.provider.ProductModelCapabilityProfile;
import java.time.Instant;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import io.github.ohyusu.longo.producthost.configuration.ProductModelProfile;
import io.github.ohyusu.longo.producthost.configuration.ProductModelCatalog;
import io.github.ohyusu.longo.producthost.configuration.ProductHostConfiguration;
import io.github.ohyusu.longo.producthost.provider.ProductModelFactory;
import io.github.ohyusu.longo.producthost.provider.ProductModelHandle;
import io.github.ohyusu.longo.producthost.provider.ProductModelOptionsContributor;
import io.github.ohyusu.longo.producthost.provider.ProductProviderTelemetry;
import io.github.ohyusu.longo.producthost.provider.ProductProviderTelemetryModel;
import io.github.ohyusu.longo.producthost.governance.ProductToolPolicy;
import io.github.ohyusu.longo.producthost.provider.ProductProviderRetryPolicy;
import io.github.ohyusu.longo.producthost.provider.ProductProviderRetryingModel;
import io.github.ohyusu.longo.producthost.context.ProductConversationCompactionFactory;
import io.github.ohyusu.longo.producthost.context.ProductCompactionModel;
import io.github.ohyusu.longo.producthost.provider.DeepSeekProviderStatusProbe;
import io.github.ohyusu.longo.producthost.context.ToolResultCompactionProjector;
import io.github.ohyusu.longo.producthost.context.ProjectedContextInspectToolProvider;
import io.github.ohyusu.longo.producthost.context.ProviderContinuationIsolationProjector;
import io.github.ohyusu.longo.producthost.context.CumulativeBudgetGuidanceProjector;
import io.github.ohyusu.longo.producthost.context.RunOutcomeGuidanceProjector;
import io.github.ohyusu.longo.producthost.context.ProductPromptResolver;
import io.github.ohyusu.longo.producthost.context.ProductQuestionToolProvider;
import io.github.ohyusu.longo.producthost.context.ProductRecoveryContextContributor;
import io.github.ohyusu.longo.producthost.context.RequestShapeProjector;
import io.github.ohyusu.longo.producthost.context.RecoveryControlProjection;
import io.github.ohyusu.longo.producthost.context.ResponseLanguageProjection;
import io.github.ohyusu.longo.producthost.context.ProductCollaborationModeProjection;
import io.github.ohyusu.longo.producthost.context.ProductSkillRegistry;
import io.github.ohyusu.longo.producthost.context.ToolLoopGuidanceProjector;
import io.github.ohyusu.longo.producthost.context.ToolExchangeCheckpointProjector;
import io.github.ohyusu.longo.producthost.context.ConversationCompactionProjector;
import io.github.ohyusu.longo.producthost.context.RevisionedProjectionStateStore;
import io.github.ohyusu.longo.producthost.evidence.ProductArtifactIngressStore;
import io.github.ohyusu.longo.producthost.evidence.ProductDeliveryRecoveryStore;
import io.github.ohyusu.longo.producthost.evidence.ProductReviewReferenceResolver;
import io.github.ohyusu.longo.producthost.evidence.ProductRunEvidenceStore;
import io.github.ohyusu.longo.producthost.delivery.ProductGitDeliveryService;
import io.github.ohyusu.longo.producthost.delivery.ProductGitDeliveryRouter;
import io.github.ohyusu.longo.producthost.delivery.ProductWorkspaceRevertService;
import io.github.ohyusu.longo.producthost.delivery.ProductWorkspaceRevertRouter;
import io.github.ohyusu.longo.producthost.session.ProductSessionStore;
import io.github.ohyusu.longo.producthost.session.WorkspaceRunLeases;
import io.github.ohyusu.longo.producthost.session.ProductSessionRunBinding;
import io.github.ohyusu.longo.producthost.session.ProductSessionInputInbox;
import io.github.ohyusu.longo.producthost.session.ProductSessionTitleGenerator;
import io.github.ohyusu.longo.producthost.session.ProductToolExchangeCheckpointState;
import io.github.ohyusu.longo.producthost.state.ProductProjectApprovalGrantStore;
import io.github.ohyusu.longo.producthost.state.ProductUiStateStore;
import io.github.ohyusu.longo.producthost.state.ProductTaskBriefStore;
import io.github.ohyusu.longo.producthost.workspace.ProductHostInfoProbe;
import io.github.ohyusu.longo.producthost.workspace.ProductWorkspaceReferenceCatalog;
import io.github.ohyusu.longo.producthost.workspace.ProductWorkspaceReferences;
import io.github.ohyusu.longo.producthost.workspace.ProductManagedWorktreeService;
import io.github.ohyusu.longo.producthost.workspace.ProductExecutionEnvironment;
import io.github.ohyusu.longo.producthost.terminal.ProductInteractiveTerminalService;
import io.github.ohyusu.longo.appserver.store.InteractiveTerminalService;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.model.AgentModel;
import io.github.ohyusu.longo.api.model.ModelUsage;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunner;
import io.github.ohyusu.longo.api.runtime.RunFailure;
import io.github.ohyusu.longo.api.runtime.RunTermination;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.CodeProductCapability;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.appserver.runtime.CodeApprovalReceipt;
import io.github.ohyusu.longo.appserver.session.CodeSessionFork;
import io.github.ohyusu.longo.appserver.session.CodeSessionForkModelProfile;
import io.github.ohyusu.longo.appserver.session.CodeSessionLineage;
import io.github.ohyusu.longo.appserver.session.CodeSessionListPage;
import io.github.ohyusu.longo.appserver.session.CodeSessionListQuery;
import io.github.ohyusu.longo.appserver.session.CodeProjectTaskSearchQuery;
import io.github.ohyusu.longo.appserver.session.CodeProjectTaskSearchResult;
import io.github.ohyusu.longo.appserver.session.CodeSessionSummary;
import io.github.ohyusu.longo.appserver.session.CodeProjectSummary;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptPage;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptItem;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidencePage;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunDiffPage;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidence;
import io.github.ohyusu.longo.appserver.session.CodeTaskOutcome;
import io.github.ohyusu.longo.appserver.runtime.CodeRunEvidenceProjection;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.appserver.task.CodeApprovalPolicy;
import io.github.ohyusu.longo.appserver.task.CodeCollaborationMode;
import io.github.ohyusu.longo.appserver.store.ProjectApprovalGrantStore;
import io.github.ohyusu.longo.appserver.store.ProductStateStore;
import io.github.ohyusu.longo.appserver.store.ProductArtifactStore;
import io.github.ohyusu.longo.appserver.store.TaskBriefStore;
import io.github.ohyusu.longo.appserver.store.GitDeliveryService;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.task.CodePromptResolution;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputBinding;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputOccurrence;
import io.github.ohyusu.longo.code.CodeAgentService;
import io.github.ohyusu.longo.code.CodeVerificationFinalizationGate;
import io.github.ohyusu.longo.code.CodeAgentRun;
import io.github.ohyusu.longo.code.evidence.CodeArtifactPage;
import io.github.ohyusu.longo.code.evidence.CodeDeliveryRecoveryState;
import io.github.ohyusu.longo.code.evidence.CodeRunOutcome;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import io.github.ohyusu.longo.code.workspace.CodeEditingProtocol;
import io.github.ohyusu.longo.code.workspace.CodeWorkspace;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.core.interpreter.RunStepAuthority;
import io.github.ohyusu.longo.harness.AgentHarness;
import io.github.ohyusu.longo.harness.HarnessAgentRunner;
import io.github.ohyusu.longo.harness.session.SessionAgentRunner;
import io.github.ohyusu.longo.harness.session.input.InMemorySessionInputInbox;
import io.github.ohyusu.longo.harness.session.input.SessionInputInbox;
import io.github.ohyusu.longo.harness.session.input.SessionInputMutationResult;
import io.github.ohyusu.longo.harness.session.input.SessionInputStatus;
import io.github.ohyusu.longo.governance.policy.ToolPolicyAdmissionGate;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Local product host discovered by the production App Server launcher.
 * <p>Read-only tools are allowed. Every concrete workspace write or command
 * requires an exact-call decision from the App Protocol approval boundary.
 * Provider credentials remain outside the CodeWorkspace environment.</p>
 */
public class LongoCodeProductHost implements CodeProductHost {
    static final String TASK_BRIEF_REVISION_METADATA = "compileflow.task-brief-revision";
    private static final RunLimits PRODUCT_RUN_LIMITS = RunLimits
        .defaults()
        .toBuilder()
        .maxProviderTurns(32)
        .maxToolCalls(128)
        // per-request window. Recounting the retained prefix must not stop a healthy long task.
        .maxInputTokens(Long.MAX_VALUE)
        .maxDuration(Duration.ofMinutes(30))
        .build();
    private final ProductHostConfiguration configuration;
    private final ProductModelCatalog modelCatalog;
    private final ModelHandleSupplier modelFactory;
    private final CapabilityProfileSupplier capabilityProfileSupplier;
    private final Optional<ModelHandleSupplier> titleModelFactory;
    private volatile ProductSessionStore sessionStore;
    private volatile ProjectApprovalGrantStore projectApprovalGrantStore;
    private volatile ProductDeliveryRecoveryStore deliveryRecoveryStore;
    private volatile ProductRunEvidenceStore runEvidenceStore;
    private volatile ProductUiStateStore productUiStateStore;
    private volatile ProductTaskBriefStore productTaskBriefStore;
    private volatile ProductGitDeliveryRouter gitDeliveryService;
    private volatile ProductWorkspaceRevertRouter workspaceRevertService;
    private volatile ProductSessionInputInbox sessionInputInbox;
    private volatile ProductArtifactIngressStore productArtifactIngressStore;
    private volatile ProductSkillRegistry productSkillRegistry;
    private final ProductWorkspaceReferences workspaceReferences;
    private volatile ProductManagedWorktreeService managedWorktrees;
    private volatile ProductInteractiveTerminalService interactiveTerminals;

    /** Binds the product to a Session authority instead of a per-task model and execution store. */
    public static CodeProductHost forSessionAuthority(
            io.github.ohyusu.longo.producthost.session.ProductSessionAssembly assembly) {
        return new io.github.ohyusu.longo.producthost.session.ProductSessionCodeHost(assembly);
    }

    /**
     * Loads and validates strict provider/workspace configuration from the
     * environment. Provider SDK construction is deferred until each task
     * opens, so protocol initialization and session discovery stay offline
     * and concurrent tasks never share a Provider handle.
     */
    public LongoCodeProductHost() {
        this(ProductHostConfiguration.fromSystemEnvironment());
    }

    protected LongoCodeProductHost(ProductHostConfiguration configuration) {
        this(configuration, ProductModelFactory::create, ProductModelFactory::declaredCapabilityProfile,
                Optional.of(ProductModelFactory::create), ProductModelFactory.availableProviders()::contains);
    }

    LongoCodeProductHost(ProductHostConfiguration configuration, AgentModel model) {
        this(configuration,
                (ModelHandleSupplier) selected -> ProductModelHandle.borrowed(Objects.requireNonNull(model, "model"),
                        ProductModelFactory.builtInCapabilityProfile(selected)));
    }

    LongoCodeProductHost(ProductHostConfiguration configuration, Supplier<? extends AgentModel> modelFactory) {
        this(configuration,
                (ModelHandleSupplier) selected -> ProductModelHandle.borrowed(Objects.requireNonNull(modelFactory.get(),
                                "modelFactory returned null"), ProductModelFactory.builtInCapabilityProfile(selected)));
    }

    LongoCodeProductHost(ProductHostConfiguration configuration,
            Function<ProductHostConfiguration, ? extends AgentModel> modelFactory) {
        this(configuration,
                (ModelHandleSupplier) selected -> ProductModelHandle.borrowed(Objects.requireNonNull(modelFactory.apply(
                                        selected), "modelFactory returned null"),
                        ProductModelFactory.builtInCapabilityProfile(selected)));
    }

    LongoCodeProductHost(ProductHostConfiguration configuration, AgentModel model, Runnable modelClose) {
        this(configuration,
                (ModelHandleSupplier) selected -> ProductModelHandle.owned(Objects.requireNonNull(model, "model"),
                        ProductModelFactory.builtInCapabilityProfile(selected),
                        Objects.requireNonNull(modelClose, "modelClose")));
    }

    LongoCodeProductHost(ProductHostConfiguration configuration, AgentModel model, AgentModel titleModel) {
        this(configuration,
                selected -> ProductModelHandle.borrowed(Objects.requireNonNull(model, "model"),
                        ProductModelFactory.builtInCapabilityProfile(selected)),
                Optional.of(selected -> ProductModelHandle.borrowed(Objects.requireNonNull(titleModel, "titleModel"),
                        ProductModelFactory.builtInCapabilityProfile(selected))));
    }

    private LongoCodeProductHost(ProductHostConfiguration configuration, ModelHandleSupplier modelFactory) {
        this(configuration, modelFactory, ProductModelFactory::builtInCapabilityProfile, Optional.empty());
    }

    private LongoCodeProductHost(ProductHostConfiguration configuration, ModelHandleSupplier modelFactory,
            Optional<ModelHandleSupplier> titleModelFactory) {
        this(configuration, modelFactory, ProductModelFactory::builtInCapabilityProfile, titleModelFactory);
    }

    protected LongoCodeProductHost(ProductHostConfiguration configuration, ModelHandleSupplier modelFactory,
            CapabilityProfileSupplier capabilityProfileSupplier, Optional<ModelHandleSupplier> titleModelFactory) {
        this(configuration, modelFactory, capabilityProfileSupplier, titleModelFactory, ignored -> true);
    }

    private LongoCodeProductHost(ProductHostConfiguration configuration, ModelHandleSupplier modelFactory,
            CapabilityProfileSupplier capabilityProfileSupplier, Optional<ModelHandleSupplier> titleModelFactory,
            Predicate<ProductHostConfiguration.Provider> providerAvailable) {
        this.configuration = Objects.requireNonNull(configuration, "configuration");
        this.workspaceReferences = new ProductWorkspaceReferences(configuration.workspace(), sessionId -> sessionStore()
            .executionEnvironmentIfPresent(sessionId));
        this.modelFactory = Objects.requireNonNull(modelFactory, "modelFactory");
        this.capabilityProfileSupplier = Objects.requireNonNull(capabilityProfileSupplier, "capabilityProfileSupplier");
        this.modelCatalog = ProductModelCatalog.from(configuration, this.capabilityProfileSupplier::get,
                providerAvailable);
        this.titleModelFactory = Objects.requireNonNull(titleModelFactory, "titleModelFactory");
    }

    @Override
    public AppProtocol.ProductHostInfo productHostInfo() {
        return ProductHostInfoProbe.capture(configuration.workspace(), configuration.modelProfile(), modelCatalog);
    }

    @Override
    public AppProtocol.ProviderStatusResult providerStatus() {
        if (!configuration.credentialConfigured()) {
            return new AppProtocol.ProviderStatusResult(configuration.provider().id(), configuration.model(),
                    AppProtocol.ProviderConnectionStatus.UNAUTHENTICATED, Instant.now().toString());
        }
        return DeepSeekProviderStatusProbe.check(configuration);
    }

    @Override
    public RunLimits runLimits() {
        return PRODUCT_RUN_LIMITS;
    }

    @Override
    public void requireRunApprovalPolicy(CodeApprovalPolicy approvalPolicy) {
        try {
            configuration.requireCommandRuntime(approvalPolicy);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @Override
    public void requireRunApprovalPolicy(CodeApprovalPolicy approvalPolicy, CodeCollaborationMode collaborationMode) {
        Objects.requireNonNull(approvalPolicy, "approvalPolicy");
        Objects.requireNonNull(collaborationMode, "collaborationMode");
        if (collaborationMode == CodeCollaborationMode.PLAN && configuration.commandContainer().isEmpty()) {
            return;
        }
        requireRunApprovalPolicy(approvalPolicy);
    }

    @Override
    public CodeTask open(CodeTaskRequest request) {
        return open(request, Optional.empty());
    }

    protected final CodeTask open(CodeTaskRequest request, Optional<ProductTaskExecution> execution) {
        boolean restoring = execution.map(ProductTaskExecution::restoring).orElse(false);
        var approvals = request.approvals();
        var questions = request.questions();
        Optional<SessionId> sessionId = request.sessionId();
        CodeRunIntent intent = request.intent();
        CodeApprovalPolicy approvalPolicy = request.approvalPolicy();
        CodeCollaborationMode collaborationMode = request.collaborationMode();
        if (intent != CodeRunIntent.NORMAL && sessionId.isEmpty()) {
            throw new IllegalStateException("Recovery admission requires an existing Session");
        }
        ProductSessionStore sessions = sessionStore();
        Optional<ProductSessionRunBinding> runBinding = restoring
                ? execution.map(ProductTaskExecution::binding)
                : sessionId.map(value -> sessions.runBindingForOpen(value, intent));
        ProductExecutionEnvironment executionEnvironment = runBinding
            .map(ProductSessionRunBinding::executionEnvironment)
            .orElseGet(() -> ProductExecutionEnvironment.local(configuration.workspace()));
        managedWorktreeService().validate(executionEnvironment);
        Optional<ProductModelProfile> selectedProfile = runBinding.map(ProductSessionRunBinding::modelProfile);
        Optional<ProductDeliveryRecoveryStore> recoveryStore = deliveryRecoveryStoreIfSafe();
        Optional<ProductRunEvidenceStore> evidenceStore = runEvidenceStoreIfSafe();
        Optional<CodeDeliveryRecoveryState> pendingRecovery = execution.isPresent()
                ? execution.orElseThrow().deliveryRecovery()
                : pendingRecovery(sessions, recoveryStore, sessionId, intent);
        boolean completedContinuation = completedDeliveryContinuation(sessions, sessionId, pendingRecovery);
        if (!restoring && intent == CodeRunIntent.NORMAL && pendingRecovery.isPresent() && !completedContinuation) {
            throw new IllegalStateException(
                    "This Session has an unverified partial delivery; use explicit delivery recovery or start a new Session");
        }
        if (intent == CodeRunIntent.DELIVERY_RECOVERY && recoveryStore.isEmpty()) {
            throw new IllegalStateException("Delivery recovery requires owner-private state outside the workspace");
        }
        if (intent == CodeRunIntent.DELIVERY_RECOVERY && pendingRecovery.isEmpty()) {
            throw new IllegalStateException("No exact partial delivery is available to recover");
        }
        ProductHostConfiguration taskConfiguration = selectedProfile
            .map(configuration::forModelProfile)
            .orElse(configuration)
            .forWorkspace(executionEnvironment.workspace());
        if (!taskConfiguration.credentialConfigured()) {
            throw new IllegalStateException(
                    "Provider credential is not configured; add it in Longo Code Settings before running a task");
        }
        requireRunApprovalPolicy(approvalPolicy, collaborationMode);
        WorkspaceRunLeases.RunLease runLease = execution.isPresent()
                ? WorkspaceRunLeases.resumeRunLease(executionEnvironment.workspace(),
                        UUID.fromString(execution.orElseThrow().runId().value()))
                : WorkspaceRunLeases.acquireRunLease(executionEnvironment.workspace());
        ProductModelHandle model = null;
        CodeWorkspace workspace = null;
        AgentRunner runner = null;
        try {
            if (sessionId.isPresent() && !restoring) {
                ProductModelProfile bound = sessions.prepareForRun(sessionId.orElseThrow(), intent);
                if (!bound.equals(selectedProfile.orElseThrow())) {
                    throw new IllegalStateException("Session model profile changed before task admission");
                }
            }
            ProductModelCapabilityProfile modelProfile = Objects.requireNonNull(capabilityProfileSupplier.get(
                            taskConfiguration), "capabilityProfileSupplier returned null");
            CodeWorkspace.Builder workspaceBuilder = CodeWorkspace
                .builder(taskConfiguration.workspace())
                .maximumCommandDuration(taskConfiguration.commandTimeout())
                .verificationGuidance(taskConfiguration.experiments().verificationGuidance())
                .editingProtocol(editingProtocol(modelProfile));
            Optional<Path> artifactDirectory = execution
                .map(ProductTaskExecution::artifactDirectory)
                .or(taskConfiguration::artifactDirectory);
            if (execution.isEmpty() && taskConfiguration.commandContainer().isPresent()) {
                Path prepared = CodeWorkspace.prepareExecutionDirectory(artifactDirectory.orElse(null));
                runLease.retainOciExecution(taskConfiguration.workspace(),
                        taskConfiguration.commandContainer().orElseThrow().runtime(), prepared);
                artifactDirectory = Optional.of(prepared);
            }
            artifactDirectory.ifPresent(workspaceBuilder::artifactDirectory);
            taskConfiguration
                .commandContainer()
                .ifPresent(container -> workspaceBuilder.isolateCommandsInContainer(container.runtime(),
                        container.image(), container.platform(), container.workspacePath(), container.resources()));
            if (collaborationMode == CodeCollaborationMode.PLAN) {
                workspaceBuilder.disableCommands();
            } else if (taskConfiguration.commandContainer().isEmpty() && approvalPolicy != CodeApprovalPolicy.FULL_ACCESS) {
                workspaceBuilder.isolateCommandsLocally();
            }
            if (sessionId.isPresent() && recoveryStore.isPresent()) {
                SessionId exactSession = sessionId.orElseThrow();
                ProductDeliveryRecoveryStore exactStore = recoveryStore.orElseThrow();
                workspaceBuilder.deliveryRecoveryCheckpoint(taskLocal -> {
                    Optional<CodeDeliveryRecoveryState> merged = CodeDeliveryRecoveryState.merge(pendingRecovery, taskLocal);
                    if (merged.isPresent()) {
                        exactStore.write(exactSession, merged.orElseThrow());
                    } else {
                        exactStore.clear(exactSession);
                    }
                });
            }
            if (execution.isPresent()) {
                workspaceBuilder.recoverableExecution(execution.orElseThrow().restoring());
            }
            workspace = workspaceBuilder.build();
            Optional<CodeDeliveryRecoveryState> recovery = intent == CodeRunIntent.DELIVERY_RECOVERY
                    || intent == CodeRunIntent.RECOVERY || completedContinuation || restoring
                    ? pendingRecovery
                    : Optional.empty();
            if (recovery.isPresent()) {
                CodeAgentService.requireDeliveryRecoveryWorkspace(workspace, recovery.orElseThrow());
            }
            model = Objects.requireNonNull(modelFactory.get(taskConfiguration), "modelFactory returned null");
            requireStableCapabilityProfile(modelProfile, model.capabilityProfile());
            ProductProviderTelemetry providerTelemetry =
                    new ProductProviderTelemetry(model.pricingProfile(), model.capabilityProfile());
            Optional<ProductSessionTitleGenerator> titleGenerator = execution.isPresent()
                    ? Optional.empty()
                    : sessionId.flatMap(exactSession -> titleModelFactory.map(factory -> {
                ProductHostConfiguration titleConfiguration =
                        ProductModelCatalog.titleGenerationConfiguration(taskConfiguration);
                return new ProductSessionTitleGenerator(sessions, exactSession, () -> factory.get(titleConfiguration));
            }));
            DeferredTitleGeneration titleGeneration = new DeferredTitleGeneration(titleGenerator);
            var usageNormalizer = model.usageNormalizer();
            UnaryOperator<AgentModel> instrument =
                    raw -> {
                AgentModel retrying = new ProductProviderRetryingModel(raw,
                        ProductProviderRetryPolicy.forProvider(taskConfiguration.provider()), providerTelemetry);
                AgentModel telemetry = new ProductProviderTelemetryModel(retrying, usageNormalizer, providerTelemetry);
                return observeFirstSettledTaskResponse(telemetry, titleGeneration::onSettledTaskResponse);
            };
            var assembledInvocation = model.assemble(instrument);
            AgentModel observedModel = workspace.bindModel(assembledInvocation.model());
            var invocation = new ProductModelHandle.Invocation(observedModel, assembledInvocation.attemptEvidence());
            Clock harnessClock = Clock.systemUTC();
            SessionInputInbox exactInputInbox = sessionId
                .<SessionInputInbox>flatMap(ignored -> sessionInputInboxIfSafe(harnessClock))
                .orElseGet(() -> new InMemorySessionInputInbox(harnessClock));
            if (execution.isEmpty()) {
                sessionId.ifPresent(exactSession -> reconcileStoppedInputs(exactInputInbox, exactSession, sessions));
            }
            AgentHarness.Builder harnessBuilder = AgentHarness
                .builder()
                .clock(harnessClock)
                .runtimeGeneration(taskConfiguration.runtimeGeneration())
                .contextContributor(workspace.executionEnvironmentContextSource())
                .contextContributor(workspace.repositoryInstructionsContextSource())
                .contextProjector(workspace.repositoryInstructionsContextProjector());
            harnessBuilder.modelOptionsContributor(new ProductModelOptionsContributor(taskConfiguration));
            harnessBuilder.contextProjector(new RecoveryControlProjection());
            harnessBuilder.contextProjector(new ProductCollaborationModeProjection(collaborationMode));
            harnessBuilder.contextProjector(new ResponseLanguageProjection());
            if (taskConfiguration.experiments().requestShape() == RequestShapeProjector.Mode.STABLE_TASK_PREFIX) {
                harnessBuilder.contextProjector(
                        new RequestShapeProjector(taskConfiguration.experiments().requestShape()));
            }
            harnessBuilder.contextProjector(new ToolLoopGuidanceProjector(workspace.tools().stream()
                    .map(Tool::spec).toList()));
            harnessBuilder.contextProjector(new RunOutcomeGuidanceProjector());
            ToolExchangeCheckpointProjector exchangeCheckpoint = null;
            if (taskConfiguration.experiments().contextProjection() == ToolResultCompactionProjector.Mode.BUDGET_AWARE) {
                harnessBuilder.contextProjector(new CumulativeBudgetGuidanceProjector());
                if (modelProfile.hasKnownContextWindow()) {
                    RevisionedProjectionStateStore<ProductToolExchangeCheckpointState> checkpointState = sessionId
                        .<RevisionedProjectionStateStore<ProductToolExchangeCheckpointState>>map(exactSession -> RevisionedProjectionStateStore.persistent(() -> sessions.toolExchangeCheckpoint(
                                exactSession), (expectedRevision, next) -> sessions.compareAndSetToolExchangeCheckpoint(exactSession,
                                expectedRevision, next)))
                        .orElseGet(() -> RevisionedProjectionStateStore.inMemory(
                                ProductToolExchangeCheckpointState::revision));
                    exchangeCheckpoint = new ToolExchangeCheckpointProjector(modelProfile.contextWindowTokens(),
                            taskConfiguration.maxOutputTokens(), checkpointState);
                    harnessBuilder.contextProjector(exchangeCheckpoint);
                }
            }
            if (questions.available()) {
                harnessBuilder.toolProvider(new ProductQuestionToolProvider(questions, harnessClock));
            }
            if (intent != CodeRunIntent.NORMAL) {
                String recoveryObjective = sessionId
                    .flatMap(value -> taskBriefStore().map(store -> store.read(value.value()).objective()))
                    .filter(value -> !value.isBlank())
                    .orElseGet(() -> sessionId
                        .flatMap(value -> sessions.recoverySourceIfPresent(value))
                        .flatMap(value -> taskBriefStore().map(store -> store.read(value.value()).objective()))
                        .orElse(""));
                harnessBuilder.contextContributor(ProductRecoveryContextContributor.capture(intent,
                        harnessClock.instant(), recoveryObjective));
            }
            productArtifactIngressIfSafe().ifPresent(harnessBuilder::contextContributor);
            productSkillRegistryIfSafe()
                .filter(ProductSkillRegistry::hasSkills)
                .ifPresent(skills -> {
                    harnessBuilder.contextContributor(skills);
                    harnessBuilder.toolProvider(skills);
                });
            if (taskConfiguration.provider() == ProductHostConfiguration.Provider.DEEPSEEK) {
                harnessBuilder.contextProjector(
                        new ProviderContinuationIsolationProjector(taskConfiguration.model(),
                                ProductModelFactory.deepSeekContinuationRoute(taskConfiguration)));
            }
            // Public Product runners have no owner-specific StepSourceResolver.
            // Give only the fixed automatic-summary model this explicit authority.
            ProductCompactionModel compactionModel = new ProductCompactionModel(observedModel, RunStepAuthority.UNRESTRICTED);
            Optional<ConversationCompactionProjector> conversationCompaction = execution.isPresent()
                    ? Optional.empty()
                    : ProductConversationCompactionFactory.create(modelProfile, taskConfiguration.maxOutputTokens(),
                            compactionModel, sessions, sessionId, providerTelemetry);
            if (conversationCompaction.isPresent()) {
                ToolResultCompactionProjector compaction = new ToolResultCompactionProjector(modelProfile.contextWindowTokens(),
                        taskConfiguration.maxOutputTokens(), taskConfiguration.experiments().contextProjection(),
                        providerTelemetry::recordContextProjection, providerTelemetry::estimateTaskInputTokens);
                harnessBuilder.toolProvider(
                        new ProjectedContextInspectToolProvider(compaction, exchangeCheckpoint,
                                conversationCompaction.orElseThrow()));
                harnessBuilder.contextProjector(compaction);
                harnessBuilder.contextProjector(conversationCompaction.orElseThrow());
            }
            AgentHarness exactHarness = harnessBuilder.build();
            AgentRunnerOptions.Builder runnerOptions = AgentRunnerOptions
                .builder()
                .clock(harnessClock)
                .maxConcurrentRuns(1)
                .maxToolConcurrency(taskConfiguration.experiments().readBatch().maxToolConcurrency())
                .parallelReadOnlyTools(taskConfiguration.experiments().readBatch().parallelReadOnlyTools())
                .toolAdmissionGate(
                        new ToolPolicyAdmissionGate(new ProductToolPolicy(approvalPolicy, collaborationMode,
                                        workspace.commandRunner().fingerprint()), approvals,
                                ProductToolPolicy.productCapabilities(collaborationMode), harnessClock));
            if (conversationCompaction.isPresent()) {
                runnerOptions.modelCallsBinding(compactionModel::bind);
            }
            boolean workspaceChangesAllowed = collaborationMode != CodeCollaborationMode.PLAN;
            runnerOptions.finalizationGate(new CodeVerificationFinalizationGate(workspace, recovery, workspaceChangesAllowed));
            AgentRunnerOptions exactRunnerOptions = runnerOptions.build();
            runner = createTaskRunner(
                    new ProductTaskRuntime(request, taskConfiguration, sessions, runLease, workspace, exactHarness,
                            exactRunnerOptions, exactInputInbox, execution, Optional.of(invocation)));
            CodeAgentService service = recovery.isPresent()
                    ? CodeAgentService.forDeliveryRecovery(runner, observedModel, workspace, recovery.orElseThrow(),
                            taskConfiguration.experiments().verificationGuidance())
                    : new CodeAgentService(runner, observedModel, workspace,
                            taskConfiguration.experiments().verificationGuidance(), workspaceChangesAllowed);
            Map<String, Object> runPresentationDetails = Map.of("provider", taskConfiguration.provider().id(), "model",
                    taskConfiguration.model(), "reasoningEffort", taskConfiguration.modelProfile().reasoningEffort(),
                    "maxOutputTokens", taskConfiguration.maxOutputTokens(), "approvalPolicy", approvalPolicy.name(),
                    "collaborationMode", collaborationMode.name(), "executionEnvironment",
                    executionEnvironment.kind().name());
            return new ProductCodeTask(service, runner, workspace, model, runLease, sessions, sessionId, intent,
                    recoveryStore, evidenceStore, providerTelemetry, runPresentationDetails, titleGeneration,
                    conversationCompaction);
        } catch (IOException failure) {
            UncheckedIOException wrapped = new UncheckedIOException(failure);
            closeFailedOpen(wrapped, runner, workspace, model, runLease);
            throw wrapped;
        } catch (RuntimeException | Error failure) {
            closeFailedOpen(failure, runner, workspace, model, runLease);
            throw failure;
        }
    }

    protected final Optional<CodeDeliveryRecoveryState> retainedDeliveryRecovery(CodeTaskRequest request) {
        return pendingRecovery(sessionStore(), deliveryRecoveryStoreIfSafe(), request.sessionId(), request.intent());
    }

    protected AgentRunner createTaskRunner(ProductTaskRuntime runtime) {
        return runtime
            .request()
            .sessionId()
            .<AgentRunner>map(value -> new SessionAgentRunner(value, runtime.sessions(), runtime.harness(),
                    runtime.options(), runtime.inputInbox()))
            .orElseGet(() -> new HarnessAgentRunner(runtime.harness(), runtime.options()));
    }

    @Override
    public Set<CodeProductCapability> capabilities() {
        EnumSet<CodeProductCapability> capabilities = EnumSet.of(CodeProductCapability.PLAN_RUNS,
                CodeProductCapability.PROJECT_CATALOG, CodeProductCapability.PROJECT_WORKSPACE_TASK_SEARCH,
                CodeProductCapability.SESSION_RENAME,
                CodeProductCapability.SESSION_ARCHIVE, CodeProductCapability.SESSION_DELETE,
                CodeProductCapability.SESSION_LINEAGE, CodeProductCapability.SESSION_FORK,
                CodeProductCapability.SESSION_MODEL_PROFILE_FORK, CodeProductCapability.SESSION_HISTORICAL_FORK,
                CodeProductCapability.SESSION_RECOVERY, CodeProductCapability.SESSION_TRANSCRIPT,
                CodeProductCapability.WORKSPACE_REFERENCES, CodeProductCapability.WORKSPACE_FILE_PREVIEW,
                CodeProductCapability.QUESTION_INTERACTIONS);
        if (deliveryRecoveryStoreIfSafe().isPresent()) {
            capabilities.add(CodeProductCapability.DELIVERY_RECOVERY);
        }
        if (runEvidenceStoreIfSafe().isPresent()) {
            capabilities.add(CodeProductCapability.SESSION_RUN_EVIDENCE);
        }
        if (productSkillRegistryIfSafe().isPresent()) {
            capabilities.add(CodeProductCapability.AGENT_SKILLS);
        }
        if (configuration.commandContainer().isEmpty() && ProductGitDeliveryService.supported(configuration.workspace())) {
            capabilities.add(CodeProductCapability.MANAGED_WORKTREES);
            capabilities.add(CodeProductCapability.PARALLEL_RUNS);
        }
        if (configuration.provider() == ProductHostConfiguration.Provider.DEEPSEEK
                || configuration.provider() == ProductHostConfiguration.Provider.OPENAI
                || configuration.provider() == ProductHostConfiguration.Provider.OPENAI_COMPATIBLE
                || configuration.provider() == ProductHostConfiguration.Provider.ZHIPU) {
            capabilities.add(CodeProductCapability.PROVIDER_STATUS);
        }
        return Set.copyOf(capabilities);
    }

    public List<CodeSessionSummary> sessions(int limit) {
        return sessions(limit, false);
    }

    public List<CodeSessionSummary> sessions(int limit, boolean archived) {
        return sessions(new CodeSessionListQuery(limit, archived, "")).sessions();
    }

    @Override
    public CodeSessionListPage sessions(CodeSessionListQuery query) {
        retryPendingTaskCleanup();
        CodeSessionListPage page = sessionStore().sessionPage(query);
        List<CodeSessionSummary> projected = projectSessions(page.sessions());
        return new CodeSessionListPage(projected, page.nextCursor(), page.totalSessions());
    }

    private List<CodeSessionSummary> projectSessions(List<CodeSessionSummary> sessions) {
        Optional<ProductRunEvidenceStore> store = runEvidenceStoreIfSafe();
        if (sessions.isEmpty() || store.isEmpty()) {
            return sessions;
        }
        reconcileInterruptedEvidence(sessionStore(),
                sessions
                    .stream()
                    .filter(summary -> summary.continuation() == CodeSessionContinuation.RECOVERY_REQUIRED)
                    .map(CodeSessionSummary::sessionId)
                    .toList());
        Map<SessionId, Long> versions = sessions
            .stream()
            .collect(Collectors.toUnmodifiableMap(CodeSessionSummary::sessionId,
                    CodeSessionSummary::messageCount));
        Map<SessionId, CodeSessionRunEvidence> latest = store.orElseThrow().latestBySession(versions);
        Set<ProductGitDeliveryService.DeliveryRun> deliveryCandidates = latest
            .values()
            .stream()
            .map(evidence -> new ProductGitDeliveryService.DeliveryRun(evidence.sessionId(), evidence.runId()))
            .collect(Collectors.toUnmodifiableSet());
        Set<ProductGitDeliveryService.DeliveryRun> delivered =
                gitDeliveryServiceIfSafe()
            .map(service -> service.committedRuns(deliveryCandidates))
            .orElse(Set.of());
        Set<ProductWorkspaceRevertService.RevertedRun> revertCandidates = latest
            .values()
            .stream()
            .map(evidence -> new ProductWorkspaceRevertService.RevertedRun(evidence.sessionId(), evidence.runId()))
            .collect(Collectors.toUnmodifiableSet());
        Set<ProductWorkspaceRevertService.RevertedRun> reverted = workspaceChangeRevertService()
            .map(service -> ((ProductWorkspaceRevertRouter) service).revertedRuns(revertCandidates))
            .orElse(Set.of());
        return sessions
            .stream()
            .map(summary -> latest.containsKey(summary.sessionId())
                    ? ProductTaskOutcomeProjection.withTaskOutcome(summary, latest.get(summary.sessionId()), delivered,
                            reverted)
                    : summary)
            .toList();
    }

    @Override
    public CodeProjectTaskSearchResult searchProjectTasks(CodeProjectTaskSearchQuery query) {
        CodeProjectTaskSearchResult result = sessionStore().searchProjectTasks(query);
        List<CodeSessionSummary> projected = projectSessions(result
            .matches()
            .stream()
            .map(CodeProjectTaskMatch::session)
            .toList());
        List<CodeProjectTaskMatch> matches = new ArrayList<>();
        for (int index = 0; index < result.matches().size(); index++) {
            CodeProjectTaskMatch match = result.matches().get(index);
            matches.add(
                    new CodeProjectTaskMatch(match.workspacePath(),
                            match.projectName(), projected.get(index)));
        }
        return new CodeProjectTaskSearchResult(matches, result.totalMatches(), result.truncated());
    }

    @Override
    public List<CodeProjectSummary> projects(int projectLimit, int sessionLimit) {
        return sessionStore().projects(projectLimit, sessionLimit);
    }

    @Override
    public Optional<CodeSessionSummary> renameSession(SessionId sessionId, String title) {
        return sessionStore().rename(sessionId, title);
    }

    @Override
    public boolean archiveSession(SessionId sessionId, boolean archived) {
        return sessionStore().archive(sessionId, archived);
    }

    @Override
    public SessionDeletionOutcome deleteSession(SessionId sessionId) {
        ProductSessionStore sessions = sessionStore();
        Optional<ProductExecutionEnvironment> binding = sessions.deletionEnvironment(sessionId);
        if (binding.isPresent()) {
            try (WorkspaceRunLeases.RunLease lease =
                    WorkspaceRunLeases.acquireDeletionLease(binding.orElseThrow().workspace())) {
                ProductSessionStore.TaskDeletion deletion = sessions.deleteTask(sessionId, lease);
                if (!deletion.sessionIds().isEmpty()) {
                    return new SessionDeletionOutcome(true, !cleanupTaskDeletion(deletion, lease));
                }
            }
        }
        retryPendingTaskCleanup();
        return new SessionDeletionOutcome(false, false);
    }

    private void retryPendingTaskCleanup() {
        try {
            ProductSessionStore.TaskDeletion pending = sessionStore().pendingTaskDeletions();
            Map<Path, Map<SessionId, ProductExecutionEnvironment>> groups =
                    new java.util.TreeMap<>(java.util.Comparator.comparing(Path::toString));
            pending.generations().forEach((session, environment) -> groups
                .computeIfAbsent(environment.workspace(), ignored -> new LinkedHashMap<>()).put(session, environment));
            for (Map.Entry<Path, Map<SessionId, ProductExecutionEnvironment>> group : groups.entrySet()) {
                try (WorkspaceRunLeases.RunLease lease = WorkspaceRunLeases.acquireDeletionLease(group.getKey())) {
                    List<ProductExecutionEnvironment> released = pending.releasedExecutionEnvironments().stream()
                        .filter(group.getValue().values()::contains).toList();
                    cleanupTaskDeletion(new ProductSessionStore.TaskDeletion(group.getValue(), released), lease);
                } catch (RuntimeException ignored) {
                    // Busy or uncertain workspaces retain their original tombstones for a later retry.
                }
            }
        } catch (RuntimeException ignored) {
            // The task is already absent from the catalog. Its durable
            // tombstone keeps cleanup retryable on the next list/delete call.
        }
    }

    private boolean cleanupTaskDeletion(ProductSessionStore.TaskDeletion deletion, WorkspaceRunLeases.RunLease lease) {
        if (!cleanup(() -> sessionStore().requireTaskDeletionLease(deletion, lease))) {
            return false;
        }
        boolean completed = true;
        for (SessionId deletedSession : deletion.sessionIds()) {
            completed &= cleanup(() -> productStateStore()
                .map(ProductUiStateStore.class::cast)
                .ifPresent(store -> store.deleteDraft(deletedSession.value())));
            completed &= cleanup(() -> taskBriefStore()
                .map(ProductTaskBriefStore.class::cast)
                .ifPresent(store -> store.delete(deletedSession.value())));
            completed &= cleanup(() -> sessionInputInboxIfSafe(Clock.systemUTC())
                .ifPresent(store -> store.delete(deletedSession)));
            completed &= cleanup(() -> runEvidenceStoreIfSafe().ifPresent(store -> store.deleteSession(deletedSession)));
            completed &= cleanup(() -> deliveryRecoveryStoreIfSafe().ifPresent(store -> store.clear(deletedSession)));
            completed &= cleanup(() -> productArtifactIngressIfSafe()
                .ifPresent(store -> store.deleteSessionAuthorization(deletedSession.value())));
        }
        for (ProductExecutionEnvironment environment : deletion.releasedExecutionEnvironments()) {
            completed &= cleanup(() -> managedWorktreeService().remove(environment));
        }
        if (completed) {
            completed = cleanup(() -> sessionStore().completeTaskDeletion(deletion));
        }
        return completed;
    }

    private static boolean cleanup(Runnable operation) {
        try {
            operation.run();
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    @Override
    public Optional<CodeSessionLineage> sessionLineage(SessionId sessionId, int limit) {
        return sessionStore().lineage(sessionId, limit)
            .map(family -> ProductTaskOutcomeProjection.lineage(family, this::projectSessions));
    }

    @Override
    public Optional<ProjectApprovalGrantStore> projectApprovalGrantStore() {
        if (ProductProjectApprovalGrantStore.isWorkspaceControlled(configuration.sessionDirectory(),
                configuration.workspace())) {
            // A repository-controlled state root must never become an
            // authorization source. Session operation remains available, but
            // the Runtime deliberately withholds PROJECT grant offers.
            return Optional.empty();
        }
        ProjectApprovalGrantStore current = projectApprovalGrantStore;
        if (current != null) {
            return Optional.of(current);
        }
        synchronized (this) {
            current = projectApprovalGrantStore;
            if (current == null) {
                current = new ProductProjectApprovalGrantStore(configuration.sessionDirectory(),
                        configuration.workspace());
                projectApprovalGrantStore = current;
            }
            return Optional.of(current);
        }
    }

    @Override
    public Optional<SessionInputInbox> sessionInputInbox() {
        return sessionInputInboxIfSafe(Clock.systemUTC()).map(value -> value);
    }

    @Override
    public void prepareSessionInputPrompt(SessionId sessionId, RunId targetRunId, MessageId inputId,
            AppProtocol.ProductPromptSubmission prompt) {
        Objects.requireNonNull(targetRunId, "targetRunId");
        sessionInputInboxIfSafe(Clock.systemUTC())
            .orElseThrow(() -> new UnsupportedOperationException(
                    "Restart-safe retained inputs require owner-private Product state"))
            .preparePrompt(sessionId, inputId, prompt);
    }

    @Override
    public void abandonPreparedSessionInputPrompt(SessionId sessionId, MessageId inputId) {
        sessionInputInboxIfSafe(Clock.systemUTC()).ifPresent(inbox -> inbox.abandonPreparedPrompt(sessionId, inputId));
    }

    @Override
    public Optional<CodeSessionInputBinding> sessionInputBinding(SessionId sessionId, MessageId inputId) {
        return sessionInputInboxIfSafe(Clock.systemUTC()).flatMap(inbox -> inbox.binding(sessionId, inputId));
    }

    @Override
    public SessionInputMutationResult replaceSessionInput(SessionId sessionId, MessageId inputId, long expectedRevision,
            AppProtocol.ProductPromptSubmission prompt) {
        CodePromptResolution resolved = resolvePrompt(prompt, sessionId.value());
        AgentMessage replacement = resolved.controlMessage(inputId, prompt);
        return sessionInputInboxIfSafe(Clock.systemUTC())
            .orElseThrow(() -> new UnsupportedOperationException(
                    "Restart-safe retained inputs require owner-private Product state"))
            .replacePrompt(sessionId, inputId, expectedRevision, prompt, replacement);
    }

    @Override
    public AppProtocol.WorkspaceReferenceSearchResult searchWorkspaceReferences(
            AppProtocol.WorkspaceReferenceSearchParams params) {
        return workspaceReferences(params.sessionId()).search(params);
    }

    @Override
    public AppProtocol.WorkspaceReferenceSearchResult searchWorkspaceReferences(
            AppProtocol.WorkspaceReferenceSearchSessionParams params) {
        return workspaceReferences(params.sessionId()).search(params);
    }

    @Override
    public AppProtocol.WorkspaceReferenceSearchSessionStopResult stopWorkspaceReferenceSearch(
            AppProtocol.WorkspaceReferenceSearchSessionStopParams params) {
        return workspaceReferences(params.sessionId()).stop(params);
    }

    @Override
    public AppProtocol.WorkspaceFilePreviewResult previewWorkspaceFile(AppProtocol.WorkspaceFilePreviewParams params) {
        return workspaceReferences(params.sessionId()).preview(params);
    }

    @Override
    public AppProtocol.WorkspaceFilePreviewResult openWorkspaceFile(AppProtocol.WorkspaceFileOpenParams params) {
        return workspaceReferences.open(params);
    }

    @Override
    public AppProtocol.SkillCatalogSearchResult searchAgentSkills(AppProtocol.SkillCatalogSearchParams params) {
        return productSkillRegistryIfSafe()
            .orElseThrow(() -> new UnsupportedOperationException("Agent Skills require owner-private Product state"))
            .search(params);
    }

    @Override
    public CodePromptResolution resolvePrompt(AppProtocol.ProductPromptSubmission submission) {
        return resolvePrompt(submission, "");
    }

    @Override
    public CodePromptResolution resolvePrompt(AppProtocol.ProductPromptSubmission submission, String targetSessionId,
            CodeRunIntent intent) {
        Objects.requireNonNull(intent, "intent");
        Optional<ProductRunEvidenceStore> evidence = runEvidenceStoreIfSafe();
        ProductPromptResolver current = new ProductPromptResolver(workspaceReferences(targetSessionId),
                productArtifactIngressIfSafe(), productSkillRegistryIfSafe(),
                evidence.map(ProductReviewReferenceResolver::new));
        CodePromptResolution resolved = current.resolve(submission, targetSessionId);
        if (targetSessionId.isEmpty()) {
            return resolved;
        }
        SessionId target = SessionId.of(targetSessionId);
        Optional<SessionId> recoverySource = sessionStore().recoverySourceIfPresent(target);
        recoverySource.ifPresent(source -> taskBriefStore()
            .filter(ProductTaskBriefStore.class::isInstance)
            .map(ProductTaskBriefStore.class::cast)
            .ifPresent(store -> store.inherit(target.value(), source.value())));
        return taskBriefStore()
            .map(store -> withTaskBrief(resolved, store.read(targetSessionId), intent != CodeRunIntent.NORMAL))
            .orElse(resolved);
    }

    private ProductWorkspaceReferenceCatalog workspaceReferences(String sessionId) {
        return workspaceReferences.forDraft(sessionId);
    }

    @Override
    public Optional<ProductStateStore> productStateStore() {
        if (ProductUiStateStore.isWorkspaceControlled(configuration.productStateFile(), configuration.workspace())) {
            return Optional.empty();
        }
        ProductUiStateStore current = productUiStateStore;
        if (current != null) {
            return Optional.of(current);
        }
        synchronized (this) {
            current = productUiStateStore;
            if (current == null) {
                current = new ProductUiStateStore(configuration.productStateFile(), configuration.workspace());
                productUiStateStore = current;
            }
            return Optional.of(current);
        }
    }

    @Override
    public Optional<TaskBriefStore> taskBriefStore() {
        if (ProductUiStateStore.isWorkspaceControlled(configuration.productStateFile(), configuration.workspace())) {
            return Optional.empty();
        }
        ProductTaskBriefStore current = productTaskBriefStore;
        if (current != null) {
            return Optional.of(current);
        }
        synchronized (this) {
            current = productTaskBriefStore;
            if (current == null) {
                current = new ProductTaskBriefStore(configuration.productStateFile(), configuration.workspace());
                productTaskBriefStore = current;
            }
            return Optional.of(current);
        }
    }

    @Override
    public Optional<GitDeliveryService> gitDeliveryService() {
        return gitDeliveryServiceIfSafe().map(value -> (GitDeliveryService) value);
    }

    @Override
    public Optional<WorkspaceChangeRevertService> workspaceChangeRevertService() {
        Optional<ProductRunEvidenceStore> evidence = runEvidenceStoreIfSafe();
        Optional<ProductDeliveryRecoveryStore> recovery = deliveryRecoveryStoreIfSafe();
        if (evidence.isEmpty() || recovery.isEmpty()) {
            return Optional.empty();
        }
        ProductWorkspaceRevertRouter current = workspaceRevertService;
        if (current != null) {
            return Optional.of(current);
        }
        synchronized (this) {
            current = workspaceRevertService;
            if (current == null) {
                current = new ProductWorkspaceRevertRouter(this::executionEnvironment, configuration.sessionDirectory(),
                        evidence.orElseThrow(), recovery.orElseThrow(), sessionStore());
                workspaceRevertService = current;
            }
            return Optional.of(current);
        }
    }

    /** Assembly for the original target verification; it accepts only a retained trusted specification. */
    protected final io.github.ohyusu.longo.producthost.delivery.ProductTargetVerifier.TargetWorkspaceFactory targetWorkspaceFactory() {
        return new ProductTargetWorkspaceFactory(configuration);
    }

    private Optional<ProductGitDeliveryRouter> gitDeliveryServiceIfSafe() {
        Optional<ProductRunEvidenceStore> evidence = runEvidenceStoreIfSafe();
        if (evidence.isEmpty() || !ProductGitDeliveryService.supported(configuration.workspace())) {
            return Optional.empty();
        }
        ProductGitDeliveryRouter current = gitDeliveryService;
        if (current != null) {
            return Optional.of(current);
        }
        synchronized (this) {
            current = gitDeliveryService;
            if (current == null) {
                current = new ProductGitDeliveryRouter(this::executionEnvironment, evidence.orElseThrow(),
                        taskBriefStore(), deliveryRecoveryStoreIfSafe(), sessionStore(),
                        configuration.workspace());
                gitDeliveryService = current;
            }
            return Optional.of(current);
        }
    }

    private static CodePromptResolution withTaskBrief(CodePromptResolution prompt, AppProtocol.TaskBriefReadResult brief,
            boolean recovery) {
        boolean automaticSeed =
                brief.revision() == 1 && brief.successCriteria().isEmpty() && brief.constraints().isEmpty();
        if (brief.revision() == 0 || automaticSeed && !recovery) {
            return prompt;
        }
        StringBuilder context = new StringBuilder("\n\n<compileflow_task_brief revision=\"")
            .append(brief.revision())
            .append("\">\nObjective:\n")
            .append(brief.objective());
        if (!brief.successCriteria().isEmpty()) {
            context.append("\nSuccess criteria:");
            brief
                .successCriteria()
                .forEach(item -> context.append("\n- ").append(item.text()));
        }
        if (!brief.constraints().isEmpty()) {
            context.append("\nConstraints:");
            brief
                .constraints()
                .forEach(item -> context.append("\n- ").append(item.text()));
        }
        context.append("\n</compileflow_task_brief>");
        Map<String, String> metadata = new LinkedHashMap<>(prompt.messageMetadata());
        if (metadata.putIfAbsent(TASK_BRIEF_REVISION_METADATA, Long.toString(brief.revision())) != null) {
            throw new IllegalStateException("Prompt metadata already contains the reserved Task Brief revision");
        }
        return new CodePromptResolution(prompt.text() + context, metadata);
    }

    @Override
    public Optional<ProductArtifactStore> productArtifactStore() {
        return productArtifactIngressIfSafe().map(value -> (ProductArtifactStore) value);
    }

    private Optional<ProductArtifactIngressStore> productArtifactIngressIfSafe() {
        if (ProductUiStateStore.isWorkspaceControlled(configuration.productStateFile(), configuration.workspace())) {
            return Optional.empty();
        }
        ProductArtifactIngressStore current = productArtifactIngressStore;
        if (current != null) {
            return Optional.of(current);
        }
        synchronized (this) {
            current = productArtifactIngressStore;
            if (current == null) {
                current = new ProductArtifactIngressStore(configuration.productStateFile(), configuration.workspace(), Clock.systemUTC(), (
                                                                                                                                                  session,
                                                                                                                                                  identity
                                                                                                                                          ) -> sessionStore()
                    .matchesArtifactBranch(session, identity));
                productArtifactIngressStore = current;
            }
            return Optional.of(current);
        }
    }

    private Optional<ProductSkillRegistry> productSkillRegistryIfSafe() {
        if (ProductUiStateStore.isWorkspaceControlled(configuration.productStateFile(), configuration.workspace())) {
            return Optional.empty();
        }
        ProductSkillRegistry current = productSkillRegistry;
        if (current != null) {
            return Optional.of(current);
        }
        synchronized (this) {
            current = productSkillRegistry;
            if (current == null) {
                current = new ProductSkillRegistry(configuration.productStateFile(), configuration.workspace());
                productSkillRegistry = current;
            }
            return Optional.of(current);
        }
    }

    @Override
    public void prepareSession(SessionId sessionId) {
        ProductSessionStore sessions = sessionStore();
        configuration.forModelProfile(sessions.prepareForRun(sessionId, CodeRunIntent.NORMAL));
        managedWorktreeService().validate(sessions.executionEnvironment(sessionId));
    }

    @Override
    public void prepareSession(SessionId sessionId, CodeRunIntent intent) {
        ProductSessionStore sessions = sessionStore();
        ProductModelProfile profile = sessions.prepareForRun(sessionId, intent);
        managedWorktreeService().validate(sessions.executionEnvironment(sessionId));
        if (intent != CodeRunIntent.NORMAL) {
            // Recovery branches have their own Session transcript, while the
            // task contract is owner-private product state. Inherit it before
            // AppServerRuntime resolves the recovery prompt; otherwise the
            // recovery instruction would become the branch's new objective.
            sessions
                .recoverySource(sessionId)
                .ifPresent(source -> taskBriefStore()
                    .filter(ProductTaskBriefStore.class::isInstance)
                    .map(ProductTaskBriefStore.class::cast)
                    .ifPresent(store -> store.inherit(sessionId.value(), source.value())));
        }
        Optional<ProductDeliveryRecoveryStore> store = deliveryRecoveryStoreIfSafe();
        Optional<CodeDeliveryRecoveryState> pending = pendingRecovery(sessions, store, Optional.of(sessionId), intent);
        if (intent == CodeRunIntent.DELIVERY_RECOVERY && store.isEmpty()) {
            throw new IllegalStateException("Delivery recovery requires owner-private state outside the workspace");
        }
        if (intent == CodeRunIntent.DELIVERY_RECOVERY && pending.isEmpty()) {
            throw new IllegalStateException("No exact partial delivery is available to recover");
        }
        if (intent == CodeRunIntent.NORMAL && pending.isPresent()
                && !completedDeliveryContinuation(sessions, Optional.of(sessionId), pending)) {
            throw new IllegalStateException(
                    "This Session has an unverified partial delivery; use explicit delivery recovery or start a new Session");
        }
        configuration.forModelProfile(profile);
    }

    @Override
    public void prepareSession(SessionId sessionId, CodeRunIntent intent, String modelProfileId) {
        Objects.requireNonNull(modelProfileId, "modelProfileId");
        if (modelProfileId.isEmpty()) {
            prepareSession(sessionId, intent);
            return;
        }
        if (intent != CodeRunIntent.NORMAL) {
            throw new IllegalArgumentException("Recovery cannot change the Session model profile");
        }
        ProductModelProfile selected = modelCatalog.resolve(modelProfileId);
        ProductSessionStore sessions = sessionStore();
        ProductModelProfile bound = sessions.prepare(sessionId, selected);
        managedWorktreeService().validate(sessions.executionEnvironment(sessionId));
        if (!bound.equals(selected)) {
            throw new IllegalStateException("Session model profile changed before task admission");
        }
        Optional<ProductDeliveryRecoveryStore> store = deliveryRecoveryStoreIfSafe();
        Optional<CodeDeliveryRecoveryState> pending = pendingRecovery(sessions, store, Optional.of(sessionId), intent);
        if (pending.isPresent() && !completedDeliveryContinuation(sessions, Optional.of(sessionId), pending)) {
            throw new IllegalStateException(
                    "This Session has an unverified partial delivery; use explicit delivery recovery or start a new Session");
        }
        configuration.forModelProfile(bound);
    }

    @Override
    public CodeSessionFork forkSession(SessionId sourceSessionId, SessionId targetSessionId) {
        return sessionStore().fork(sourceSessionId, targetSessionId);
    }

    @Override
    public CodeSessionFork forkSession(SessionId sourceSessionId, SessionId targetSessionId,
            CodeSessionForkModelProfile profile) {
        return sessionStore().fork(sourceSessionId, targetSessionId, profile);
    }

    @Override
    public CodeSessionFork forkSession(SessionId sourceSessionId, SessionId targetSessionId, long sourceVersion,
            CodeSessionForkModelProfile profile) {
        return sessionStore().fork(sourceSessionId, targetSessionId, sourceVersion, profile);
    }

    @Override
    public CodeSessionFork recoverSession(SessionId sourceSessionId, SessionId targetSessionId,
            CodeSessionForkModelProfile profile) {
        CodeSessionFork fork = sessionStore().recover(sourceSessionId, targetSessionId, profile);
        deliveryRecoveryStoreIfSafe().ifPresent(store -> store.transfer(sourceSessionId, targetSessionId));
        return fork;
    }

    @Override
    public Optional<CodeSessionTranscriptPage> sessionTranscript(SessionId sessionId, long snapshotVersion,
            long beforeSequence, int maxItems) {
        return sessionStore().transcript(sessionId, snapshotVersion, beforeSequence, maxItems);
    }

    @Override
    public Optional<CodeSessionInputOccurrence> committedSessionInput(SessionId sessionId, MessageId messageId) {
        return sessionStore().committedInput(sessionId, messageId);
    }

    @Override
    public Optional<CodeSessionRunEvidencePage> sessionRunEvidence(SessionId sessionId, long snapshotVersion,
            long beforeVersion, int maxItems) {
        ProductSessionStore sessions = sessionStore();
        Optional<CodeSessionTranscriptPage> snapshot =
                sessions.transcript(sessionId, snapshotVersion, snapshotVersion == -1 ? 0 : snapshotVersion + 1, 1);
        if (snapshot.isEmpty()) {
            return Optional.empty();
        }
        long resolvedVersion = snapshot.orElseThrow().snapshotVersion();
        long resolvedBefore = beforeVersion == 0 ? resolvedVersion + 1 : beforeVersion;
        return runEvidenceStoreIfSafe().map(store -> store.page(sessionId, resolvedVersion, resolvedBefore, maxItems));
    }

    @Override
    public Optional<CodeSessionRunEvidence> exactRunEvidence(
            SessionId sessionId, RunId runId) {
        return runEvidenceStoreIfSafe().flatMap(store -> store.exactRun(sessionId, runId));
    }

    @Override
    public Optional<CodeSessionRunDiffPage> sessionRunDiff(SessionId sessionId, long sessionVersion,
            RunId runId, int cursor, int maxEntries) {
        return runEvidenceStoreIfSafe()
            .flatMap(store -> Optional.ofNullable(store.diff(sessionId, sessionVersion, runId, cursor, maxEntries)));
    }

    @Override
    public Optional<CodeArtifactPage> sessionRunArtifact(String uri, String digest, long totalBytes, long offset,
            int maxBytes) {
        return runEvidenceStoreIfSafe().map(store -> store.readArtifact(uri, digest, totalBytes, offset, maxBytes));
    }

    @Override
    public void recordApprovalReceipt(CodeApprovalReceipt receipt) {
        Objects.requireNonNull(receipt, "receipt");
        // Stateless/generic protocol fixtures have no Session evidence owner.
        // A configured Product Host always supplies a Session identity; when
        // owner-private evidence is available, failure remains fail-closed.
        if (receipt.sessionId().isEmpty()) {
            return;
        }
        runEvidenceStoreIfSafe().ifPresent(store -> store.writeApprovalReceipt(receipt));
    }

    protected final ProductSessionStore sessionStore() {
        ProductSessionStore current = sessionStore;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            current = sessionStore;
            if (current == null) {
                current = new ProductSessionStore(configuration.sessionDirectory(), configuration.workspace(),
                        configuration.modelProfile(), productArtifactIngressIfSafe(),
                        (id, tail) -> ProductTaskOutcomeProjection.requiresRecovery(runEvidenceStoreIfSafe(), id, tail));
                sessionStore = current;
            }
            return current;
        }
    }

    private ProductExecutionEnvironment executionEnvironment(SessionId sessionId) {
        ProductExecutionEnvironment environment = sessionStore().executionEnvironment(sessionId);
        managedWorktreeService().validate(environment);
        return environment;
    }

    @Override
    public Optional<InteractiveTerminalService> interactiveTerminals() {
        ProductInteractiveTerminalService current = interactiveTerminals;
        if (current != null) {
            return Optional.of(current);
        }
        synchronized (this) {
            current = interactiveTerminals;
            if (current == null) {
                current = new ProductInteractiveTerminalService(this::executionEnvironment, sessionStore());
                interactiveTerminals = current;
            }
            return Optional.of(current);
        }
    }

    @Override
    public Optional<AppProtocol.ManagedWorktreeCreateResult> createManagedWorktree(SessionId sessionId) {
        Objects.requireNonNull(sessionId, "sessionId");
        if (configuration.commandContainer().isPresent()) {
            throw new IllegalStateException("Managed worktrees are unavailable with the configured OCI command backend");
        }
        if (!ProductGitDeliveryService.supported(configuration.workspace())) {
            return Optional.empty();
        }
        ProductManagedWorktreeService service = managedWorktreeService();
        ProductManagedWorktreeService.Creation creation = service.createWithOwnership(sessionId);
        AppProtocol.ManagedWorktreeCreateResult created = creation.result();
        ProductExecutionEnvironment environment =
                ProductExecutionEnvironment.worktree(Path.of(created.workspacePath()), sessionId);
        try {
            sessionStore().bindExecutionEnvironment(sessionId, environment);
            service.validate(environment);
            return Optional.of(created);
        } catch (RuntimeException | Error failure) {
            if (creation.created()) {
                try {
                    service.remove(environment);
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        }
    }

    private ProductManagedWorktreeService managedWorktreeService() {
        ProductManagedWorktreeService current = managedWorktrees;
        if (current == null) {
            synchronized (this) {
                current = managedWorktrees;
                if (current == null) {
                    current = new ProductManagedWorktreeService(configuration.workspace(),
                            configuration.sessionDirectory().resolveSibling("worktrees"));
                    managedWorktrees = current;
                }
            }
        }
        return current;
    }

    private ProductDeliveryRecoveryStore deliveryRecoveryStore() {
        ProductDeliveryRecoveryStore current = deliveryRecoveryStore;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            current = deliveryRecoveryStore;
            if (current == null) {
                current = new ProductDeliveryRecoveryStore(configuration.sessionDirectory(), configuration.workspace());
                deliveryRecoveryStore = current;
            }
            return current;
        }
    }

    private Optional<ProductDeliveryRecoveryStore> deliveryRecoveryStoreIfSafe() {
        if (ProductProjectApprovalGrantStore.isWorkspaceControlled(configuration.sessionDirectory(),
                configuration.workspace())) {
            return Optional.empty();
        }
        return Optional.of(deliveryRecoveryStore());
    }

    private Optional<ProductSessionInputInbox> sessionInputInboxIfSafe(Clock clock) {
        if (ProductSessionInputInbox.isWorkspaceControlled(configuration.sessionDirectory(), configuration.workspace())) {
            return Optional.empty();
        }
        ProductSessionInputInbox current = sessionInputInbox;
        if (current != null) {
            return Optional.of(current);
        }
        synchronized (this) {
            current = sessionInputInbox;
            if (current == null) {
                current = new ProductSessionInputInbox(configuration.sessionDirectory(), configuration.workspace(),
                        clock);
                sessionInputInbox = current;
            }
            return Optional.of(current);
        }
    }

    /**
     * Publishes the terminal Product facts that a hard Host exit could not run
     * through {@link ProductCodeTask#finalizeOutcome(CodeRunOutcome)}. The
     * delivery checkpoint and Session journal are Java-owned facts; the
     * Session lease proves that the producing run is no longer active.
     */
    private void reconcileInterruptedEvidence(ProductSessionStore sessions, List<SessionId> sessionIds) {
        Optional<ProductDeliveryRecoveryStore> recoveries = deliveryRecoveryStoreIfSafe();
        Optional<ProductRunEvidenceStore> evidence = runEvidenceStoreIfSafe();
        if (sessionIds.isEmpty() || recoveries.isEmpty() || evidence.isEmpty()) {
            return;
        }
        for (SessionId sessionId : sessionIds.stream().distinct().toList()) {
            ProductExecutionEnvironment environment = executionEnvironment(sessionId);
            Optional<WorkspaceRunLeases.RunLease> stopped = WorkspaceRunLeases.tryAcquireRunLease(environment.workspace());
            if (stopped.isEmpty()) {
                continue;
            }
            WorkspaceRunLeases.RunLease lease = stopped.orElseThrow();
            try {
                Optional<CodeDeliveryRecoveryState> recovery = recoveries.orElseThrow().read(sessionId);
                if (recovery.isEmpty()) {
                    continue;
                }
                Optional<CodeSessionTranscriptPage> transcript = sessions.transcript(sessionId, -1, 0, 1);
                if (transcript.isEmpty() || transcript.orElseThrow().items().isEmpty()) {
                    continue;
                }
                CodeSessionTranscriptItem tail =
                        transcript.orElseThrow().items().get(transcript.orElseThrow().items().size() - 1);
                ProductRunEvidenceStore exactStore = evidence.orElseThrow();
                if (exactStore.exactRun(sessionId, tail.runId()).isPresent()) {
                    continue;
                }
                CodeSessionInputOccurrence input = sessions
                    .committedRunInput(sessionId, tail.runId())
                    .orElseThrow(() -> new IllegalStateException(
                            "Interrupted Run is missing its exact committed USER input"));
                ProductInterruptedRunEvidence.publish(configuration, exactStore, sessionId, environment.workspace(),
                        transcript.orElseThrow().snapshotVersion(), tail.runId(), tail.createdAt(),
                        recovery.orElseThrow(), ProductCodeTask.taskBriefRevision(input.message().metadata()));
            } finally {
                lease.close();
            }
        }
    }

    private static void reconcileStoppedInputs(SessionInputInbox inbox, SessionId sessionId,
            ProductSessionStore sessions) {
        inbox
            .snapshot(sessionId)
            .stream()
            .filter(item -> item.status() == SessionInputStatus.PENDING || item.status() == SessionInputStatus.CLAIMED
                    || item.status() == SessionInputStatus.RECONCILING)
            .map(item -> item.targetRunId())
            .distinct()
            .forEach(runId -> inbox.reconcileStoppedRun(sessionId, runId, sessions).toCompletableFuture().join());
    }

    private ProductRunEvidenceStore runEvidenceStore() {
        ProductRunEvidenceStore current = runEvidenceStore;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            current = runEvidenceStore;
            if (current == null) {
                current = new ProductRunEvidenceStore(configuration.sessionDirectory(), configuration.workspace());
                runEvidenceStore = current;
            }
            return current;
        }
    }

    private Optional<ProductRunEvidenceStore> runEvidenceStoreIfSafe() {
        if (ProductProjectApprovalGrantStore.isWorkspaceControlled(configuration.sessionDirectory(),
                configuration.workspace())) {
            return Optional.empty();
        }
        return Optional.of(runEvidenceStore());
    }

    private static Optional<CodeDeliveryRecoveryState> pendingRecovery(ProductSessionStore sessions,
            Optional<ProductDeliveryRecoveryStore> store, Optional<SessionId> sessionId, CodeRunIntent intent) {
        if (store.isEmpty() || sessionId.isEmpty()) {
            return Optional.empty();
        }
        ProductDeliveryRecoveryStore exactStore = store.orElseThrow();
        SessionId exactSession = sessionId.orElseThrow();
        Optional<CodeDeliveryRecoveryState> own = exactStore.read(exactSession);
        if (own.isPresent() || intent != CodeRunIntent.RECOVERY) {
            return own;
        }
        return sessions
            .recoverySource(exactSession)
            .flatMap(source -> exactStore.transfer(source, exactSession));
    }

    private boolean completedDeliveryContinuation(ProductSessionStore sessions, Optional<SessionId> sessionId,
            Optional<CodeDeliveryRecoveryState> pending) {
        if (sessionId.isEmpty() || pending.isEmpty()) {
            return false;
        }
        SessionId exactSession = sessionId.orElseThrow();
        long snapshotVersion = sessions.head(exactSession).toCompletableFuture().join().version();
        return runEvidenceStoreIfSafe()
            .map(store -> store.matchesContinuableDelivery(exactSession, snapshotVersion, pending.orElseThrow()))
            .orElse(false);
    }

    static CodeEditingProtocol editingProtocol(
            ProductModelCapabilityProfile profile) {
        return Objects.requireNonNull(profile, "profile").supportsLarkGrammarTools()
                ? CodeEditingProtocol.LARK_APPLY_PATCH
                : CodeEditingProtocol.COMPATIBLE_JSON;
    }

    static void requireStableCapabilityProfile(
            ProductModelCapabilityProfile admitted,
            ProductModelCapabilityProfile constructed) {
        if (!Objects.requireNonNull(constructed, "constructed").equals(Objects.requireNonNull(admitted, "admitted"))) {
            throw new IllegalStateException("Provider capability changed between task admission and construction");
        }
    }

    private static void closeFailedOpen(Throwable failure, AgentRunner runner, CodeWorkspace workspace,
            ProductModelHandle model, WorkspaceRunLeases.RunLease runLease) {
        if (runner != null) {
            closeSuppressing(failure, runner::close);
        }
        if (workspace != null) {
            closeSuppressing(failure, workspace::close);
        }
        if (model != null) {
            closeSuppressing(failure, model::close);
        }
        closeSuppressing(failure, runLease::releaseSettledOciExecution);
        closeSuppressing(failure, runLease::close);
    }

    private static void closeSuppressing(Throwable failure, Runnable close) {
        try {
            close.run();
        } catch (RuntimeException | Error closeFailure) {
            if (failure != closeFailure) {
                failure.addSuppressed(closeFailure);
            }
        }
    }

    /**
     * Starts derived title work only after the main task has one settled Provider response.
     * Auxiliary model work never amplifies authentication, connection or first-call failures.
     */
    private static AgentModel observeFirstSettledTaskResponse(AgentModel delegate, Runnable observer) {
        Objects.requireNonNull(delegate, "delegate");
        Objects.requireNonNull(observer, "observer");
        AtomicBoolean observed = new AtomicBoolean();
        return new AgentModel() {
            @Override
            public String id() {
                return delegate.id();
            }

            @Override
            public Optional<String> executionScope() {
                return delegate.executionScope();
            }

            @Override
            public ModelCapabilities capabilities() {
                return delegate.capabilities();
            }

            @Override
            public CompletionStage<ModelResponse> generate(
                    ModelRequest request,
                    ModelCallContext context,
                    Consumer<ModelStreamEvent> eventSink) {
                CompletionStage<ModelResponse> stage =
                        delegate.generate(request, context, eventSink);
                Object purpose = request.options().get(ProductProviderTelemetryModel.PURPOSE_OPTION);
                if (purpose == null || ProductProviderTelemetryModel.DEFAULT_PURPOSE.equals(purpose)) {
                    stage.whenComplete((response, failure) -> {
                        if (failure == null && response != null && observed.compareAndSet(false, true)) {
                            try {
                                observer.run();
                            } catch (RuntimeException ignoredDerivedMetadataFailure) {
                                // A derived title cannot change the authoritative coding task.
                            }
                        }
                    });
                }
                return stage;
            }
        };
    }

    static final class DeferredTitleGeneration implements AutoCloseable {
        private final Optional<ProductSessionTitleGenerator> generator;
        private final AtomicReference<AgentMessage> input = new AtomicReference<>();
        private final AtomicBoolean responseSettled = new AtomicBoolean();
        private final AtomicBoolean started = new AtomicBoolean();

        private DeferredTitleGeneration(Optional<ProductSessionTitleGenerator> generator) {
            this.generator = Objects.requireNonNull(generator, "generator");
        }

        void prepare(AgentMessage message) {
            Objects.requireNonNull(message, "message");
            input.compareAndSet(null, message);
            startIfReady();
        }

        private void onSettledTaskResponse() {
            responseSettled.set(true);
            startIfReady();
        }

        private void startIfReady() {
            ProductSessionTitleGenerator exactGenerator = generator.orElse(null);
            AgentMessage exactInput = input.get();
            if (exactGenerator != null && exactInput != null && responseSettled.get()
                    && started.compareAndSet(false, true)) {
                exactGenerator.start(exactInput);
            }
        }

        Optional<Map<String, Object>> usageDetails() {
            return generator.map(ProductSessionTitleGenerator::usageDetails);
        }

        @Override
        public void close() {
            generator.ifPresent(ProductSessionTitleGenerator::close);
        }
    }

    @FunctionalInterface
    protected interface ModelHandleSupplier {
        ProductModelHandle get(ProductHostConfiguration configuration);
    }

    @FunctionalInterface
    protected interface CapabilityProfileSupplier {
        ProductModelCapabilityProfile get(
                ProductHostConfiguration configuration);
    }
}
