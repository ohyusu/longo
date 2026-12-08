package io.github.ohyusu.longo.appserver.runtime;

import io.github.ohyusu.longo.appserver.protocol.AppProtocolLimits;

import io.github.ohyusu.longo.appserver.session.CodeProjectTaskSearchResult;
import io.github.ohyusu.longo.appserver.task.CodeCollaborationMode;
import io.github.ohyusu.longo.harness.session.input.SessionInputMutationResult;
import java.math.BigDecimal;
import io.github.ohyusu.longo.appserver.protocol.AppProtocol;
import io.github.ohyusu.longo.appserver.protocol.AppProtocolSchema;
import io.github.ohyusu.longo.appserver.protocol.ProtocolJson;
import io.github.ohyusu.longo.appserver.protocol.ProtocolTransport;
import io.github.ohyusu.longo.appserver.store.ProductStateStore;
import io.github.ohyusu.longo.appserver.store.ProductArtifactStore;
import io.github.ohyusu.longo.appserver.store.TaskBriefStore;
import io.github.ohyusu.longo.appserver.task.CodeTask;
import io.github.ohyusu.longo.appserver.task.CodeTaskRequest;
import io.github.ohyusu.longo.appserver.task.CodeRunIntent;
import io.github.ohyusu.longo.appserver.task.CodePromptResolution;
import io.github.ohyusu.longo.appserver.task.CodeProductHost;
import io.github.ohyusu.longo.appserver.task.CodeProductCapability;
import io.github.ohyusu.longo.appserver.task.CodeApprovalPolicy;
import io.github.ohyusu.longo.appserver.session.CodeSessionTranscriptPage;
import io.github.ohyusu.longo.appserver.session.CodeSessionSummary;
import io.github.ohyusu.longo.appserver.session.CodeProjectSummary;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunEvidencePage;
import io.github.ohyusu.longo.appserver.session.CodeSessionRunDiffPage;
import io.github.ohyusu.longo.appserver.session.CodeSessionLineage;
import io.github.ohyusu.longo.appserver.session.CodeSessionListPage;
import io.github.ohyusu.longo.appserver.session.CodeSessionListQuery;
import io.github.ohyusu.longo.appserver.session.CodeProjectTaskSearchQuery;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputBinding;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputPrompt;
import io.github.ohyusu.longo.appserver.session.CodeSessionInputOccurrence;
import io.github.ohyusu.longo.appserver.session.CodeSessionForkModelProfile;
import io.github.ohyusu.longo.appserver.session.CodeSessionFork;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.harness.session.SessionId;
import io.github.ohyusu.longo.harness.session.input.SessionInputInbox;
import io.github.ohyusu.longo.harness.session.input.SessionInputItem;
import io.github.ohyusu.longo.harness.session.input.SessionInputPlacement;
import io.github.ohyusu.longo.harness.session.input.SessionInputStatus;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.ControlResult;
import io.github.ohyusu.longo.code.CodeAgentRun;
import io.github.ohyusu.longo.code.evidence.CodeArtifactPage;
import io.github.ohyusu.longo.code.evidence.CodeWorkspaceDiffEntry;
import java.io.IOException;
import io.github.ohyusu.longo.code.execution.WindowsLocalSandboxUnavailableException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import static io.github.ohyusu.longo.appserver.runtime.TaskAdmissionDigests.canonicalMetadataDigest;
import static io.github.ohyusu.longo.appserver.runtime.TaskAdmissionDigests.canonicalTaskAdmissionDigest;
import static io.github.ohyusu.longo.appserver.task.CodeProductCapability.*;

/**
 * Bounded stdio JSONL boundary for concurrent host-configured coding host.
 *
 * <p>One process initializes once and admits a bounded set of independent
 * Runs. Each Run owns its task, Runner, Workspace handle, Provider handle,
 * approval broker, question broker and event projection. Terminal evidence is
 * retained by Run identity within a fixed bound. Java Runtime and Code services
 * remain the only execution authorities.</p>
 */
public final class AppServerRuntime {
    private static final int MAX_RESTORED_ARTIFACT_CLAIMS = 8_192;
    private static final int MAX_RETAINED_TERMINAL_RUNS = 8;
    private static final String RUN_INTENT_METADATA = "compileflow.product.task.intent";
    private static final String TASK_MODEL_PROFILE_METADATA = "compileflow.product.task.model-profile";
    private static final String TASK_REQUEST_METADATA_DIGEST = "compileflow.product.task.request-metadata-sha256";
    private static final String TASK_ADMISSION_DIGEST = "compileflow.product.task.admission-sha256";
    private static final String CONTROL_DISPLAY_PREVIEW_METADATA = "compileflow.runtime.control.display-preview";
    private static final Set<String> RESTORED_ARTIFACT_FIELDS =
            Set.of("uri", "stream", "toolCallId", "digest", "sizeBytes", "truncated");
    private final String runtimeVersion;
    private final CodeProductHost host;
    private final Set<CodeProductCapability> hostCapabilities;
    private final WorkspaceMutationProtocol workspaceMutations;
    private final InteractiveTerminalProtocol terminals;
    private final Optional<ProductStateStore> productStateStore;
    private final Optional<TaskBriefStore> taskBriefStore;
    private final Optional<SessionInputInbox> sessionInputInbox;
    private final Optional<ProductArtifactStore> productArtifactStore;
    private final int maxActiveRuns;
    private final SessionApprovalGrants sessionApprovalGrants;
    private final AtomicBoolean served = new AtomicBoolean();
    // Opens after an orderly shutdown ACK, or after transport termination permits cleanup.
    private final CompletableFuture<Void> runRetirementReady = new CompletableFuture<>();
    // Retains the first negotiation only after initialized and its original restorations are published.
    private final CompletableFuture<AppProtocol.InitializeResult> initializationReady = new CompletableFuture<>();
    private final RequestLedger ledger = new RequestLedger();
    private final Map<String, Map<String, RestoredArtifact>> restoredArtifactsBySession = new LinkedHashMap<>();
    private final Map<String, AppServerRunContext> runs = new LinkedHashMap<>();
    // Guarded by runs; one transient owner restores a given Run, with no Host I/O under the lock.
    private final Map<String, CompletableFuture<AppServerRunContext>> runRestorations = new LinkedHashMap<>();
    // Guarded by runs; registration and the shutdown snapshot share this boundary.
    private boolean runContextsClosing;
    private final Set<CompletableFuture<Void>> taskCleanups = new LinkedHashSet<>();
    private Throwable taskCleanupFailure;
    private volatile Lifecycle lifecycle = Lifecycle.NEW;
    private volatile AppProtocol.ClientCapabilities negotiated;
    private volatile ProtocolTransport.Writer writer;
    private volatile AppRequestDispatcher requestDispatcher;
    private volatile InputStream input;
    private volatile boolean disconnected;
    private final Object frameReadGate = new Object();
    private Thread frameReadThread;
    private boolean frameReadInProgress;
    private boolean frameReadWakeup;
    private boolean frameReadEnteredInterrupted;
    private boolean frameReadInterruptedBeforeWake;
    private final AppServerShutdown shutdown = new AppServerShutdown();
    private int admittedRuns;
    private final SessionAuthorityProtocol sessionAuthority;

    /**
     * Creates a server whose Product Host supplies all model, policy, Session,
     * workspace and execution-backend authority.
     *
     * @param runtimeVersion bounded product/runtime version shown to clients
     * @param host Product Host that owns per-task resources and lifecycle
     */
    public AppServerRuntime(String runtimeVersion, CodeProductHost host) {
        this.runtimeVersion = requireText(runtimeVersion, "runtimeVersion", 128);
        this.host = Objects.requireNonNull(host, "host");
        this.sessionAuthority = new SessionAuthorityProtocol(Objects.requireNonNull(host.sessionAuthority(), "sessionAuthority"));
        this.hostCapabilities = Set.copyOf(Objects.requireNonNull(host.capabilities(),
                "CodeProductHost returned null capabilities"));
        this.workspaceMutations = new WorkspaceMutationProtocol(host, hostCapabilities.contains(MANAGED_WORKTREES),
                Objects.requireNonNull(host.gitDeliveryService(), "CodeProductHost returned null Git delivery service"),
                Objects.requireNonNull(host.workspaceChangeRevertService(),
                        "CodeProductHost returned null workspace revert service"));
        this.terminals = new InteractiveTerminalProtocol(Objects.requireNonNull(host.interactiveTerminals(),
                "CodeProductHost returned null interactive terminal service"));
        this.productStateStore = Objects.requireNonNull(host.productStateStore(),
                "CodeProductHost returned null product state store");
        this.taskBriefStore = Objects.requireNonNull(host.taskBriefStore(),
                "CodeProductHost returned null task brief store");
        this.sessionInputInbox = Objects.requireNonNull(host.sessionInputInbox(),
                "CodeProductHost returned null Session input inbox");
        this.productArtifactStore = Objects.requireNonNull(host.productArtifactStore(),
                "CodeProductHost returned null Product artifact store");
        this.maxActiveRuns = hostCapabilities.contains(PARALLEL_RUNS) ? AppProtocolLimits.MAX_ACTIVE_RUNS : 1;
        this.sessionApprovalGrants = new SessionApprovalGrants(Objects
            .requireNonNull(host.projectApprovalGrantStore(), "CodeProductHost returned null approval grant store")
            .orElse(null));
    }

    /**
     * Serves one JSON object per line until EOF, transport failure, or shutdown.
     * The call owns the dedicated protocol lifetime; output failure may close
     * input to unblock a waiting reader.
     *
     * @param source client request stream
     * @param sink server response and notification stream
     * @throws IOException when input fails independently of a disconnect
     */
    public void serve(InputStream source, OutputStream sink) throws IOException {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(sink, "sink");
        if (!served.compareAndSet(false, true)) {
            throw new IllegalStateException("An app-server instance serves exactly one connection");
        }
        input = source;
        ProtocolTransport.Reader reader = new ProtocolTransport.Reader(source);
        ProtocolTransport.Writer output = new ProtocolTransport.Writer(sink, this::disconnect);
        writer = output;
        AppRequestDispatcher requestDispatch = new AppRequestDispatcher(this::dispatchRequest, output,
                AppServerRuntime::requestError, this::disconnect);
        requestDispatcher = requestDispatch;
        Throwable failure = null;
        try {
            while (!disconnected && !shutdown.requested()) {
                ProtocolTransport.Frame frame;
                try {
                    frame = nextFrame(reader);
                } catch (IOException inputFailure) {
                    if (!disconnected && !shutdown.requested()) {
                        throw inputFailure;
                    }
                    break;
                }
                if (disconnected || shutdown.requested()) break;
                if (frame == null) {
                    requestDispatch.finishInput();
                    disconnected = true;
                    break;
                }
                if (frame.tooLarge()) {
                    output.send(ProtocolJson.error(null, -32700, AppProtocol.AppErrorReason.FRAME_TOO_LARGE,
                            "Input frame exceeds the configured byte limit"));
                    continue;
                }
                shutdown.admit(() -> {
                    if (!disconnected) handle(frame.bytes(), output);
                });
            }
        } catch (Throwable current) {
            failure = current;
        } finally {
            requestDispatch.retire();
            initializationReady.completeExceptionally(new IllegalStateException("App transport is closed"));
            // An orderly runtime/shutdown owns an explicit post-write cancellation.
            // Do not let finally race that causal acknowledgement. EOF and
            // transport failure still cancels and rejects approvals immediately.
            List<AppServerRunContext> currentRuns;
            List<CompletableFuture<AppServerRunContext>> restoringRuns;
            synchronized (runs) {
                runContextsClosing = true;
                currentRuns = List.copyOf(runs.values());
                restoringRuns = List.copyOf(runRestorations.values());
            }
            // Release observers without revoking an entered Host call; its late result still has an owner.
            restoringRuns.forEach(restoration -> restoration.complete(null));
            List<AutoCloseable> cleanup = new ArrayList<>();
            if (!shutdown.requested()) {
                runRetirementReady.complete(null);
                for (AppServerRunContext current : currentRuns) {
                    cleanup.add(() -> current.disconnected("Protocol connection closed"));
                }
            }
            cleanup.add(requestDispatch);
            cleanup.add(() -> {
                try {
                    output.close();
                } finally {
                    // Failed or exhausted output also ends the ACK waiting obligation.
                    runRetirementReady.complete(null);
                }
            });
            for (AppServerRunContext current : currentRuns) {
                cleanup.add(() -> closeContext(current));
            }
            cleanup.add(this::awaitTaskCleanups);
            cleanup.add(() -> {
                synchronized (runs) {
                    runs.clear();
                }
            });
            cleanup.add(terminals);
            cleanup.add(sessionApprovalGrants);
            cleanup.add(() -> lifecycle = Lifecycle.SHUTDOWN);
            cleanup.add(host);
            for (AutoCloseable action : cleanup) {
                try {
                    action.close();
                } catch (Throwable current) {
                    if (failure == null) {
                        failure = current;
                    } else if (failure != current) {
                        failure.addSuppressed(current);
                    }
                }
            }
        }
        if (failure instanceof IOException inputFailure) {
            throw inputFailure;
        }
        if (failure instanceof RuntimeException runtimeFailure) {
            throw runtimeFailure;
        }
        if (failure instanceof Error fatalFailure) {
            throw fatalFailure;
        }
        if (failure != null) {
            throw new IOException("Protocol connection or resource cleanup failed", failure);
        }
    }

    private ProtocolTransport.Frame nextFrame(ProtocolTransport.Reader reader) throws IOException {
        Thread current = Thread.currentThread();
        synchronized (frameReadGate) {
            if (disconnected || shutdown.requested()) return null;
            frameReadThread = current;
            frameReadInProgress = true;
            frameReadWakeup = false;
            frameReadEnteredInterrupted = current.isInterrupted();
            frameReadInterruptedBeforeWake = false;
        }
        try {
            return reader.next();
        } catch (java.io.InterruptedIOException interrupted) {
            synchronized (frameReadGate) {
                if (frameReadWakeup && shutdown.requested()) return null;
            }
            throw interrupted;
        } finally {
            synchronized (frameReadGate) {
                frameReadInProgress = false;
                frameReadThread = null;
                if (frameReadWakeup) {
                    // Clear this phase's issued wakeup, preserving interrupt bits observed
                    // at entry or before wake; a later concurrent interrupt is indistinguishable.
                    boolean restore = frameReadEnteredInterrupted || frameReadInterruptedBeforeWake;
                    Thread.interrupted();
                    if (restore) current.interrupt();
                }
                frameReadWakeup = false;
            }
        }
    }

    private void wakeFrameReader() {
        synchronized (frameReadGate) {
            if (frameReadInProgress && !frameReadWakeup) {
                frameReadInterruptedBeforeWake = frameReadThread.isInterrupted();
                frameReadWakeup = true;
                frameReadThread.interrupt();
            }
        }
    }

    private void handle(byte[] bytes, ProtocolTransport.Writer output) {
        ProtocolJson.Request request;
        try {
            request = ProtocolJson.request(bytes);
        } catch (ProtocolJson.ProtocolFailure failure) {
            output.send(error(failure));
            return;
        }
        if (SessionAuthorityProtocol.handles(request.method()) && lifecycle == Lifecycle.NEW) {
            output.send(ProtocolJson.error(request.id(), -32001, AppProtocol.AppErrorReason.NOT_INITIALIZED,
                    "initialize must be the first accepted request"));
            return;
        }
        if (lifecycle == Lifecycle.INITIALIZED && !request.method().equals("initialize")
                && !request.method().equals("runtime/shutdown")) {
            try {
                // Only bounded admission runs under shutdown.admit. Both synchronous Host calls
                // and native stages leave the reader; their original authorities retain command identity.
                requestDispatcher.submit(request);
            } catch (RuntimeException failure) {
                output.send(requestError(request, failure));
            }
            return;
        }
        // Initialization and shutdown are short protocol barriers. Keep their original post-write
        // callbacks on the sole Writer, without running initialized Host I/O in the reader.
        if (requestDispatcher.hasPending(request.id())) {
            output.send(ProtocolJson.error(request.id(), -32600, AppProtocol.AppErrorReason.REQUEST_ID_REUSED,
                    "Request identity is already in flight on this connection"));
            return;
        }
        try {
            boolean initializing = lifecycle == Lifecycle.NEW;
            Dispatch reply = dispatchProductRequest(request);
            if (initializing && lifecycle == Lifecycle.INITIALIZED) {
                // Admit both frames before the reader can start shutdown. The sole Writer flushes them in order.
                output.send(reply.response());
                output.send(initializedFrame(), reply.afterWrite());
            } else {
                output.send(reply.response(), reply.afterWrite());
            }
        } catch (RuntimeException failure) {
            output.send(requestError(request, failure));
        }
    }

    private CompletionStage<Dispatch> dispatchRequest(ProtocolJson.Request request) {
        if (shutdown.requested()) {
            throw failure(request, -32002, AppProtocol.AppErrorReason.INVALID_STATE, "Runtime is shutting down");
        }
        if (request.method().equals("runtime/attach")) {
            requireLifecycle(request, Lifecycle.INITIALIZED);
            // Return a private stage: transport retirement may cancel this observer, never the original initialization.
            return initializationReady.thenApply(ignored -> {
                if (shutdown.requested() || disconnected) {
                    throw failure(request, -32002, AppProtocol.AppErrorReason.INVALID_STATE, "Runtime is shutting down");
                }
                return dispatchProductRequest(request);
            });
        }
        if (SessionAuthorityProtocol.handles(request.method())) {
            requireLifecycle(request, Lifecycle.INITIALIZED);
            return sessionAuthority.dispatch(request).thenApply(response -> new Dispatch(response, () -> {}));
        }
        return CompletableFuture.completedFuture(dispatchProductRequest(request));
    }

    private Dispatch dispatchProductRequest(ProtocolJson.Request request) {
        String fingerprint = ProtocolJson.fingerprint(request);
        // Cursor reads have no mutation receipt and never consume the effect deduplication ledger.
        boolean cursorRead = request.id().startsWith("read_");
        if (cursorRead && !request.method().equals("terminal/read")) {
            throw failure(request, -32600, AppProtocol.AppErrorReason.REQUEST_ID_REUSED,
                    "The read_ identity namespace is reserved for terminal cursor reads");
        }
        RequestLedger.Lookup lookup = cursorRead ? new RequestLedger.Lookup(null, false)
                : ledger.lookup(request.id(), fingerprint);
        if (lookup.response() != null) {
            return new Dispatch(lookup.response(), () -> {});
        }
        if (lookup.knownWithoutResponse()) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.DUPLICATE_NOT_REPLAYABLE,
                    "The duplicate request response is no longer retained");
        }
        Dispatch reply;
        try {
            reply = dispatch(request);
        } catch (RuntimeException failure) {
            reply = new Dispatch(requestError(request, failure), () -> {});
        }
        if (!cursorRead) {
            ledger.remember(request.id(), fingerprint, reply.response());
        }
        return reply;
    }

    private Dispatch dispatch(ProtocolJson.Request request) {
        if (lifecycle == Lifecycle.NEW && !request.method().equals("initialize")) {
            throw failure(request, -32001, AppProtocol.AppErrorReason.NOT_INITIALIZED,
                    "initialize must be the first accepted request");
        }
        if (AppProtocolSchema.method(request.method()).isEmpty()) {
            throw failure(request, -32601, AppProtocol.AppErrorReason.METHOD_NOT_FOUND,
                    "Method is not supported by protocol version " + AppProtocol.VERSION);
        }
        if (sessionAuthority.configured() && (request.method().startsWith("run/")
                || request.method().startsWith("session/input/") || Set.of("approval/respond", "question/answer",
                "session/fork", "session/recover", "session/open").contains(request.method()))) {
            throw failure(request, -32002, AppProtocol.AppErrorReason.INVALID_STATE,
                    "Configured Session authority requires the original Session/Turn/Interaction command path");
        }
        return switch (request.method()) {
            case "initialize" -> initialize(request);
            case "runtime/attach" -> runtimeAttach(request);
            case "runtime/list" -> runtimeList(request);
            case "runtime/snapshot" -> runtimeSnapshot(request);
            case "provider/status" -> providerStatus(request);
            case AppRequestDispatcher.LIST_PROJECTS -> projects(request);
            case "project/taskSearch" -> searchProjectTasks(request);
            case AppRequestDispatcher.LIST_SESSIONS -> sessions(request);
            case "session/rename" -> renameSession(request);
            case "session/archive" -> archiveSession(request);
            case "session/delete" -> deleteSession(request);
            case "session/lineage" -> sessionLineage(request);
            case "session/fork" -> forkSession(request);
            case "session/recover" -> recoverSession(request);
            case AppRequestDispatcher.OPEN_SESSION -> sessionOpen(request);
            case "session/transcript" -> sessionTranscript(request);
            case "session/input/list" -> sessionInputs(request);
            case "session/input/read" -> readSessionInput(request);
            case "session/input/replace" -> replaceSessionInput(request);
            case "session/input/discard" -> mutateSessionInput(request, false);
            case "session/input/promote" -> mutateSessionInput(request, true);
            case "session/run/evidence" -> sessionRunEvidence(request);
            case "session/run/diff" -> sessionRunDiff(request);
            case "product/state/read" -> productState(request);
            case "product/state/update" -> updateProductState(request);
            case "task/brief/read" -> taskBrief(request);
            case "task/brief/update" -> updateTaskBrief(request);
            case "delivery/git/preview", "delivery/git/commit", "delivery/git/reconcile", "delivery/git/push/preview",
                    "delivery/git/push", "delivery/git/push/reconcile", "delivery/git/pull-request/preview",
                    "delivery/git/pull-request/create", "delivery/git/pull-request/reconcile",
                    "workspace/revert/preview", "workspace/revert/apply", "workspace/revert/reconcile",
                    "workspace/worktree/create" -> workspaceMutation(request);
            case "product/artifact/stage" -> stageProductArtifact(request);
            case "product/artifact/read" -> readProductArtifact(request);
            case "product/artifact/delete" -> deleteProductArtifact(request);
            case "workspace/reference/search" -> workspaceReferences(request);
            case "workspace/reference/searchSession" -> workspaceReferenceSearchSession(request);
            case "workspace/reference/searchSession/stop" -> stopWorkspaceReferenceSearchSession(request);
            case "workspace/file/preview", "workspace/file/open" -> workspaceFilePreview(request);
            case "terminal/list", "terminal/open", "terminal/read", "terminal/write", "terminal/resize",
                    "terminal/close" -> terminal(request);
            case "skill/catalog/search" -> skillCatalog(request);
            case "run/start" -> start(request);
            case "run/cancel" -> cancel(request);
            case "run/steer" -> steer(request, false);
            case "run/followUp" -> steer(request, true);
            case "approval/respond" -> approve(request);
            case "question/answer" -> answerQuestion(request);
            case "approval/grant/list" -> approvalGrants(request);
            case "approval/grant/revoke" -> revokeApprovalGrant(request);
            case "artifact/read" -> artifact(request);
            case "workspace/diff" -> diff(request);
            case "runtime/shutdown" -> shutdown(request);
            default -> throw new IllegalStateException("Registered method has no server dispatcher");
        };
    }

    private Dispatch initialize(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.NEW);
        AppProtocol.InitializeParams params = ProtocolJson.params(request, AppProtocol.InitializeParams.class);
        if (!params.protocolVersion().equals(AppProtocol.VERSION)) {
            throw failure(request, -32602, AppProtocol.AppErrorReason.VERSION_MISMATCH,
                    "Client and runtime protocol versions do not match");
        }
        AppProtocol.ClientCapabilities offered = params.capabilities();
        boolean taskExecution = !sessionAuthority.configured();
        negotiated = new AppProtocol.ClientCapabilities(taskExecution && offered.assistantDeltas(), taskExecution && offered.approvalRequests(),
                taskExecution && offered.questionRequests() && hostCapabilities.contains(QUESTION_INTERACTIONS),
                taskExecution && offered.artifactRanges(), taskExecution && offered.workspaceDiffPages());
        AppProtocol.RuntimeCapabilities capabilities = new AppProtocol.RuntimeCapabilities(taskExecution, taskExecution,
                taskExecution && hostCapabilities.contains(QUESTION_INTERACTIONS),
                taskExecution && hostCapabilities.contains(PLAN_RUNS), taskExecution, taskExecution,
                hostCapabilities.contains(PROJECT_CATALOG), taskExecution, hostCapabilities.contains(SESSION_RENAME),
                hostCapabilities.contains(SESSION_ARCHIVE), hostCapabilities.contains(SESSION_DELETE),
                hostCapabilities.contains(SESSION_LINEAGE), taskExecution && hostCapabilities.contains(SESSION_FORK),
                taskExecution && hostCapabilities.contains(SESSION_MODEL_PROFILE_FORK),
                taskExecution && hostCapabilities.contains(SESSION_HISTORICAL_FORK),
                taskExecution && hostCapabilities.contains(SESSION_RECOVERY),
                hostCapabilities.contains(DELIVERY_RECOVERY), hostCapabilities.contains(SESSION_TRANSCRIPT),
                taskExecution && sessionInputInbox.isPresent(), hostCapabilities.contains(SESSION_RUN_EVIDENCE),
                productStateStore.isPresent(), taskBriefStore.isPresent(), workspaceMutations.gitDeliveryAvailable(),
                workspaceMutations.workspaceRevertAvailable(), productArtifactStore.isPresent(),
                hostCapabilities.contains(WORKSPACE_REFERENCES), hostCapabilities.contains(WORKSPACE_FILE_PREVIEW),
                hostCapabilities.contains(AGENT_SKILLS), hostCapabilities.contains(PROVIDER_STATUS),
                hostCapabilities.contains(MANAGED_WORKTREES), terminals.available(),
                taskExecution && host.supportsRunInputControls(),
                taskExecution && host.supportsRunInputControls(), taskExecution && maxActiveRuns > 1, AppProtocolLimits.MAX_FRAME_BYTES,
                AppProtocolLimits.MAX_ARTIFACT_PAGE_BYTES, AppProtocolLimits.MAX_DIFF_ENTRIES, AppProtocolLimits.MAX_PROJECT_LIST_ENTRIES,
                AppProtocolLimits.MAX_PROJECT_SESSION_ENTRIES, AppProtocolLimits.MAX_SESSION_LIST_ENTRIES,
                AppProtocolLimits.MAX_SESSION_LINEAGE_ENTRIES, AppProtocolLimits.MAX_SESSION_TRANSCRIPT_ITEMS,
                AppProtocolLimits.MAX_SESSION_RUN_EVIDENCE_ITEMS, AppProtocolLimits.MAX_PRODUCT_ARTIFACT_BYTES,
                AppProtocolLimits.MAX_PRODUCT_ARTIFACT_CHUNK_BYTES, AppProtocolLimits.MAX_PRODUCT_ARTIFACT_PAGE_BYTES,
                AppProtocolLimits.MAX_PRODUCT_ARTIFACT_CONTEXT_BYTES, AppProtocolLimits.MAX_WORKSPACE_REFERENCE_RESULTS,
                AppProtocolLimits.MAX_WORKSPACE_PREVIEW_BYTES, AppProtocolLimits.MAX_WORKSPACE_PREVIEW_LINES,
                AppProtocolLimits.MAX_GIT_DELIVERY_FILES, AppProtocolLimits.MAX_SKILL_RESULTS, AppProtocolLimits.MAX_ACTIVE_SKILLS,
                AppProtocolLimits.MAX_SKILL_CONTEXT_BYTES, maxActiveRuns, AppProtocolLimits.MAX_PROCESS_RUNS,
                AppProtocolLimits.MAX_TERMINAL_SESSIONS, AppProtocolLimits.MAX_TERMINAL_READ_CHARACTERS,
                AppProtocolLimits.MAX_TERMINAL_WRITE_CHARACTERS, AppProtocolLimits.MAX_TERMINAL_RETAINED_CHARACTERS);
        List<RunId> retained = List.copyOf(host.retainedRunIds());
        AppProtocol.InitializeResult result = new AppProtocol.InitializeResult(AppProtocol.VERSION, runtimeVersion,
                "multi-task-process", negotiated, capabilities,
                Objects.requireNonNull(host.productHostInfo(), "CodeProductHost returned null Product Host information"),
                retained.stream().map(RunId::value).toList());
        lifecycle = Lifecycle.INITIALIZED;
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {
            for (RunId runId : retained) {
                restoreRetainedRun(runId);
            }
            initializationReady.complete(result);
        });
    }

    private Dispatch runtimeAttach(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        ProtocolJson.params(request, AppProtocol.RuntimeAttachParams.class);
        // dispatchRequest waits asynchronously for this original result; no negotiation or restoration is repeated.
        AppProtocol.InitializeResult result = Objects.requireNonNull(initializationReady.getNow(null),
                "Initialization publication is not complete");
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private Dispatch runtimeSnapshot(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        AppProtocol.RuntimeSnapshotParams params = ProtocolJson.params(request, AppProtocol.RuntimeSnapshotParams.class);
        AppServerRunContext context = requireRun(request, params.runId());
        RunEventProjector current = context.projection();
        RunEventProjector.SnapshotPage page =
                current.snapshot(params.snapshotSequence(), params.cursor(), params.maxEvents());
        AppProtocol.RuntimeLifecycle state =
                page.terminal() ? AppProtocol.RuntimeLifecycle.TERMINAL : AppProtocol.RuntimeLifecycle.RUNNING;
        return new Dispatch(ProtocolJson.result(request.id(),
                new AppProtocol.RuntimeSnapshotResult(state, context.sessionId(), current.runId(),
                        page.snapshotSequence(), page.cursor(), page.events(), page.nextCursor(), page.totalEvents(),
                        page.complete())), () -> {});
    }

    private Dispatch runtimeList(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        ProtocolJson.params(request, AppProtocol.RuntimeListParams.class);
        List<AppProtocol.RuntimeRunSummary> active = runContexts()
            .stream()
            .map(context -> new AppProtocol.RuntimeRunSummary(context.sessionId(), context.runId(),
                    context.terminal() ? AppProtocol.RuntimeLifecycle.TERMINAL : AppProtocol.RuntimeLifecycle.RUNNING))
            .toList();
        return new Dispatch(ProtocolJson.result(request.id(), new AppProtocol.RuntimeListResult(active)), () -> {});
    }

    private Dispatch providerStatus(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(PROVIDER_STATUS)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise Provider status");
        }
        ProtocolJson.params(request, AppProtocol.ProviderStatusParams.class);
        AppProtocol.ProviderStatusResult result =
                Objects.requireNonNull(host.providerStatus(), "CodeProductHost returned null Provider status");
        AppProtocol.ProductHostInfo hostInfo =
                Objects.requireNonNull(host.productHostInfo(), "CodeProductHost returned null Product Host information");
        if (!hostInfo.available() || !result.provider().equals(hostInfo.provider())
                || !result.model().equals(hostInfo.model())) {
            throw new IllegalStateException("CodeProductHost returned mismatched Provider status");
        }
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private Dispatch sessions(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        AppProtocol.SessionListParams params = ProtocolJson.params(request, AppProtocol.SessionListParams.class);
        CodeSessionListPage page =
                host.sessions(new CodeSessionListQuery(params.limit(), params.archived(), params.cursor()));
        List<AppProtocol.SessionSummary> summaries =
                page.sessions().stream().map(AppServerRuntime::sessionSummary).toList();
        if (summaries.size() > params.limit()) {
            throw new IllegalStateException("CodeProductHost exceeded the requested session limit");
        }
        return new Dispatch(ProtocolJson.result(request.id(),
                new AppProtocol.SessionListResult(summaries, page.nextCursor(), page.totalSessions())), () -> {});
    }

    private Dispatch projects(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(PROJECT_CATALOG)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise a project task catalog");
        }
        AppProtocol.ProjectListParams params = ProtocolJson.params(request, AppProtocol.ProjectListParams.class);
        List<AppProtocol.ProjectSummary> projects = host
            .projects(params.projectLimit(), params.sessionLimit())
            .stream()
            .map(AppServerRuntime::projectSummary)
            .toList();
        if (projects.size() > params.projectLimit()
                || projects.stream().anyMatch(project -> project.sessions().size() > params.sessionLimit())) {
            throw new IllegalStateException("CodeProductHost exceeded the requested project catalog bounds");
        }
        return new Dispatch(ProtocolJson.result(request.id(), new AppProtocol.ProjectListResult(projects)), () -> {});
    }

    private Dispatch searchProjectTasks(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(PROJECT_CATALOG)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise a searchable project task catalog");
        }
        AppProtocol.ProjectTaskSearchParams params =
                ProtocolJson.params(request, AppProtocol.ProjectTaskSearchParams.class);
        if (params.workspacePath().isPresent() && !hostCapabilities.contains(PROJECT_WORKSPACE_TASK_SEARCH)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not support workspace-scoped task search");
        }
        CodeProjectTaskSearchResult result =
                host.searchProjectTasks(
                        new CodeProjectTaskSearchQuery(params.query(), params.limit(), params.archived(), params.workspacePath()));
        if (result.matches().size() > params.limit()) {
            throw new IllegalStateException("CodeProductHost exceeded the requested task search bound");
        }
        if (params.workspacePath().isPresent() && result.matches().stream()
                .anyMatch(match -> !match.workspacePath().equals(params.workspacePath().orElseThrow()))) {
            throw new IllegalStateException("CodeProductHost returned a task outside the requested workspace");
        }
        List<AppProtocol.ProjectTaskSearchMatch> matches = result
            .matches()
            .stream()
            .map(match -> new AppProtocol.ProjectTaskSearchMatch(match.workspacePath(), match.projectName(),
                    sessionSummary(match.session())))
            .toList();
        return new Dispatch(ProtocolJson.result(request.id(),
                new AppProtocol.ProjectTaskSearchResult(matches, result.totalMatches(), result.truncated())), () -> {});
    }

    private Dispatch renameSession(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(SESSION_RENAME)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise Session rename capability");
        }
        AppProtocol.SessionRenameParams params = ProtocolJson.params(request, AppProtocol.SessionRenameParams.class);
        SessionId sessionId = SessionId.of(params.sessionId());
        Optional<CodeSessionSummary> renamed = host.renameSession(sessionId, params.title());
        if (renamed.isPresent() && !renamed.orElseThrow().sessionId().equals(sessionId)) {
            throw new IllegalStateException("CodeProductHost returned a mismatched renamed Session");
        }
        AppProtocol.SessionRenameResult result = renamed
            .map(summary -> new AppProtocol.SessionRenameResult(true, sessionId.value(), summary.title()))
            .orElseGet(() -> new AppProtocol.SessionRenameResult(false, sessionId.value(), ""));
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private Dispatch archiveSession(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(SESSION_ARCHIVE)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise Session archive capability");
        }
        AppProtocol.SessionArchiveParams params = ProtocolJson.params(request, AppProtocol.SessionArchiveParams.class);
        SessionId sessionId = SessionId.of(params.sessionId());
        if (params.archived() && sessionActive(params.sessionId())) {
            throw failure(request, -32002, AppProtocol.AppErrorReason.INVALID_STATE,
                    "The active Session must settle before it can be archived");
        }
        boolean found = host.archiveSession(sessionId, params.archived());
        return new Dispatch(ProtocolJson.result(request.id(),
                new AppProtocol.SessionArchiveResult(found, sessionId.value(), params.archived())), () -> {});
    }

    private Dispatch deleteSession(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(SESSION_DELETE)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise Session delete capability");
        }
        AppProtocol.SessionDeleteParams params = ProtocolJson.params(request, AppProtocol.SessionDeleteParams.class);
        SessionId sessionId = SessionId.of(params.sessionId());
        if (sessionActive(params.sessionId())) {
            throw failure(request, -32002, AppProtocol.AppErrorReason.INVALID_STATE,
                    "The active Session must settle before it can be deleted");
        }
        CodeProductHost.SessionDeletionOutcome outcome = host.deleteSession(sessionId);
        return new Dispatch(ProtocolJson.result(request.id(),
                new AppProtocol.SessionDeleteResult(outcome.deleted(), sessionId.value(), outcome.cleanupPending())), () -> {});
    }

    private Dispatch productState(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        ProductStateStore store = productStateStore.orElseThrow(() -> failure(request, -32004,
                AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                "The host does not advertise product-state persistence"));
        AppProtocol.ProductStateReadParams params =
                ProtocolJson.params(request, AppProtocol.ProductStateReadParams.class);
        AppProtocol.ProductStateReadResult result =
                Objects.requireNonNull(store.read(params.sessionId()), "ProductStateStore returned null");
        if (!result.sessionId().equals(params.sessionId())) {
            throw new IllegalStateException("ProductStateStore returned a mismatched draft slot");
        }
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private Dispatch updateProductState(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        ProductStateStore store = productStateStore.orElseThrow(() -> failure(request, -32004,
                AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                "The host does not advertise product-state persistence"));
        AppProtocol.ProductStateUpdateParams params =
                ProtocolJson.params(request, AppProtocol.ProductStateUpdateParams.class);
        AppProtocol.ProductStateUpdateResult result =
                Objects.requireNonNull(store.update(params), "ProductStateStore returned null");
        if (!result.state().sessionId().equals(params.sessionId())) {
            throw new IllegalStateException("ProductStateStore returned a mismatched draft slot");
        }
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private Dispatch workspaceMutation(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        requireNoActiveRuns(request, "Workspace mutation");
        return new Dispatch(workspaceMutations.handle(request), () -> {});
    }

    private Dispatch taskBrief(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        AppProtocol.TaskBriefReadParams params = ProtocolJson.params(request, AppProtocol.TaskBriefReadParams.class);
        return new Dispatch(ProtocolJson.result(request.id(), taskBriefResult(request, params)), () -> {});
    }

    private AppProtocol.TaskBriefReadResult taskBriefResult(ProtocolJson.Request request,
            AppProtocol.TaskBriefReadParams params) {
        TaskBriefStore store = taskBriefStore.orElseThrow(() -> failure(request, -32004,
                AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                "The host does not advertise task-brief persistence"));
        AppProtocol.TaskBriefReadResult result =
                Objects.requireNonNull(store.read(params.sessionId()), "TaskBriefStore returned null");
        if (!result.sessionId().equals(params.sessionId())) {
            throw new IllegalStateException("TaskBriefStore returned a mismatched Session");
        }
        return result;
    }

    private Dispatch updateTaskBrief(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        TaskBriefStore store = taskBriefStore.orElseThrow(() -> failure(request, -32004,
                AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                "The host does not advertise task-brief persistence"));
        AppProtocol.TaskBriefUpdateParams params = ProtocolJson.params(request, AppProtocol.TaskBriefUpdateParams.class);
        AppProtocol.TaskBriefUpdateResult result =
                Objects.requireNonNull(store.update(params), "TaskBriefStore returned null");
        if (!result.brief().sessionId().equals(params.sessionId())) {
            throw new IllegalStateException("TaskBriefStore returned a mismatched Session");
        }
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private Dispatch stageProductArtifact(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        ProductArtifactStore store = productArtifactStore(request);
        AppProtocol.ProductArtifactStageParams params =
                ProtocolJson.params(request, AppProtocol.ProductArtifactStageParams.class);
        AppProtocol.ProductArtifactStageResult result =
                Objects.requireNonNull(store.stage(params), "ProductArtifactStore returned null upload progress");
        int chunkBytes = Base64.getDecoder().decode(params.data()).length;
        if (result.receivedBytes() != params.offset() + chunkBytes
                || result.complete() != (result.receivedBytes() == params.totalBytes())) {
            throw new IllegalStateException("ProductArtifactStore returned mismatched upload progress");
        }
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private Dispatch readProductArtifact(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        ProductArtifactStore store = productArtifactStore(request);
        AppProtocol.ProductArtifactReadParams params =
                ProtocolJson.params(request, AppProtocol.ProductArtifactReadParams.class);
        AppProtocol.ProductArtifactPageResult result = store
            .read(params)
            .orElseThrow(() -> failure(request, -32004, AppProtocol.AppErrorReason.PRODUCT_ARTIFACT_NOT_FOUND,
                    "Product artifact is absent or expired"));
        int pageBytes = Base64.getDecoder().decode(result.data()).length;
        if (!result.uri().equals(params.uri()) || result.offset() != params.offset() || pageBytes > params.maxBytes()) {
            throw new IllegalStateException("ProductArtifactStore returned a mismatched page");
        }
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private Dispatch deleteProductArtifact(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        ProductArtifactStore store = productArtifactStore(request);
        AppProtocol.ProductArtifactDeleteParams params =
                ProtocolJson.params(request, AppProtocol.ProductArtifactDeleteParams.class);
        AppProtocol.ProductArtifactDeleteResult result =
                Objects.requireNonNull(store.delete(params), "ProductArtifactStore returned null deletion receipt");
        if (!result.uri().equals(params.uri())) {
            throw new IllegalStateException("ProductArtifactStore returned a mismatched deletion receipt");
        }
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private ProductArtifactStore productArtifactStore(ProtocolJson.Request request) {
        return productArtifactStore.orElseThrow(() -> failure(request, -32004,
                AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                "The host does not advertise Product artifact ingress"));
    }

    private Dispatch workspaceReferences(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(WORKSPACE_REFERENCES)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise workspace-reference search");
        }
        AppProtocol.WorkspaceReferenceSearchParams params =
                ProtocolJson.params(request, AppProtocol.WorkspaceReferenceSearchParams.class);
        AppProtocol.WorkspaceReferenceSearchResult result = Objects.requireNonNull(host.searchWorkspaceReferences(
                        params), "CodeProductHost returned null workspace references");
        if (!result.query().equals(params.query()) || result.candidates().size() > params.limit()
                || result.candidates().stream().anyMatch(candidate -> !params.kinds().contains(candidate.kind()))) {
            throw new IllegalStateException("CodeProductHost returned mismatched workspace references");
        }
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private Dispatch workspaceReferenceSearchSession(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(WORKSPACE_REFERENCES)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise workspace-reference search");
        }
        AppProtocol.WorkspaceReferenceSearchSessionParams params =
                ProtocolJson.params(request, AppProtocol.WorkspaceReferenceSearchSessionParams.class);
        AppProtocol.WorkspaceReferenceSearchResult result = Objects.requireNonNull(host.searchWorkspaceReferences(
                        params), "CodeProductHost returned null workspace references");
        if (!result.query().equals(params.query()) || result.candidates().size() > params.limit()
                || result.candidates().stream().anyMatch(candidate -> !params.kinds().contains(candidate.kind()))) {
            throw new IllegalStateException("CodeProductHost returned mismatched workspace references");
        }
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private Dispatch stopWorkspaceReferenceSearchSession(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(WORKSPACE_REFERENCES)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise workspace-reference search");
        }
        AppProtocol.WorkspaceReferenceSearchSessionStopParams params =
                ProtocolJson.params(request, AppProtocol.WorkspaceReferenceSearchSessionStopParams.class);
        AppProtocol.WorkspaceReferenceSearchSessionStopResult result = Objects.requireNonNull(host.stopWorkspaceReferenceSearch(
                        params), "CodeProductHost returned null workspace reference search release receipt");
        if (!result.searchSessionId().equals(params.searchSessionId())) {
            throw new IllegalStateException("CodeProductHost returned a mismatched search release receipt");
        }
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private Dispatch workspaceFilePreview(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(WORKSPACE_FILE_PREVIEW)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise workspace file preview");
        }
        AppProtocol.WorkspaceFilePreviewResult result = WorkspaceFilePreviewRequests.handle(request, host);
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private Dispatch terminal(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        return new Dispatch(terminals.handle(request), () -> {});
    }

    private Dispatch skillCatalog(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(AGENT_SKILLS)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise Agent Skill discovery");
        }
        AppProtocol.SkillCatalogSearchParams params =
                ProtocolJson.params(request, AppProtocol.SkillCatalogSearchParams.class);
        AppProtocol.SkillCatalogSearchResult result =
                Objects.requireNonNull(host.searchAgentSkills(params),
                        "CodeProductHost returned null Agent Skill catalog");
        if (!result.query().equals(params.query()) || result.candidates().size() > params.limit()) {
            throw new IllegalStateException("CodeProductHost returned mismatched Agent Skill candidates");
        }
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private static AppProtocol.SessionSummary sessionSummary(CodeSessionSummary summary) {
        return new AppProtocol.SessionSummary(summary.sessionId().value(), summary.title(),
                summary.updatedAt().toString(), summary.messageCount(), summary.provider(), summary.model(),
                summary.reasoningEffort(), summary.maxOutputTokens(),
                AppProtocol.SessionCompletion.valueOf(summary.completion().name()),
                AppProtocol.SessionContinuation.valueOf(summary.continuation().name()),
                summary.forkedFromSessionId().map(SessionId::value).orElse(""), summary.forkedFromVersion(),
                AppProtocol.ProductTaskOutcome.valueOf(summary.taskOutcome().name()),
                AppProtocol.ExecutionEnvironmentKind.valueOf(summary.executionEnvironment().name()));
    }

    private static AppProtocol.ProjectSummary projectSummary(CodeProjectSummary summary) {
        return new AppProtocol.ProjectSummary(summary.workspacePath(), summary.name(), summary.updatedAt().toString(),
                summary.sessions().stream().map(AppServerRuntime::sessionSummary).toList());
    }

    private Dispatch sessionLineage(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(SESSION_LINEAGE)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise session-lineage capability");
        }
        AppProtocol.SessionLineageParams params = ProtocolJson.params(request, AppProtocol.SessionLineageParams.class);
        SessionId selected = SessionId.of(params.sessionId());
        Optional<CodeSessionLineage> lineage = host.sessionLineage(selected, params.limit());
        AppProtocol.SessionLineageResult result = lineage
            .map(value -> {
                if (!value.selectedSessionId().equals(selected) || value.sessions().size() > params.limit()) {
                    throw new IllegalStateException("CodeProductHost returned an invalid Session family");
                }
                return new AppProtocol.SessionLineageResult(true, selected.value(), value.rootSessionId().value(),
                        value.totalSessions(), value.truncated(),
                        value.sessions().stream().map(AppServerRuntime::sessionSummary).toList());
            })
            .orElseGet(() -> new AppProtocol.SessionLineageResult(false, selected.value(), "", 0, false, List.of()));
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private Dispatch forkSession(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(SESSION_FORK)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise session-fork capability");
        }
        AppProtocol.SessionForkParams params = ProtocolJson.params(request, AppProtocol.SessionForkParams.class);
        requireInactiveSession(request, params.sourceSessionId(), "forked");
        if (params.modelProfile() == AppProtocol.SessionForkModelProfile.CURRENT
                && !hostCapabilities.contains(SESSION_MODEL_PROFILE_FORK)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise current-model-profile session-fork capability");
        }
        if (params.sourceVersion() != -1 && !hostCapabilities.contains(SESSION_HISTORICAL_FORK)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise historical session-fork capability");
        }
        CodeSessionFork fork = host.forkSession(SessionId.of(params.sourceSessionId()),
                SessionId.of(params.targetSessionId()), params.sourceVersion(),
                CodeSessionForkModelProfile.valueOf(params.modelProfile().name()));
        if (!fork.sourceSessionId().value().equals(params.sourceSessionId())
                || !fork.targetSessionId().value().equals(params.targetSessionId())) {
            throw new IllegalStateException("CodeProductHost returned mismatched session lineage");
        }
        if (params.sourceVersion() != -1 && fork.sourceVersion() != params.sourceVersion()) {
            throw new IllegalStateException("CodeProductHost returned a different historical version");
        }
        return new Dispatch(ProtocolJson.result(request.id(),
                new AppProtocol.SessionForkResult(fork.sourceSessionId().value(), fork.targetSessionId().value(),
                        fork.sourceVersion(), fork.provider(), fork.model(), fork.reasoningEffort(),
                        fork.maxOutputTokens(), fork.createdAt().toString())), () -> {});
    }

    private Dispatch recoverSession(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(SESSION_RECOVERY)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise session-recovery capability");
        }
        AppProtocol.SessionRecoverParams params = ProtocolJson.params(request, AppProtocol.SessionRecoverParams.class);
        requireInactiveSession(request, params.sourceSessionId(), "recovered");
        if (params.modelProfile() == AppProtocol.SessionForkModelProfile.CURRENT
                && !hostCapabilities.contains(SESSION_MODEL_PROFILE_FORK)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise current-model-profile session-fork capability");
        }
        CodeSessionFork fork = host.recoverSession(SessionId.of(params.sourceSessionId()),
                SessionId.of(params.targetSessionId()),
                CodeSessionForkModelProfile.valueOf(params.modelProfile().name()));
        if (!fork.sourceSessionId().value().equals(params.sourceSessionId())
                || !fork.targetSessionId().value().equals(params.targetSessionId())) {
            throw new IllegalStateException("CodeProductHost returned mismatched recovery lineage");
        }
        return new Dispatch(ProtocolJson.result(request.id(),
                new AppProtocol.SessionForkResult(fork.sourceSessionId().value(), fork.targetSessionId().value(),
                        fork.sourceVersion(), fork.provider(), fork.model(), fork.reasoningEffort(),
                        fork.maxOutputTokens(), fork.createdAt().toString())), () -> {});
    }

    private Dispatch sessionTranscript(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(SESSION_TRANSCRIPT)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise session-transcript capability");
        }
        AppProtocol.SessionTranscriptParams params =
                ProtocolJson.params(request, AppProtocol.SessionTranscriptParams.class);
        return transcriptDispatch(request, sessionTranscriptResult(params), page -> page);
    }

    private Dispatch sessionOpen(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(SESSION_TRANSCRIPT) || !hostCapabilities.contains(SESSION_RUN_EVIDENCE)
                || sessionInputInbox.isEmpty() || taskBriefStore.isEmpty()) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host cannot provide the complete first-screen Session projection");
        }
        AppProtocol.SessionOpenParams params = ProtocolJson.params(request, AppProtocol.SessionOpenParams.class);
        AppProtocol.SessionTranscriptResult transcript = sessionTranscriptResult(
                new AppProtocol.SessionTranscriptParams(params.sessionId(), -1, 0, params.maxTranscriptItems()));
        AppProtocol.SessionInputListResult inputs =
                sessionInputListResult(request, new AppProtocol.SessionInputListParams(params.sessionId()));
        AppProtocol.TaskBriefReadResult brief =
                taskBriefResult(request, new AppProtocol.TaskBriefReadParams(params.sessionId()));
        AppProtocol.SessionRunEvidenceResult evidence = transcript.found()
                ? sessionRunEvidenceResult(request,
                        new AppProtocol.SessionRunEvidenceParams(params.sessionId(), transcript.snapshotVersion(), 0,
                                params.maxEvidenceItems()))
                : new AppProtocol.SessionRunEvidenceResult(params.sessionId(), false, 0, 0, List.of(), false, 0);
        AppProtocol.TaskCriterionEvidenceResult criterionEvidence =
                CodeRunEvidenceProjection.criterionEvidence(brief, evidence);
        return transcriptDispatch(request, transcript, page -> new AppProtocol.SessionOpenResult(params.sessionId(),
                page, inputs, brief, criterionEvidence, evidence));
    }


    private Dispatch transcriptDispatch(ProtocolJson.Request request, AppProtocol.SessionTranscriptResult original,
            java.util.function.Function<AppProtocol.SessionTranscriptResult, Object> envelope) {
        try {
            return new Dispatch(ProtocolJson.result(request.id(), envelope.apply(original)), () -> {});
        } catch (ProtocolJson.ProtocolFailure oversized) {
            if (oversized.reason() != AppProtocol.AppErrorReason.FRAME_TOO_LARGE) {
                throw oversized;
            }
        }
        // The Host page is already frozen. Trim only its oldest visible items;
        // every attempt uses the real final envelope and the bounded wire codec.
        int lower = 1;
        int upper = original.items().size() - 1;
        byte[] accepted = null;
        while (lower <= upper) {
            int count = lower + (upper - lower) / 2;
            List<AppProtocol.SessionTranscriptItem> items =
                    original.items().subList(original.items().size() - count, original.items().size());
            AppProtocol.SessionTranscriptResult page = new AppProtocol.SessionTranscriptResult(original.sessionId(),
                    original.found(), original.snapshotVersion(), original.beforeSequence(), items, true,
                    items.get(0).sequence());
            try {
                byte[] frame = ProtocolJson.result(request.id(), envelope.apply(page));
                accepted = frame;
                lower = count + 1;
            } catch (ProtocolJson.ProtocolFailure oversized) {
                if (oversized.reason() != AppProtocol.AppErrorReason.FRAME_TOO_LARGE) {
                    throw oversized;
                }
                upper = count - 1;
            }
        }
        if (accepted == null) {
            // An empty continued page would strand the cursor. Fixed first-screen
            // facts and an indivisible item must instead fail with this request's identity.
            throw failure(request, -32004, AppProtocol.AppErrorReason.REQUEST_CAPACITY,
                    "Required Session response fields exceed the frame limit");
        }
        return new Dispatch(accepted, () -> {});
    }

    private AppProtocol.SessionTranscriptResult sessionTranscriptResult(AppProtocol.SessionTranscriptParams params) {
        SessionId sessionId = SessionId.of(params.sessionId());
        Optional<CodeSessionTranscriptPage> page =
                host.sessionTranscript(sessionId, params.snapshotVersion(), params.beforeSequence(), params.maxItems());
        AppProtocol.SessionTranscriptResult result;
        if (page.isEmpty()) {
            result = new AppProtocol.SessionTranscriptResult(params.sessionId(), false, 0, 0, List.of(), false, 0);
        } else {
            CodeSessionTranscriptPage found = page.orElseThrow();
            if (!found.sessionId().equals(sessionId) || found.items().size() > params.maxItems()
                    || (params.snapshotVersion() == -1
                    ? found.beforeSequence() != found.snapshotVersion() + 1
                    : found.snapshotVersion() != params.snapshotVersion()
                    || found.beforeSequence() != params.beforeSequence())) {
                throw new IllegalStateException("CodeProductHost returned a mismatched transcript page");
            }
            List<AppProtocol.SessionTranscriptItem> items = found
                .items()
                .stream()
                .map(item -> new AppProtocol.SessionTranscriptItem(item.sequence(), item.runId().value(),
                        item.messageId().value(), AppProtocol.SessionTranscriptRole.valueOf(item.role().name()),
                        item.content(), item.contentTruncated(), item.unsafeCharactersReplaced(),
                        item
                            .promptReferences()
                            .stream()
                            .map(value -> new AppProtocol.SessionTranscriptPromptReference(value.type(), value.label()))
                            .toList(),
                        item
                            .promptAttachments()
                            .stream()
                            .map(value -> new AppProtocol.SessionTranscriptPromptAttachment(value.kind(), value.label(),
                                    value.mediaType(), value.bytes()))
                            .toList(), item.structuredInputTruncated(),
                        item
                            .toolCalls()
                            .stream()
                            .map(call -> new AppProtocol.SessionTranscriptToolCall(call.toolCallId().value(),
                                    call.toolName(), call.argumentsJson(), call.argumentsTruncated()))
                            .toList(), item.toolCallsTruncated(), item.inResponseTo(), item.toolName(),
                        item.toolOutcome(), item.toolErrorCode(), item.createdAt().toString()))
                .toList();
            result = new AppProtocol.SessionTranscriptResult(found.sessionId().value(), true, found.snapshotVersion(),
                    found.beforeSequence(), items, found.hasMore(), found.nextBeforeSequence());
        }
        return result;
    }

    private Dispatch sessionInputs(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        AppProtocol.SessionInputListParams params =
                ProtocolJson.params(request, AppProtocol.SessionInputListParams.class);
        return new Dispatch(ProtocolJson.result(request.id(), sessionInputListResult(request, params)), () -> {});
    }

    private AppProtocol.SessionInputListResult sessionInputListResult(ProtocolJson.Request request,
            AppProtocol.SessionInputListParams params) {
        var inbox = sessionInputInbox.orElseThrow(() -> failure(request, -32004,
                AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                "The host does not advertise retained Session inputs"));
        SessionId sessionId = SessionId.of(params.sessionId());
        List<SessionInputItem> actionable = inbox
            .snapshot(sessionId)
            .stream()
            .filter(item -> item.status().active() || item.status() == SessionInputStatus.NOT_APPLIED)
            .toList();
        if (actionable.size() > AppProtocolLimits.MAX_SESSION_INPUT_ITEMS) {
            throw new IllegalStateException("Session input inbox exceeded the protocol bound");
        }
        List<AppProtocol.SessionInputItem> items =
                actionable
            .stream()
            .map(item -> projectSessionInput(sessionId, item))
            .toList();
        return new AppProtocol.SessionInputListResult(params.sessionId(), items);
    }

    private Dispatch readSessionInput(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        requireSessionInputCapability(request);
        AppProtocol.SessionInputReadParams params =
                ProtocolJson.params(request, AppProtocol.SessionInputReadParams.class);
        CodeSessionInputPrompt retained;
        try {
            retained = host
                .sessionInputPrompt(SessionId.of(params.sessionId()), MessageId.of(params.inputId()))
                .orElseThrow(() -> failure(request, -32003, AppProtocol.AppErrorReason.SESSION_INPUT_NOT_FOUND,
                        "The retained Session input is no longer available"));
        } catch (CodeSessionInputPrompt.UnsupportedProjectionException unsupported) {
            throw failure(request, -32002, AppProtocol.AppErrorReason.INVALID_STATE,
                    "The retained input is not available as an editable Product prompt");
        }
        return new Dispatch(ProtocolJson.result(request.id(),
                new AppProtocol.SessionInputReadResult(params.sessionId(), params.inputId(),
                        retained.structurePreserved(), retained.prompt())), () -> {});
    }

    private Dispatch replaceSessionInput(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        requireSessionInputCapability(request);
        AppProtocol.SessionInputReplaceParams params =
                ProtocolJson.params(request, AppProtocol.SessionInputReplaceParams.class);
        var result = host.replaceSessionInput(SessionId.of(params.sessionId()), MessageId.of(params.inputId()),
                params.expectedRevision(), params.prompt());
        return sessionInputMutationResult(request, params.sessionId(), params.inputId(), result);
    }

    private Dispatch mutateSessionInput(ProtocolJson.Request request, boolean promote) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        requireSessionInputCapability(request);
        AppProtocol.SessionInputMutationParams params =
                ProtocolJson.params(request, AppProtocol.SessionInputMutationParams.class);
        var result = promote
                ? host.promoteSessionInput(SessionId.of(params.sessionId()), MessageId.of(params.inputId()),
                        params.expectedRevision())
                : host.discardSessionInput(SessionId.of(params.sessionId()), MessageId.of(params.inputId()),
                        params.expectedRevision());
        return sessionInputMutationResult(request, params.sessionId(), params.inputId(), result);
    }

    private void requireSessionInputCapability(ProtocolJson.Request request) {
        if (sessionInputInbox.isEmpty()) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise retained Session inputs");
        }
    }

    private Dispatch sessionInputMutationResult(ProtocolJson.Request request, String sessionId, String inputId,
            SessionInputMutationResult result) {
        SessionId exactSessionId = SessionId.of(sessionId);
        List<AppProtocol.SessionInputItem> current =
                result
            .item()
            .map(item -> projectSessionInput(exactSessionId, item))
            .map(List::of)
            .orElseGet(List::of);
        return new Dispatch(ProtocolJson.result(request.id(),
                new AppProtocol.SessionInputMutationResult(sessionId, inputId,
                        AppProtocol.SessionInputMutationOutcome.valueOf(result.outcome().name()), current)), () -> {});
    }

    private AppProtocol.SessionInputItem projectSessionInput(SessionId sessionId, SessionInputItem item) {
        Optional<CodeSessionInputPrompt> prompt;
        try {
            prompt = host.sessionInputPrompt(sessionId, item.message().id());
        } catch (CodeSessionInputPrompt.UnsupportedProjectionException unsupported) {
            prompt = Optional.empty();
        }
        String displayText = prompt
            .map(CodeSessionInputPrompt::prompt)
            .map(AppServerRuntime::taskBriefObjective)
            .orElseGet(item.message()::requireTextOnly);
        InputPreview preview = InputPreview.from(displayText.isEmpty() ? "[No visible text]" : displayText);
        return new AppProtocol.SessionInputItem(item.message().id().value(), item.targetRunId().value(),
                AppProtocol.SessionInputPlacement.valueOf(item.placement().name()),
                AppProtocol.SessionInputStatus.valueOf(item.status().name()), item.revision(), preview.text(),
                preview.truncated(), preview.unsafeCharactersReplaced(), item.createdAt().toString(),
                item.updatedAt().toString());
    }

    private Dispatch start(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        AppProtocol.RunStartParams params = ProtocolJson.params(request, AppProtocol.RunStartParams.class);
        Optional<SessionId> session =
                params.sessionId().isEmpty() ? Optional.empty() : Optional.of(SessionId.of(params.sessionId()));
        CodeRunIntent intent = CodeRunIntent.valueOf(params.intent().name());
        CodeApprovalPolicy approvalPolicy = CodeApprovalPolicy.valueOf(params.approvalPolicy().name());
        CodeCollaborationMode collaborationMode = CodeCollaborationMode.valueOf(params
            .collaborationMode()
            .name());
        if (intent != CodeRunIntent.NORMAL && session.isEmpty()) {
            throw new IllegalStateException("Recovery admission requires an existing Session");
        }
        if (collaborationMode == CodeCollaborationMode.PLAN
                && !hostCapabilities.contains(PLAN_RUNS)) {
            throw failure(request, -32602, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The Product Host does not advertise read-only planning runs");
        }
        MessageId inputId = MessageId.of(params.inputId());
        Optional<CodeSessionInputOccurrence> committed =
                session.flatMap(value -> host.committedSessionInput(value, inputId));
        if (committed.isPresent()) {
            CodeSessionInputOccurrence occurrence = committed.orElseThrow();
            if (!canonicalTaskAdmissionDigest(params)
                .equals(occurrence.message().metadata().get(TASK_ADMISSION_DIGEST))) {
                throw failure(request, -32602, AppProtocol.AppErrorReason.TASK_INPUT_ID_REUSED,
                        "The task input identity is already bound to different canonical content");
            }
            return new Dispatch(ProtocolJson.result(request.id(),
                    new AppProtocol.RunStartedResult(occurrence.runId().value(), inputId.value(),
                            AppProtocol.RunStartOutcome.ALREADY_COMMITTED)), () -> {});
        }
        requireRunAdmissionCapacity(request, params.sessionId());
        host.requireRunApprovalPolicy(approvalPolicy);
        CodePromptResolution prompt = Objects.requireNonNull(host.resolvePrompt(params.prompt(), params.sessionId(),
                        intent), "CodeProductHost returned no prompt resolution");
        AgentMessage message = initialUserMessage(prompt, inputId, params);
        session.ifPresent(value -> host.prepareSession(value, intent, params.modelProfileId()));
        session.ifPresent(value -> taskBriefStore.ifPresent(store -> store.ensure(value.value(),
                taskBriefObjective(params.prompt()))));
        evictTerminalRuns();
        ApprovalBroker broker =
                new ApprovalBroker(negotiated.approvalRequests(), sessionApprovalGrants, params.sessionId());
        QuestionBroker questionBroker = new QuestionBroker(negotiated.questionRequests()
                && hostCapabilities.contains(QUESTION_INTERACTIONS), Clock.systemUTC());
        CodeTask opened = null;
        AppServerRunContext context = null;
        try {
            requireRunContextAdmission(request);
            opened = Objects.requireNonNull(host.open(
                            new CodeTaskRequest(broker, questionBroker, session, intent, approvalPolicy,
                                    collaborationMode)), "CodeProductHost returned null");
            requireRunContextAdmission(request);
            AgentRequest agentRequest = new AgentRequest(List.of(message), params.metadata(),
                    Objects.requireNonNull(host.runLimits(), "CodeProductHost returned null run limits"));
            // runLimits is Host I/O as well; the last check must follow it before claiming start.
            requireRunContextAdmission(request);
            CodeAgentRun admitted = Objects.requireNonNull(opened.start(agentRequest), "Code service returned no run");
            RunEventProjector current = new RunEventProjector(admitted, params.sessionId(), negotiated.assistantDeltas(),
                    broker, questionBroker, host::recordApprovalReceipt, Objects.requireNonNull(writer, "writer"),
                    message.id(), ignored -> markTerminal(admitted.id().value()), opened::providerUsageDetails,
                    opened.runPresentationDetails());
            context = new AppServerRunContext(params.sessionId(), intent, opened, broker, questionBroker, admitted,
                    current);
            boolean registered;
            synchronized (runs) {
                registered = !runContextsClosing && !shutdown.requested() && !disconnected;
                if (registered && runs.putIfAbsent(admitted.id().value(), context) != null) {
                    throw new IllegalStateException("Code service reused a process-local Run identity");
                }
            }
            if (!registered) {
                // The late context retains ownership until the original ACK/termination permits retirement.
                // Return directly so the catch block cannot close the raw task a second time.
                retireLateContext(context);
                return new Dispatch(ProtocolJson.error(request.id(), -32002, AppProtocol.AppErrorReason.INVALID_STATE,
                        "Runtime closed before the started task could be published"), () -> {});
            }
            admittedRuns++;
            return new Dispatch(ProtocolJson.result(request.id(),
                            new AppProtocol.RunStartedResult(admitted.id().value(), message.id().value(),
                                    AppProtocol.RunStartOutcome.STARTED)), current::start);
        } catch (RuntimeException | Error failure) {
            try {
                if (context != null) {
                    // Context close is idempotent, including a concurrent shutdown after successful registration.
                    closeContext(context);
                } else if (opened != null) {
                    // Ownership already left the Host, even when no Run or projection could be published.
                    closeUnattachedTask(opened, broker, questionBroker);
                } else {
                    broker.close();
                    questionBroker.close();
                }
            } catch (RuntimeException | Error cleanupFailure) {
                if (failure != cleanupFailure) failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private void requireRunContextAdmission(ProtocolJson.Request request) {
        synchronized (runs) {
            if (runContextsClosing || shutdown.requested() || disconnected) {
                throw failure(request, -32002, AppProtocol.AppErrorReason.INVALID_STATE, "Runtime is shutting down");
            }
        }
    }

    private void retireLateContext(AppServerRunContext context) {
        // Construct outside the Run registry lock: an already-open gate may invoke this immediately.
        trackCleanup(runRetirementReady.thenCompose(
                ignored -> context.retire("Protocol closed before task publication")));
    }

    private void closeUnattachedTask(CodeTask task, ApprovalBroker approvals, QuestionBroker questions) {
        trackCleanup(retirementPermitted().thenCompose(
                ignored -> AppServerRunContext.closeUnattachedTask(task, approvals, questions)));
    }

    private CompletionStage<Void> retirementPermitted() {
        synchronized (runs) {
            return runContextsClosing || shutdown.requested() || disconnected
                    ? runRetirementReady : CompletableFuture.completedFuture(null);
        }
    }

    private Dispatch cancel(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        AppProtocol.RunCancelParams params = ProtocolJson.params(request, AppProtocol.RunCancelParams.class);
        AppServerRunContext context = requireActiveRun(request, params.runId());
        ControlResult result = join(context.run().cancel(params.reason()));
        return result(request.id(), result);
    }

    private Dispatch steer(ProtocolJson.Request request, boolean followUp) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        AppProtocol.RunTextControlParams params = ProtocolJson.params(request, AppProtocol.RunTextControlParams.class);
        AppServerRunContext context = requireActiveRun(request, params.runId());
        String sessionId = context.sessionId();
        MessageId inputId = MessageId.of(params.inputId());
        Optional<SessionInputInbox> sessionInputs = sessionId.isEmpty() ? Optional.empty() : sessionInputInbox;
        if (sessionInputs.isPresent()) {
            Optional<CodeSessionInputBinding> existing = host.sessionInputBinding(SessionId.of(sessionId), inputId);
            if (existing.isPresent()) {
                CodeSessionInputBinding binding = existing.orElseThrow();
                SessionInputItem retained = binding.item();
                if (!retained.message().id().equals(inputId) || !retained.sessionId().value().equals(sessionId)) {
                    throw new IllegalStateException("CodeProductHost returned a mismatched Session input");
                }
                if (!retained.targetRunId().equals(RunId.of(params.runId()))
                        || !matchesControlPrompt(binding, context, inputId, params.prompt())) {
                    throw failure(request, -32602, AppProtocol.AppErrorReason.SESSION_INPUT_ID_REUSED,
                            "The input identity is already bound to different content or Run");
                }
                return new Dispatch(ProtocolJson.result(request.id(),
                        new AppProtocol.RunInputReceipt(true, "Input was already accepted", inputId.value(),
                                retained.placement() == SessionInputPlacement.FOLLOW_UP
                                ? AppProtocol.RunInputPlacement.FOLLOW_UP
                                : AppProtocol.RunInputPlacement.STEERING)), () -> {});
            }
        }
        AgentMessage message = resolveControlMessage(context, inputId, params.prompt());
        boolean prepared = false;
        if (sessionInputs.isPresent()) {
            host.prepareSessionInputPrompt(SessionId.of(sessionId), RunId.of(params.runId()), message.id(),
                    params.prompt());
            prepared = true;
        }
        ControlResult result;
        try {
            result = join(followUp ? context.run().followUp(message) : context.run().steer(message));
            if (prepared && !result.accepted()) {
                host.abandonPreparedSessionInputPrompt(SessionId.of(sessionId), message.id());
            }
        } catch (RuntimeException failure) {
            if (prepared) {
                host.abandonPreparedSessionInputPrompt(SessionId.of(sessionId), message.id());
            }
            throw failure;
        }
        return new Dispatch(ProtocolJson.result(request.id(),
                new AppProtocol.RunInputReceipt(result.accepted(), result.reason(), message.id().value(),
                        followUp ? AppProtocol.RunInputPlacement.FOLLOW_UP : AppProtocol.RunInputPlacement.STEERING)), () -> {});
    }

    private boolean matchesControlPrompt(CodeSessionInputBinding binding, AppServerRunContext context,
            MessageId inputId, AppProtocol.ProductPromptSubmission prompt) {
        return binding.prompt().map(prompt::equals)
            .orElseGet(() -> binding.item().message().equals(resolveControlMessage(context, inputId, prompt)));
    }

    private AgentMessage resolveControlMessage(AppServerRunContext context, MessageId inputId,
            AppProtocol.ProductPromptSubmission prompt) {
        CodePromptResolution resolution = Objects.requireNonNull(host.resolvePrompt(prompt, context.sessionId(),
                context.intent()), "CodeProductHost returned no prompt resolution");
        return userMessage(resolution, inputId, prompt);
    }

    private static AgentMessage userMessage(CodePromptResolution prompt, MessageId messageId,
            AppProtocol.ProductPromptSubmission submittedPrompt) {
        Map<String, String> metadata = new LinkedHashMap<>(prompt.messageMetadata());
        String displayPreview = taskBriefObjective(submittedPrompt);
        int codePoints = displayPreview.codePointCount(0, displayPreview.length());
        if (codePoints > 1_024) {
            displayPreview = displayPreview.substring(0, displayPreview.offsetByCodePoints(0, 1_024));
        }
        metadata.put(CONTROL_DISPLAY_PREVIEW_METADATA, displayPreview);
        return AgentMessage
            .builder(Objects.requireNonNull(messageId, "messageId"), MessageRole.USER)
            .text(prompt.text())
            .metadata(metadata)
            .build();
    }

    private static String taskBriefObjective(AppProtocol.ProductPromptSubmission prompt) {
        StringBuilder objective = new StringBuilder();
        for (AppProtocol.ProductPromptPart part : prompt.parts()) {
            if (part.kind() == AppProtocol.ProductPromptPartKind.TEXT) {
                objective.append(part.text());
            } else {
                objective.append('[').append(part.referenceLabel()).append(']');
            }
        }
        for (AppProtocol.ProductPromptAttachment attachment : prompt.attachments()) {
            objective.append(" [").append(attachment.label()).append(']');
        }
        String collapsed = objective.toString().replaceAll("\\s+", " ").trim();
        if (collapsed.length() <= 8_192) {
            return collapsed;
        }
        int end = 8_191;
        if (Character.isHighSurrogate(collapsed.charAt(end - 1)) && Character.isLowSurrogate(collapsed.charAt(end))) {
            end--;
        }
        return collapsed.substring(0, end) + "…";
    }

    public static AgentMessage initialUserMessage(CodePromptResolution prompt, MessageId messageId,
            AppProtocol.RunStartParams params) {
        Objects.requireNonNull(prompt, "prompt");
        Objects.requireNonNull(params, "params");
        Map<String, String> metadata = new LinkedHashMap<>(prompt.messageMetadata());
        putReservedMetadata(metadata, RUN_INTENT_METADATA, params.intent().name());
        putReservedMetadata(metadata, TASK_MODEL_PROFILE_METADATA, params.modelProfileId());
        putReservedMetadata(metadata, TASK_REQUEST_METADATA_DIGEST, canonicalMetadataDigest(params.metadata()));
        putReservedMetadata(metadata, TASK_ADMISSION_DIGEST, canonicalTaskAdmissionDigest(params));
        if (params.intent() == AppProtocol.RunIntent.RECOVERY
                && "safe-recovery".equals(params.metadata().get("transition"))) {
            putReservedMetadata(metadata, AppProtocol.AUTOMATIC_RECOVERY_CONTROL_METADATA, "true");
        }
        return AgentMessage
            .builder(Objects.requireNonNull(messageId, "messageId"), MessageRole.USER)
            .text(prompt.text())
            .metadata(metadata)
            .build();
    }

    private static void putReservedMetadata(Map<String, String> metadata, String key, String value) {
        if (metadata.putIfAbsent(key, value) != null) {
            throw new IllegalStateException("Prompt resolution used reserved task metadata: " + key);
        }
    }

    private Dispatch approve(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        AppProtocol.ApprovalRespondParams params = ProtocolJson.params(request, AppProtocol.ApprovalRespondParams.class);
        AppServerRunContext context = contextWithPendingApproval(request, params.approvalId());
        ApprovalBroker current = context.approvals();
        ApprovalBroker.Decision decision = current.claim(params);
        RunEventProjector currentProjection = context.projection();
        return new Dispatch(ProtocolJson.result(request.id(),
                new AppProtocol.Acknowledgement(true,
                        switch (params.scope()) {
                            case SESSION -> "Approval decision and Runtime Session grant accepted for delivery";
                            case PROJECT -> "Approval decision and canonical-workspace project grant accepted for "
                            + "delivery";
                            case ONCE -> "Approval decision accepted for delivery";
                        })), () -> currentProjection.approvalResolved(decision));
    }

    private Dispatch answerQuestion(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        AppProtocol.QuestionAnswerParams params = ProtocolJson.params(request, AppProtocol.QuestionAnswerParams.class);
        AppServerRunContext context = contextWithPendingQuestion(request, params.interactionId());
        QuestionBroker current = context.questions();
        QuestionBroker.Decision decision = current.claim(params);
        RunEventProjector currentProjection = context.projection();
        return new Dispatch(ProtocolJson.result(request.id(),
                new AppProtocol.Acknowledgement(true, "Question answer accepted for delivery")), () -> currentProjection.questionAnswered(
                decision));
    }

    private Dispatch approvalGrants(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        AppProtocol.ApprovalGrantListParams params =
                ProtocolJson.params(request, AppProtocol.ApprovalGrantListParams.class);
        List<AppProtocol.ApprovalGrantSummary> grants = sessionApprovalGrants
            .list(params.sessionId())
            .stream()
            .map(grant -> new AppProtocol.ApprovalGrantSummary(grant.scopeId(),
                    AppProtocol.ApprovalGrantKind.valueOf(grant.kind()), grant.label(), grant.actor(),
                    grant.grantedAt().toString(), AppProtocol.ApprovalGrantLifetime.valueOf(grant.lifetime().name())))
            .toList();
        return new Dispatch(ProtocolJson.result(request.id(),
                new AppProtocol.ApprovalGrantListResult(params.sessionId(), grants)), () -> {});
    }

    private Dispatch revokeApprovalGrant(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        AppProtocol.ApprovalGrantRevokeParams params =
                ProtocolJson.params(request, AppProtocol.ApprovalGrantRevokeParams.class);
        boolean revoked = sessionApprovalGrants.revoke(params.sessionId(), params.scopeId());
        return new Dispatch(ProtocolJson.result(request.id(),
                new AppProtocol.ApprovalGrantRevokeResult(params.sessionId(), params.scopeId(), revoked)), () -> {});
    }

    private Dispatch artifact(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!negotiated.artifactRanges()) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "Artifact range reads were not negotiated");
        }
        AppProtocol.ArtifactReadParams params = ProtocolJson.params(request, AppProtocol.ArtifactReadParams.class);
        AppServerRunContext advertised = contextAdvertising(params.uri());
        RunEventProjector currentProjection = advertised == null ? null : advertised.projection();
        CodeArtifactPage page;
        if (currentProjection != null && currentProjection.advertises(params.uri())
                && restoredArtifact(params.uri()) == null) {
            page = Objects
                .requireNonNull(advertised.task(), "Task is not available")
                .service()
                .readArtifact(params.uri(), params.offset(), params.maxBytes());
        } else {
            RestoredArtifact claim = restoredArtifact(params.uri());
            if (claim == null) {
                throw failure(request, -32003, AppProtocol.AppErrorReason.ARTIFACT_NOT_FOUND,
                        "Artifact was not advertised by current Session evidence");
            }
            page = host
                .sessionRunArtifact(claim.uri(), claim.digest(), claim.totalBytes(), params.offset(), params.maxBytes())
                .orElseThrow(() -> failure(request, -32003, AppProtocol.AppErrorReason.ARTIFACT_NOT_FOUND,
                        "Restart-safe artifact is no longer available"));
            if (!page.uri().equals(claim.uri()) || !page.digest().equals(claim.digest())
                    || page.totalBytes() != claim.totalBytes()) {
                throw new IllegalStateException("CodeProductHost returned mismatched run artifact evidence");
            }
        }
        AppProtocol.ArtifactPageResult result = artifactResult(page);
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private static AppProtocol.ArtifactPageResult artifactResult(CodeArtifactPage page) {
        return new AppProtocol.ArtifactPageResult(page.uri(), page.digest(), page.totalBytes(), page.offset(), "base64",
                Base64.getEncoder().encodeToString(page.bytes()), page.endOfArtifact());
    }

    private void requireRestoredArtifactCapacity(ProtocolJson.Request request, String sessionId, String uri) {
        Map<String, RestoredArtifact> sessionArtifacts = restoredArtifactsBySession.get(sessionId);
        if ((sessionArtifacts == null || !sessionArtifacts.containsKey(uri))
                && restoredArtifactsBySession.values().stream().mapToInt(Map::size).sum() >= MAX_RESTORED_ARTIFACT_CLAIMS) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.REQUEST_CAPACITY,
                    "Restart-safe artifact advertisement capacity is exhausted");
        }
    }

    private RestoredArtifact restoredArtifact(String uri) {
        RestoredArtifact found = null;
        for (Map<String, RestoredArtifact> sessionArtifacts : restoredArtifactsBySession.values()) {
            RestoredArtifact candidate = sessionArtifacts.get(uri);
            if (candidate == null) {
                continue;
            }
            if (found != null && !found.equals(candidate)) {
                throw new IllegalStateException("Restart-safe artifact identity conflicts across Sessions");
            }
            found = candidate;
        }
        return found;
    }

    private Dispatch sessionRunEvidence(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(SESSION_RUN_EVIDENCE)) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "The host does not advertise restart-safe run evidence");
        }
        AppProtocol.SessionRunEvidenceParams params =
                ProtocolJson.params(request, AppProtocol.SessionRunEvidenceParams.class);
        return new Dispatch(ProtocolJson.result(request.id(), sessionRunEvidenceResult(request, params)), () -> {});
    }

    private AppProtocol.SessionRunEvidenceResult sessionRunEvidenceResult(ProtocolJson.Request request,
            AppProtocol.SessionRunEvidenceParams params) {
        if (params.beforeVersion() == 0) {
            restoredArtifactsBySession.remove(params.sessionId());
        }
        SessionId sessionId = SessionId.of(params.sessionId());
        Optional<CodeSessionRunEvidencePage> page =
                host.sessionRunEvidence(sessionId, params.snapshotVersion(), params.beforeVersion(), params.maxItems());
        AppProtocol.SessionRunEvidenceResult result;
        if (page.isEmpty()) {
            result = new AppProtocol.SessionRunEvidenceResult(params.sessionId(), false, 0, 0, List.of(), false, 0);
        } else {
            CodeSessionRunEvidencePage found = page.orElseThrow();
            if (!found.sessionId().equals(sessionId) || found.items().size() > params.maxItems()
                    || (params.snapshotVersion() != -1 && found.snapshotVersion() != params.snapshotVersion())
                    || (params.beforeVersion() != 0 && found.beforeVersion() != params.beforeVersion())) {
                throw new IllegalStateException("CodeProductHost returned mismatched run evidence");
            }
            List<AppProtocol.SessionRunEvidence> items = found
                .items()
                .stream()
                .map(item -> new AppProtocol.SessionRunEvidence(item.sessionVersion(), item.runId().value(),
                        item.occurredAt().toString(),
                        AppProtocol.SessionRunTerminalType.valueOf(item.terminalType().name()), item.data()))
                .toList();
            for (AppProtocol.SessionRunEvidence item : items) {
                advertiseTerminalArtifacts(request, params.sessionId(), item.data());
            }
            result = new AppProtocol.SessionRunEvidenceResult(found.sessionId().value(), true, found.snapshotVersion(),
                    found.beforeVersion(), items, found.hasMore(), found.nextBeforeVersion());
        }
        return result;
    }

    private Dispatch sessionRunDiff(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!hostCapabilities.contains(SESSION_RUN_EVIDENCE) || !negotiated.workspaceDiffPages()) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "Restart-safe Session Diff pages were not negotiated");
        }
        AppProtocol.SessionRunDiffParams params = ProtocolJson.params(request, AppProtocol.SessionRunDiffParams.class);
        SessionId sessionId = SessionId.of(params.sessionId());
        RunId runId = RunId.of(params.runId());
        Optional<CodeSessionRunDiffPage> page =
                host.sessionRunDiff(sessionId, params.sessionVersion(), runId, params.cursor(), params.maxEntries());
        AppProtocol.SessionRunDiffResult result;
        if (page.isEmpty()) {
            result = new AppProtocol.SessionRunDiffResult(params.sessionId(), params.sessionVersion(), params.runId(),
                    false, params.cursor(), List.of(), -1, 0, false);
        } else {
            CodeSessionRunDiffPage found = page.orElseThrow();
            if (!found.sessionId().equals(sessionId) || found.sessionVersion() != params.sessionVersion()
                    || !found.runId().equals(runId) || found.cursor() != params.cursor()
                    || found.entries().size() > params.maxEntries()) {
                throw new IllegalStateException("CodeProductHost returned mismatched Session run Diff");
            }
            List<AppProtocol.DiffEntry> entries = found.entries().stream().map(AppServerRuntime::diffEntry).toList();
            for (CodeWorkspaceDiffEntry entry : found.entries()) {
                if (entry.patchAvailable()) {
                    advertiseArtifact(request, params.sessionId(),
                            new RestoredArtifact(entry.patchUri(), entry.patchDigest(), entry.patchBytes()));
                }
            }
            result = new AppProtocol.SessionRunDiffResult(found.sessionId().value(), found.sessionVersion(),
                    found.runId().value(), true, found.cursor(), entries, found.nextCursor(), found.totalEntries(),
                    found.truncated());
        }
        return new Dispatch(ProtocolJson.result(request.id(), result), () -> {});
    }

    private static AppProtocol.DiffEntry diffEntry(CodeWorkspaceDiffEntry entry) {
        return new AppProtocol.DiffEntry(entry.path(), entry.baselineDigest(), entry.currentDigest(), entry.additions(),
                entry.deletions(), entry.patchUri(), entry.patchDigest(), entry.patchBytes(), entry.patchAvailable(),
                entry.unavailableReasonCode(), entry.unavailableReason());
    }

    private void advertiseTerminalArtifacts(ProtocolJson.Request request, String sessionId, Map<String, Object> data) {
        Object rawArtifacts = data.get("artifacts");
        if (!(rawArtifacts instanceof List<?> artifacts)) {
            throw new IllegalStateException("Session run evidence omitted its artifact facts");
        }
        for (Object value : artifacts) {
            if (!(value instanceof Map<?, ?> raw) || !raw.keySet().equals(RESTORED_ARTIFACT_FIELDS)
                    || !(raw.get("uri") instanceof String uri) || !(raw.get("stream") instanceof String stream)
                    || !(raw.get("toolCallId") instanceof String toolCallId) || stream.isBlank()
                    || (!stream.equals("stdout") && !stream.equals("stderr") && !stream.equals("diff"))
                    || toolCallId.length() > 160 || (!stream.equals("diff") && toolCallId.isBlank())
                    || (stream.equals("diff") && !toolCallId.isEmpty()) || !(raw.get("digest") instanceof String digest)
                    || !(raw.get("sizeBytes") instanceof Number size) || !(raw.get("truncated") instanceof Boolean)
                    || !uri.matches("artifact://[a-f0-9]{32}") || !digest.matches("[a-f0-9]{64}") || !isExactLong(size)
                    || exactLong(size) < 0 || exactLong(size) > 16L * 1_024 * 1_024) {
                throw new IllegalStateException("Session run evidence contains malformed artifact facts");
            }
            advertiseArtifact(request, sessionId, new RestoredArtifact(uri, digest, exactLong(size)));
        }
    }

    private static boolean isExactLong(Number value) {
        if (value instanceof Float || value instanceof Double || value instanceof BigDecimal) {
            return false;
        }
        try {
            new BigDecimal(value.toString()).longValueExact();
            return true;
        } catch (ArithmeticException invalid) {
            return false;
        }
    }

    private static long exactLong(Number value) {
        return new BigDecimal(value.toString()).longValueExact();
    }

    private void advertiseArtifact(ProtocolJson.Request request, String sessionId, RestoredArtifact claim) {
        requireRestoredArtifactCapacity(request, sessionId, claim.uri());
        RestoredArtifact existing = restoredArtifact(claim.uri());
        if (existing != null && !existing.equals(claim)) {
            throw new IllegalStateException("Restart-safe artifact identity conflicts across Sessions");
        }
        RestoredArtifact previous = restoredArtifactsBySession
            .computeIfAbsent(sessionId, ignored -> new LinkedHashMap<>())
            .putIfAbsent(claim.uri(), claim);
        if (previous != null && !previous.equals(claim)) {
            throw new IllegalStateException("Restart-safe artifact identity conflicts across evidence");
        }
    }

    private Dispatch diff(ProtocolJson.Request request) {
        requireLifecycle(request, Lifecycle.INITIALIZED);
        if (!negotiated.workspaceDiffPages()) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    "Workspace diff pages were not negotiated");
        }
        AppProtocol.WorkspaceDiffParams params = ProtocolJson.params(request, AppProtocol.WorkspaceDiffParams.class);
        AppServerRunContext context = requireRun(request, params.runId());
        return new Dispatch(ProtocolJson.result(request.id(),
                RetainedRunDiffProjection.read(host, context, params, entry -> advertiseArtifact(request,
                        context.sessionId(),
                        new RestoredArtifact(entry.patchUri(), entry.patchDigest(), entry.patchBytes())))), () -> {});
    }

    public boolean shutdownIfIdle() throws IOException {
        AppRequestDispatcher dispatcher = requestDispatcher;
        if (dispatcher != null && dispatcher.hasPending()
                && (hasActiveProductWork() || !dispatcher.awaitWorkspaceRefresh(TimeUnit.SECONDS.toNanos(1)))) {
            return false;
        }
        boolean accepted = shutdown.ifIdle(() ->
                (requestDispatcher != null && requestDispatcher.hasPending()) || hasActiveProductWork(), input);
        if (accepted) wakeFrameReader();
        return accepted;
    }

    private boolean hasActiveProductWork() {
        if (terminals.hasActive()) return true;
        synchronized (runs) {
            return !runRestorations.isEmpty() || runs.values().stream().anyMatch(run -> !run.terminal());
        }
    }

    private Dispatch shutdown(ProtocolJson.Request request) {
        byte[] response = shutdown.request(request, lifecycle != Lifecycle.NEW && lifecycle != Lifecycle.SHUTDOWN);
        requestDispatcher.retire();
        return new Dispatch(response, () -> {
            try {
                runContexts().forEach(current -> current.disconnected("Runtime shutdown requested"));
            } finally {
                runRetirementReady.complete(null);
            }
        });
    }

    private Dispatch result(String requestId, ControlResult result) {
        return new Dispatch(ProtocolJson.result(requestId,
                new AppProtocol.Acknowledgement(result.accepted(), result.reason())), () -> {});
    }

    private byte[] initializedFrame() {
        AppProtocol.AppEvent event = new AppProtocol.AppEvent(1, "appevt_" + UUID.randomUUID(), "", "", "", "", 1,
                Instant.now().toString(), "initialized", true,
                Map.of("protocolVersion", AppProtocol.VERSION, "runtimeVersion", runtimeVersion, "lifecycle",
                        "multi-task-process"));
        return ProtocolJson.notification("run/event", event);
    }

    private void requireLifecycle(ProtocolJson.Request request, Lifecycle expected) {
        if (lifecycle != expected) {
            throw failure(request, -32002, AppProtocol.AppErrorReason.INVALID_STATE,
                    "Request is invalid in lifecycle " + lifecycle.name());
        }
    }

    private void requireNoActiveRuns(ProtocolJson.Request request, String operation) {
        synchronized (runs) {
            if (runs
                .values()
                .stream()
                .anyMatch(context -> !context.terminal())) {
                throw failure(request, -32002, AppProtocol.AppErrorReason.INVALID_STATE,
                        operation + " requires every Run in this workspace to settle");
            }
        }
    }

    private void requireRunAdmissionCapacity(ProtocolJson.Request request, String sessionId) {
        if (admittedRuns >= AppProtocolLimits.MAX_PROCESS_RUNS) {
            throw failure(request, -32004, AppProtocol.AppErrorReason.RUN_CAPACITY,
                    "The process reached its task admission limit");
        }
        synchronized (runs) {
            long active = runs
                .values()
                .stream()
                .filter(context -> !context.terminal())
                .count();
            if (active >= maxActiveRuns) {
                throw failure(request, -32004, AppProtocol.AppErrorReason.RUN_CAPACITY,
                        "The process reached its concurrent task limit");
            }
            if (!sessionId.isEmpty()
                    && runs
                        .values()
                        .stream()
                        .anyMatch(context -> !context.terminal() && context.sessionId().equals(sessionId))) {
                throw failure(request, -32002, AppProtocol.AppErrorReason.INVALID_STATE,
                        "This Session already has an active Run");
            }
        }
    }

    private void requireInactiveSession(ProtocolJson.Request request, String sessionId, String operation) {
        if (sessionActive(sessionId)) {
            throw failure(request, -32002, AppProtocol.AppErrorReason.INVALID_STATE,
                    "The active Session must settle before it can be " + operation);
        }
    }

    private AppServerRunContext requireRun(ProtocolJson.Request request, String runId) {
        AppServerRunContext current;
        synchronized (runs) {
            current = runs.get(runId);
        }
        if (current == null) {
            current = restoreRetainedRun(RunId.of(runId));
        }
        if (current == null) {
            throw failure(request, -32003, AppProtocol.AppErrorReason.RUN_NOT_FOUND,
                    "Run identity is not retained in this process");
        }
        return current;
    }

    private AppServerRunContext restoreRetainedRun(RunId runId) {
        CompletableFuture<AppServerRunContext> restoration;
        boolean owner;
        synchronized (runs) {
            AppServerRunContext existing = runs.get(runId.value());
            if (existing != null) {
                return existing;
            }
            if (runContextsClosing || shutdown.requested() || disconnected) {
                return null;
            }
            restoration = runRestorations.get(runId.value());
            owner = restoration == null;
            if (owner) {
                // This transient claim shares one original restoration and is removed on completion.
                restoration = new CompletableFuture<>();
                runRestorations.put(runId.value(), restoration);
            }
        }
        if (owner) {
            restoreRetainedRun(runId, restoration);
        }
        // Followers observe the same Host call without holding the registry lock or cancelling its owner.
        try {
            return restoration.join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof Error fatal) throw fatal;
            throw failure;
        }
    }

    private void restoreRetainedRun(RunId runId, CompletableFuture<AppServerRunContext> restoration) {
        AppServerRunContext context = null;
        boolean registered = false;
        try {
            context = RetainedRunProjection.restore(host, runId, negotiated, sessionApprovalGrants,
                    Objects.requireNonNull(writer), () -> markTerminal(runId.value()),
                    host::recordApprovalReceipt, this::closeUnattachedTask).orElse(null);
            if (context != null) {
                boolean subscribe;
                synchronized (runs) {
                    subscribe = !runContextsClosing && !shutdown.requested() && !disconnected;
                }
                if (subscribe) {
                    // Complete attachment before publication: shutdown cannot close this private candidate
                    // and then race a later subscription. The owning invocation remains responsible for it.
                    context.projection().start();
                    synchronized (runs) {
                        if (!runContextsClosing && !shutdown.requested() && !disconnected) {
                            if (runs.putIfAbsent(runId.value(), context) != null) {
                                throw new IllegalStateException("Code service reused a process-local Run identity");
                            }
                            registered = true;
                        }
                    }
                    if (registered) {
                        // A terminal callback may have run while the candidate was still private.
                        evictTerminalRuns();
                    }
                }
                if (!registered) {
                    retireLateContext(context);
                    context = null;
                }
            }
            restoration.complete(context);
        } catch (Throwable failure) {
            if (context != null && !registered) {
                try {
                    AppServerRunContext failed = context;
                    trackCleanup(retirementPermitted().thenCompose(ignored -> failed.closeAsync()));
                } catch (Throwable cleanupFailure) {
                    if (failure != cleanupFailure) failure.addSuppressed(cleanupFailure);
                }
            }
            restoration.completeExceptionally(failure);
        } finally {
            synchronized (runs) {
                runRestorations.remove(runId.value(), restoration);
            }
        }
    }

    private AppServerRunContext requireActiveRun(ProtocolJson.Request request, String runId) {
        AppServerRunContext context = requireRun(request, runId);
        if (context.terminal()) {
            throw failure(request, -32002, AppProtocol.AppErrorReason.INVALID_STATE, "Run is already terminal");
        }
        return context;
    }

    private List<AppServerRunContext> runContexts() {
        synchronized (runs) {
            return List.copyOf(runs.values());
        }
    }

    private boolean sessionActive(String sessionId) {
        if (sessionId.isEmpty()) {
            return false;
        }
        synchronized (runs) {
            return runs
                .values()
                .stream()
                .anyMatch(context -> !context.terminal() && context.sessionId().equals(sessionId));
        }
    }

    private void markTerminal(String runId) {
        synchronized (runs) {
            AppServerRunContext context = runs.get(runId);
            if (context != null) {
                context.markTerminal();
            }
        }
        evictTerminalRuns();
    }

    private void evictTerminalRuns() {
        List<AppServerRunContext> evicted = new ArrayList<>();
        synchronized (runs) {
            int terminalCount = (int) runs.values().stream().filter(AppServerRunContext::terminal).count();
            if (terminalCount <= MAX_RETAINED_TERMINAL_RUNS) {
                return;
            }
            var iterator = runs.entrySet().iterator();
            while (iterator.hasNext() && terminalCount > MAX_RETAINED_TERMINAL_RUNS) {
                AppServerRunContext candidate = iterator.next().getValue();
                if (!candidate.terminal()) {
                    continue;
                }
                // Register before removing the context: concurrent EOF must
                // also await a task whose close request is about to be dispatched.
                trackCleanup(candidate.cleanupCompletion());
                iterator.remove();
                evicted.add(candidate);
                terminalCount--;
            }
        }
        evicted.forEach(AppServerRunContext::close);
    }

    private void closeContext(AppServerRunContext context) {
        trackCleanup(context.closeAsync());
    }

    private void trackCleanup(CompletionStage<Void> completion) {
        CompletableFuture<Void> pending = completion.toCompletableFuture();
        synchronized (taskCleanups) {
            taskCleanups.add(pending);
        }
        pending.whenComplete((ignored, failure) -> {
            synchronized (taskCleanups) {
                if (failure != null && taskCleanupFailure == null) {
                    taskCleanupFailure = failure;
                }
                taskCleanups.remove(pending);
            }
        });
    }

    private void awaitTaskCleanups() throws IOException {
        CompletableFuture<?>[] pending;
        synchronized (taskCleanups) {
            pending = taskCleanups.toArray(CompletableFuture<?>[]::new);
        }
        Throwable cleanupFailure = null;
        try {
            CompletableFuture.allOf(pending).join();
        } catch (CompletionException failure) {
            cleanupFailure = failure.getCause();
        }
        synchronized (taskCleanups) {
            if (taskCleanupFailure != null) {
                cleanupFailure = taskCleanupFailure;
            }
        }
        if (cleanupFailure != null) {
            throw new IOException("Product task cleanup failed; workspace ownership may remain retained", cleanupFailure);
        }
    }

    private AppServerRunContext contextWithPendingApproval(ProtocolJson.Request request, String approvalId) {
        List<AppServerRunContext> matches = runContexts()
            .stream()
            .filter(context -> !context.terminal() && context.approvals().isPending(approvalId))
            .toList();
        if (matches.size() != 1) {
            throw failure(request, -32003, AppProtocol.AppErrorReason.APPROVAL_NOT_FOUND,
                    matches.isEmpty() ? "Approval identity is not pending" : "Approval identity is ambiguous");
        }
        return matches.get(0);
    }

    private AppServerRunContext contextWithPendingQuestion(ProtocolJson.Request request, String interactionId) {
        List<AppServerRunContext> matches = runContexts()
            .stream()
            .filter(context -> !context.terminal() && context.questions().isPending(interactionId))
            .toList();
        if (matches.size() != 1) {
            throw failure(request, -32003, AppProtocol.AppErrorReason.INVALID_STATE,
                    matches.isEmpty() ? "Question identity is not pending" : "Question identity is ambiguous");
        }
        return matches.get(0);
    }

    private AppServerRunContext contextAdvertising(String uri) {
        return runContexts()
            .stream()
            .filter(context -> context.projection().advertises(uri))
            .findFirst()
            .orElse(null);
    }

    private void disconnect(IOException failure) {
        disconnected = true;
        AppRequestDispatcher currentRequests = requestDispatcher;
        if (currentRequests != null) currentRequests.retire();
        initializationReady.completeExceptionally(failure);
        wakeFrameReader();
        runContexts().forEach(current -> current.disconnected("Protocol output failed"));
        InputStream currentInput = input;
        if (currentInput != null) {
            try {
                currentInput.close();
            } catch (IOException ignored) {
                // The original output failure is the relevant boundary fact.
            }
        }
    }

    private static ControlResult join(CompletionStage<ControlResult> stage) {
        try {
            return stage.toCompletableFuture().join();
        } catch (CompletionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw failure;
        }
    }

    private static byte[] requestError(ProtocolJson.Request request, Throwable failure) {
        while (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause();
        if (failure instanceof ProtocolJson.ProtocolFailure protocolFailure) return error(protocolFailure);
        if ("run/start".equals(request.method()) && failure instanceof UncheckedIOException io
                && io.getCause() instanceof WindowsLocalSandboxUnavailableException unavailable) {
            return ProtocolJson.error(request.id(), AppProtocol.WINDOWS_LOCAL_SANDBOX_UNAVAILABLE_RPC_CODE,
                    AppProtocol.AppErrorReason.INVALID_STATE, unavailable.getMessage());
        }
        if (SessionAuthorityProtocol.handles(request.method()) && failure instanceof UnsupportedOperationException unsupported) {
            return ProtocolJson.error(request.id(), -32004, AppProtocol.AppErrorReason.CAPABILITY_NOT_NEGOTIATED,
                    boundedMessage(unsupported, "Requested Session capability is unavailable"));
        }
        if (failure instanceof IllegalArgumentException invalid) {
            return ProtocolJson.error(request.id(), -32602, AppProtocol.AppErrorReason.INVALID_PARAMS,
                    boundedMessage(invalid, "Parameters failed validation"));
        }
        if (failure instanceof IllegalStateException rejected) {
            return ProtocolJson.error(request.id(), -32002, AppProtocol.AppErrorReason.INVALID_STATE,
                    boundedMessage(rejected, "Request is invalid in the current state"));
        }
        return ProtocolJson.error(request.id(), -32603, AppProtocol.AppErrorReason.INTERNAL_ERROR,
                "The runtime could not complete " + request.method() + " (" + failure.getClass().getSimpleName() + ")");
    }

    private static byte[] error(ProtocolJson.ProtocolFailure failure) {
        return ProtocolJson.error(failure.requestId(), failure.rpcCode(), failure.reason(), failure.getMessage());
    }

    private static ProtocolJson.ProtocolFailure failure(ProtocolJson.Request request, int rpcCode,
            AppProtocol.AppErrorReason reason, String message) {
        return new ProtocolJson.ProtocolFailure(rpcCode, reason, message, request.id());
    }

    private static String boundedMessage(Throwable failure, String fallback) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            return fallback;
        }
        String sanitized =
                message.replaceAll("(?:[A-Za-z]:)?[/\\\\][^\\s]+", "<path>").replace('\n', ' ').replace('\r', ' ');
        return sanitized.length() <= 1_024 ? sanitized : sanitized.substring(0, 1_024);
    }

    private static String requireText(String value, String name, int maximum) {
        String result = Objects.requireNonNull(value, name).trim();
        if (result.isEmpty() || result.length() > maximum) {
            throw new IllegalArgumentException(name + " must contain 1-" + maximum + " characters");
        }
        return result;
    }

    private enum Lifecycle {
        NEW,
        INITIALIZED,
        SHUTDOWN
    }

    private record RestoredArtifact(String uri, String digest, long totalBytes) {
        private RestoredArtifact {
            Objects.requireNonNull(uri, "uri");
            Objects.requireNonNull(digest, "digest");
            if (!uri.matches("artifact://[a-f0-9]{32}") || !digest.matches("[a-f0-9]{64}") || totalBytes < 0
                    || totalBytes > 16L * 1_024 * 1_024) {
                throw new IllegalArgumentException("Invalid restart-safe artifact claim");
            }
        }
    }

    record Dispatch(byte[] response, Runnable afterWrite) {
        Dispatch {
            response = Objects.requireNonNull(response, "response").clone();
            afterWrite = Objects.requireNonNull(afterWrite, "afterWrite");
        }

        @Override
        public byte[] response() {
            return response.clone();
        }
    }
}
