package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.Tool;
import io.github.ohyusu.longo.api.admission.AdmissionDecision;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.ContextUse;
import io.github.ohyusu.longo.api.session.MemoryUse;
import io.github.ohyusu.longo.api.tool.EffectKind;
import io.github.ohyusu.longo.api.wire.SessionConfigurationCodec;
import io.github.ohyusu.longo.core.interpreter.RunModelCallScope;
import io.github.ohyusu.longo.core.interpreter.RunStepBinding;
import io.github.ohyusu.longo.harness.step.HarnessStepContext;
import io.github.ohyusu.longo.harness.step.LocalSourcePermit;
import io.github.ohyusu.longo.harness.step.PreparedSourceContext;
import io.github.ohyusu.longo.harness.step.StepSourceEvidence;
import io.github.ohyusu.longo.harness.step.StepSourceResolver;
import io.github.ohyusu.longo.harness.step.ToolTextPreviewGroup;
import java.util.Arrays;
import java.util.Set;
import java.util.function.Supplier;
import io.github.ohyusu.longo.api.Agent;
import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.session.SubmitRequest;
import io.github.ohyusu.longo.api.session.UpdateSessionRequest;
import io.github.ohyusu.longo.api.session.SessionConfiguration;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.IntentFingerprint;
import io.github.ohyusu.longo.api.wire.CommandIntentInput;
import io.github.ohyusu.longo.api.wire.CommandIntentCodec;
import io.github.ohyusu.longo.api.wire.CanonicalMaterial;
import io.github.ohyusu.longo.api.wire.InternalMaterialCodec;
import io.github.ohyusu.longo.api.wire.WireScalars;
import io.github.ohyusu.longo.api.session.ControlObservation;
import io.github.ohyusu.longo.api.session.PauseCauseRef;
import io.github.ohyusu.longo.api.session.PauseTurnRequest;
import io.github.ohyusu.longo.api.session.ResumeTurnRequest;
import io.github.ohyusu.longo.api.session.TurnPauseResponse;
import io.github.ohyusu.longo.api.session.TurnView;
import io.github.ohyusu.longo.api.session.ReadCut;
import io.github.ohyusu.longo.api.wire.PauseControlCodec;
import io.github.ohyusu.longo.core.interpreter.RunControlInbox;
import java.util.function.BooleanSupplier;
import java.time.Instant;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.runtime.AgentRunHandle;
import io.github.ohyusu.longo.api.runtime.ControlResult;
import io.github.ohyusu.longo.api.validation.ApiValues;
import io.github.ohyusu.longo.core.AgentRunnerOptions;
import io.github.ohyusu.longo.harness.AgentHarness;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Bounded process-local Session authority. One lock owns command admission,
 * Turn state, application knowledge, and their event projections. The existing
 * SessionAgentRunner owns execution; observation never applies a command.
 */
public final class AgentSession implements AutoCloseable {
    private static final String FINGERPRINT_VERSION = CommandIntentCodec.INTENT_VERSION;
    final Object lock = new Object();
    private final SessionId id = SessionId.of("session_" + UUID.randomUUID());
    private final Agent definition;
    final Clock clock;
    final int maxTurns;
    private final SessionAgentRunner runner;
    LocalSessionForks forkOrigin;
    LocalChildWork childWork;
    LocalMemoryProjection memory;
    LocalContextOperations contextWork;
    <T> SessionBoundaryInvoker.Invocation<T> contextBoundary(Supplier<? extends CompletionStage<T>> operation){return runner.contextBoundary(operation);}
    final Map<MessageId,LocalMemorySources.OwnedLineage> memoryLineage=new LinkedHashMap<>();
    long memoryEvidenceAllocated;
    final Map<String,Integer> memoryLineageSlots=new LinkedHashMap<>();
    void reserveMemoryEvidence(long bytes){if(bytes<0||bytes>16_777_216-memoryEvidenceAllocated)throw new SessionAppendRejectedException("memory.evidence-capacity","Retained Memory evidence capacity is exhausted");memoryEvidenceAllocated+=bytes;}
    String retainMemoryMaterial(CanonicalMaterial material,int bound){if(material.byteLength()>bound)throw new SessionAppendRejectedException("memory.evidence-capacity","Memory evidence exceeds its declared material bound");byte[] old=privateEvidence.putIfAbsent(material.digest(),material.bytes());if(old!=null&&!Arrays.equals(old,material.bytes()))throw new IllegalStateException("Memory material identity conflict");return material.digest();}
    void initializeMemory(){if(memory==null&&contextWork==null)return;var empty=InternalMaterialCodec.encode(StepSourceEvidence.NONE.fields(),4_194_304);reserveMemoryEvidence(empty.byteLength()+4096L*maxTurns);retainMemoryMaterial(empty,4_194_304);memoryLineageSlots.put(empty.digest(),maxTurns);}

    private final ThreadPoolExecutor dispatcher;
    private final ControlHooks controlHooks;
    final Map<String, CommandEntry> commands = new LinkedHashMap<>();
    final Map<String, TurnEntry> turns = new LinkedHashMap<>();
    final List<SessionEvent> events = new ArrayList<>();
    long revision;
    private long acceptedCharacters;
    private int extraControls;
    private int admittedPauseCauses;
    TurnEntry active;
    boolean closed;
    private Thread cleanupThread;
    // Records owned cleanup obligations, never physical provider exit or business rollback.
    private final CompletableFuture<Throwable> cleanup = new CompletableFuture<>();
    Instant ownerClosedAt;
    long ownerClosedRevision;
    boolean newWorkClosed;
    boolean sealed;
    final InMemorySessionStore journal = new InMemorySessionStore();
    final List<SessionEntry> committed = new ArrayList<>();
    final Map<Long, Instant> committedAt = new LinkedHashMap<>();
    SessionRef publicRef;
    CommandIntentInput.IntentActor actor;
    EffectiveProfile profile;
    LocalSessionViews views;
    String assemblyId;
    long historyHead;
    SessionConfiguration configuration;
    final Map<String, SessionConfiguration> configurations = new LinkedHashMap<>();
    final Map<String, byte[]> privateEvidence = new LinkedHashMap<>();

    /**
     * Opens a Session borrowing all supplied capabilities, with 1..1024 Turn slots.
     *
     * @param definition Agent definition used for admitted Turns
     * @param harness borrowed Harness used to assemble and execute Turns
     * @param options runner options, including the clock used by this Session
     * @param maxTurns maximum number of retained Turns, from 1 through 1024
     */
    public AgentSession(Agent definition, AgentHarness harness, AgentRunnerOptions options, int maxTurns) {
        this(definition, harness, options, maxTurns, new ControlHooks() {
        });
    }

    // Test seams expose control timing only, never a replaceable runner or scheduler.
    AgentSession(Agent definition, AgentHarness harness, AgentRunnerOptions options, int maxTurns,
            ControlHooks controlHooks) {
        this.definition = Objects.requireNonNull(definition, "definition");
        Objects.requireNonNull(harness, "harness");
        Objects.requireNonNull(options, "options");
        this.controlHooks = Objects.requireNonNull(controlHooks, "controlHooks");
        if (maxTurns < 1 || maxTurns > 1_024) {
            throw new IllegalArgumentException("maxTurns must be in [1, 1024]");
        }
        this.clock = options.clock();
        this.maxTurns = maxTurns;
        String incarnation = "local_" + UUID.randomUUID();
        this.actor = new CommandIntentInput.IntentActor("cfa-local", incarnation, CommandIntentInput.ActorKind.SERVICE);
        bindPublic(incarnation, "assembly_" + UUID.randomUUID(), actor,
                LocalProfiles.create(incarnation, maxTurns, Math.min(32, maxTurns), 262_144));
        this.runner = new SessionAgentRunner(id, new OwnedStore(), harness, options);
        this.dispatcher = new ThreadPoolExecutor(1, 1, 30L, TimeUnit.SECONDS, new ArrayBlockingQueue<>(maxTurns),
                task -> {
                    Thread thread = new Thread(task, "longo-session-dispatch-" + id.value());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        dispatcher.allowCoreThreadTimeOut(true);
    }

    /**
     * Returns the identity assigned to this Session.
     *
     * @return this Session's generated identity
     */
    public SessionId id() {
        return id;
    }

    /**
     * Admits new work or returns its original receipt. All command kinds share
     * this Session's opaque key namespace. Retries precede capacity/close checks.
     *
     * @param input exact user input for the new Turn
     * @param idempotencyKey opaque command key scoped to this Session
     * @return original submit admission receipt, newly created or returned for a matching retry
     */
    public CommandReceipt submit(String input, String idempotencyKey) {
        String exact = ApiValues.requireContent(input, "input", 1_048_576);
        if (exact.isBlank()) throw new IllegalArgumentException("input must not be blank");
        return submit(SubmitRequest.text(exact), idempotencyKey, actor, () -> {});
    }

    CommandReceipt submit(SubmitRequest request, String key,
            CommandIntentInput.IntentActor actor, Runnable authorization) {
        return submit(request,key,actor,authorization,()->{throw rejected("CHILD_AUTHORITY_UNAVAILABLE");});
    }
    CommandReceipt submit(SubmitRequest request,String key,CommandIntentInput.IntentActor actor,Runnable authorization,Runnable childAuthorization) {
        return submit(request,key,actor,authorization,childAuthorization,()->{throw rejected("REQUIRED_GUARANTEE_UNSUPPORTED");});
    }
    CommandReceipt submit(SubmitRequest request,String key,CommandIntentInput.IntentActor actor,Runnable authorization,Runnable childAuthorization,Runnable memoryAuthorization) {
        return submit(request,key,actor,authorization,childAuthorization,memoryAuthorization,()->{throw rejected("REQUIRED_GUARANTEE_UNSUPPORTED");});
    }
    CommandReceipt submit(SubmitRequest request,String key,CommandIntentInput.IntentActor actor,Runnable authorization,Runnable childAuthorization,Runnable memoryAuthorization,Runnable contextAuthorization) {
        CanonicalMaterial intent = CommandIntentCodec.encode(LocalSessionAccess.submitIntent(publicRef, actor, request));
        long inputBytes = CommandIntentCodec.encodeUserInput(new CommandIntentInput.UserInput(request.content(), request.metadata())).bytes().length;
        synchronized (lock) {
            authorization.run();
            CommandEntry previous = previous(CommandKeys.require(key), intent.digest());
            if (previous != null) return previous.original;
            try {
                var metadata = request.metadata().orElse(Map.of());
                if (!ApiValues.immutableStringMap(metadata, "metadata").equals(metadata)) {
                    throw rejected("PRECONDITION_FAILED");
                }
            } catch (IllegalArgumentException unsupported) {
                throw rejected("PRECONDITION_FAILED");
            }
            if (request.context().isPresent()){if(contextWork==null)throw rejected("REQUIRED_GUARANTEE_UNSUPPORTED");contextWork.requireSelection(request.context().orElseThrow(),contextAuthorization);}
            if (request.memory().isPresent()){if(memory==null)throw rejected("REQUIRED_GUARANTEE_UNSUPPORTED");memoryAuthorization.run();synchronized(memory.lock){if(!request.memory().get().scope().equals(memory.scope))throw rejected("PRECONDITION_FAILED");try{memory.requireValid(request.memory().get().claims(),now());}catch(SessionCommandRejectedException invalid){throw rejected("PRECONDITION_FAILED");}}}
            if (closed || sealed) throw rejected("SESSION_SEALED");
            if (newWorkClosed) throw rejected("SESSION_NEW_WORK_CLOSED");
            var limits = profile.value().limits().session();
            long queued = turns.values().stream().filter(t -> t.status == TurnStatus.QUEUED).count();
            if (turns.size() >= maxTurns || queued >= limits.maxQueuedTurns()
                    || inputBytes > limits.maxInputBytesPerCommand()
                    || acceptedCharacters + inputBytes > limits.maxRetainedInputBytes()) throw new SessionCapacityException();
            if (request.expectedConfigRevision().isPresent() && request.expectedConfigRevision().getAsLong() != (configuration == null ? 0 : configuration.revision()))
                throw rejected("PRECONDITION_FAILED");
            if (request.history().isPresent() && request.history().get().kind() == SubmitRequest.History.Kind.EXACT_COMMITTED_HEAD
                    && request.history().get().head().getAsLong() != historyHead) throw rejected("PRECONDITION_FAILED");
            String turnId = "turn_" + UUID.randomUUID();
            var original = original(CommandReceipt.Kind.SUBMIT,
                    CommandReceipt.TurnAccepted.of(TurnRef.of(publicRef, turnId)), intent);
            TurnEntry turn = new TurnEntry(original, request, configuration);
            turn.childAuthorization=childAuthorization;turn.memoryAuthorization=memoryAuthorization;turn.contextAuthorization=contextAuthorization;
            turn.authorizedDeadline=request.deadline().orElse(now().plus(turn.limits.maxDuration()));
            CommandEntry command = new CommandEntry(turn, null, original, intent);
            dispatcher.execute(() -> execute(turn));
            commands.put(key, command);
            turns.put(turnId, turn);
            acceptedCharacters += inputBytes;
            append(turn, "turn.accepted", command);
            return original;
        }
    }

    /**
     * Admits cancellation of one exact queued or active Turn. Admission never
     * promises application, physical stop, rollback, or a known Turn outcome.
     * The original receipt remains stable through retries, termination and close.
     *
     * @param turnId exact identity of the Turn targeted by the command
     * @param idempotencyKey opaque command key scoped to this Session
     * @return original cancellation admission receipt, not an application acknowledgement or Turn outcome
     */
    public CommandReceipt cancel(String turnId, String idempotencyKey) {
        return cancel(turnId, idempotencyKey, () -> {});
    }

    CommandReceipt cancel(String turnId, String idempotencyKey, Runnable authorization) {
        String target = ApiValues.requireContent(turnId, "turnId", 256);
        if (target.isBlank()) {
            throw new IllegalArgumentException("turnId must not be blank");
        }
        String key = CommandKeys.require(idempotencyKey);
        CanonicalMaterial intent = CommandIntentCodec.encode(new CommandIntentInput.CancelTurn(
                TurnRef.of(publicRef, target), actor, Optional.empty()));
        String digest = intent.digest();
        CommandEntry command;
        TurnEntry cancelled = null;
        ControlDispatch dispatch = null;
        synchronized (lock) {
            authorization.run();
            CommandEntry previous = previous(key, digest);
            if (previous != null) {
                return previous.original;
            }
            if (closed || sealed) throw rejected("SESSION_SEALED");
            TurnEntry turn = turns.get(target);
            if (turn == null) {
                throw rejected("TARGET_NOT_FOUND");
            }
            if (turn.status.terminal()) {
                throw rejected("TARGET_TERMINAL");
            }
            // Every Turn has one reserved first-cancel slot. Redundant new keys
            // use a separate pool; neither pool consumes business Turn capacity.
            if (turn.firstCancelAdmitted && extraControls >= maxTurns) {
                throw rejected("CONTROL_CAPACITY");
            }
            if (turn.firstCancelAdmitted) {
                extraControls++;
            }
            turn.firstCancelAdmitted = true;
            lock.notifyAll();
            var original = original(CommandReceipt.Kind.CANCEL_TURN,
                    CommandReceipt.TurnTargeted.of(TurnRef.of(publicRef, target)), intent);
            command = new CommandEntry(turn,
                    new ControlDisposition(ControlApplicationStatus.PENDING, "AWAITING_APPLICATION", revision + 1), original, intent);
            commands.put(key, command);
            if (turn.stopCommand == null) turn.stopCommand = command;
            turn.controls.add(command);
            append(turn, "command.accepted", command);
            if (turn.status == TurnStatus.QUEUED) {
                command.atomicBeforeRevision = revision;
                cancelQueued(turn, "session.cancelled-before-start");
                dispose(command, ControlApplicationStatus.APPLIED, "CANCELLED_BEFORE_START");
                cancelled = turn;
            } else if (turn.handle != null) {
                dispatch = claim(command, turn.handle);
            }
        }
        if(childWork!=null)childWork.cancelParent(command.turn,command.original.commandRef());
        synchronized(lock){if(command.turn.outcome!=null&&command.turn.status.terminal()&&!command.dispatched)dispose(command,ControlApplicationStatus.NOT_APPLIED,"ORIGINAL_RUN_ALREADY_TERMINAL");}
        if (cancelled != null) {
            publishCompletion(cancelled);
        }
        if (dispatch != null) {
            apply(dispatch);
        }
        return command.original;
    }

    /**
     * Original admission for any supported command kind. Empty means only no
     * admission at this read; delayed requests may still be accepted afterwards.
     * Unavailable authority never proves historical non-admission.
     *
     * @param idempotencyKey opaque command key scoped to this Session
     * @return original receipt if admitted at this read, otherwise empty
     */
    public Optional<CommandReceipt> receipt(String idempotencyKey) {
        return command(idempotencyKey).map(CommandSnapshot::receipt);
    }

    /**
     * Reads original admission and current application knowledge at the same cut.
     *
     * @param idempotencyKey opaque command key scoped to this Session
     * @return command snapshot if admitted at this read, otherwise empty
     */
    public Optional<CommandSnapshot> command(String idempotencyKey) {
        String key = CommandKeys.require(idempotencyKey);
        synchronized (lock) {
            return Optional.ofNullable(commands.get(key)).map(AgentSession::snapshot);
        }
    }

    /**
     * Complete bounded command and Turn views through the same event watermark.
     *
     * @return immutable Session view of retained Turns and commands at one watermark
     */
    public SessionSnapshot snapshot() {
        synchronized (lock) {
            return new SessionSnapshot(id, revision, events.size(), closed,
                    Optional
                        .ofNullable(active)
                        .map(entry -> entry.turnRef().turnId()),
                    turns
                        .values()
                        .stream()
                        .map(entry -> new TurnSnapshot(entry.receipt, entry.status, Optional.ofNullable(entry.outcome)))
                        .toList(), commands.values().stream().map(AgentSession::snapshot).toList());
        }
    }

    /**
     * Reads retained facts only; the exclusive cursor is scoped to this Session.
     *
     * @param after exclusive event sequence within this Session's retained history
     * @return retained event tail through the watermark captured by this read
     */
    public SessionEventPage eventsAfter(long after) {
        synchronized (lock) {
            if (after < 0 || after > events.size()) {
                throw new IllegalArgumentException("Event cursor is outside this Session's retained history");
            }
            return new SessionEventPage(after, events.size(), events.subList((int) after, events.size()));
        }
    }

    /**
     * Reads the terminal outcome of a known Turn.
     *
     * @param turnId identity of a Turn admitted by this Session
     * @return recorded terminal outcome, empty while the known Turn has no outcome
     * @throws IllegalArgumentException if the Turn identity is unknown
     */
    public Optional<TurnOutcome> outcome(String turnId) {
        synchronized (lock) {
            return Optional.ofNullable(requireTurn(turnId).outcome);
        }
    }

    /**
     * A detached observation; cancelling it never cancels execution or control.
     *
     * @param turnId identity of a Turn admitted by this Session
     * @return detached stage observing publication of the Turn's terminal outcome
     * @throws IllegalArgumentException if the Turn identity is unknown
     */
    public CompletionStage<TurnOutcome> completion(String turnId) {
        synchronized (lock) {
            return requireTurn(turnId).completion.minimalCompletionStage();
        }
    }

    private TurnEntry requireTurn(String turnId) {
        TurnEntry entry = turns.get(Objects.requireNonNull(turnId, "turnId"));
        if (entry == null) {
            throw new IllegalArgumentException("Unknown turn identity");
        }
        return entry;
    }

    CommandEntry previous(String key, String digest) {
        CommandEntry previous = commands.get(key);
        if (previous != null && !previous.original.intentFingerprint().digest().equals(digest)) {
            throw new SessionCommandConflictException();
        }
        return previous;
    }

    void bindPublic(String incarnation, String assembly, CommandIntentInput.IntentActor owner, EffectiveProfile value) {
        synchronized (lock) {
            if (!commands.isEmpty() || !committed.isEmpty()) throw new IllegalStateException("Session is already admitted");
            publicRef = SessionRef.of("scope_" + UUID.randomUUID(), id.value());
            actor = Objects.requireNonNull(owner, "owner");
            profile = Objects.requireNonNull(value, "profile");
            assemblyId = Objects.requireNonNull(assembly, "assembly");
            configuration = profile.value().limits().session().maxSessionUpdates()>0 ? SessionConfiguration.initial(publicRef, RunLimits.defaults()) : null;
            configurations.clear();
            if (configuration != null) {
                configurations.put(configuration.digest(), configuration);
                privateEvidence.put(configuration.digest(), configuration.bytes());
            }
            views = new LocalSessionViews(this);
        }
    }

    Instant now() { return clock.instant().truncatedTo(ChronoUnit.MICROS); }

    CommandReceipt original(
            CommandReceipt.Kind kind,
            CommandReceipt.Result result, CanonicalMaterial intent) {
        return CommandReceipt.of(
                CommandRef.of(publicRef.scope(), "command_" + UUID.randomUUID()), kind,
                IntentFingerprint.of(FINGERPRINT_VERSION, intent.digest()), revision + 1, now(), profile, result);
    }



    CommandReceipt pauseTurn(TurnRef target, PauseTurnRequest request,
            String key, CommandIntentInput.IntentActor caller, Runnable authorization) {
        var intent = CommandIntentCodec.encode(new CommandIntentInput.PauseTurn(target, caller, request, Optional.empty()));
        synchronized (lock) {
            authorization.run();
            var old = previous(CommandKeys.require(key), intent.digest());
            if (old != null) return old.original;
            TurnEntry turn = controllablePauseTarget(target);
            if (admittedPauseCauses >= profile.value().limits().session().maxSessionPauseCauses())
                throw rejected("COMMAND_CAPACITY");
            CommandRef commandRef = CommandRef.of(publicRef.scope(), "command_" + UUID.randomUUID());
            PauseCauseRef causeRef = new PauseCauseRef(target, commandRef);
            var result = CommandReceipt.PauseCauseTargeted.of(target, causeRef);
            var original = CommandReceipt.of(commandRef,
                CommandReceipt.Kind.PAUSE_TURN,
                IntentFingerprint.of(FINGERPRINT_VERSION, intent.digest()), revision + 1, now(), profile, result);
            var command = new CommandEntry(turn,
                new ControlDisposition(ControlApplicationStatus.APPLIED, "SESSION_ATOMIC", revision + 1), original, intent);
            command.atomicBeforeRevision = revision;
            command.pauseGateBefore = pauseGate(turn);
            commands.put(key, command);
            turn.pauseCauses.put(commandRef, new PauseCause(causeRef, caller, command));
            admittedPauseCauses++;
            turn.causeRevision++;
            append(turn, "command.accepted", command);
            command.dispositionAt = original.acceptedAt();
            retainControlEvidence(command, revision);
            lock.notifyAll();
            return original;
        }
    }

    CommandReceipt resumeTurn(TurnRef target, ResumeTurnRequest request,
            String key, CommandIntentInput.IntentActor caller, Runnable authorization) {
        var intent = CommandIntentCodec.encode(new CommandIntentInput.ResumeTurn(target, caller, request, Optional.empty()));
        synchronized (lock) {
            authorization.run();
            var old = previous(CommandKeys.require(key), intent.digest());
            if (old != null) return old.original;
            TurnEntry turn = controllablePauseTarget(target);
            PauseCause cause = turn.pauseCauses.get(request.causeRef().pauseCommandRef());
            if (cause == null || !cause.ref.equals(request.causeRef())) throw LocalSessionAccess.readFailure("NOT_FOUND");
            if (!cause.actor.equals(caller)) throw LocalSessionAccess.readFailure("FORBIDDEN");
            if (cause.release != null) throw rejected("ALREADY_RELEASED");
            var result = CommandReceipt.PauseCauseTargeted.of(target, cause.ref);
            var original = original(CommandReceipt.Kind.RESUME_TURN, result, intent);
            var command = new CommandEntry(turn,
                new ControlDisposition(ControlApplicationStatus.APPLIED, "SESSION_ATOMIC", revision + 1), original, intent);
            command.atomicBeforeRevision = revision;
            command.pauseGateBefore = pauseGate(turn);
            commands.put(key, command);
            cause.release = command; // Original closed cause remains for the owner's complete receipt lifetime.
            turn.causeRevision++;
            append(turn, "command.accepted", command);
            command.dispositionAt = original.acceptedAt();
            retainControlEvidence(command, revision);
            lock.notifyAll();
            return original;
        }
    }

    private TurnEntry controllablePauseTarget(TurnRef target) {
        if (!profile.value().execution().actions().contains(EffectiveProfile.Action.PAUSE_TURN) || profile.value().limits().session().maxSessionPauseCauses() == 0) throw rejected("REQUIRED_GUARANTEE_UNSUPPORTED");
        if (!publicRef.equals(target.sessionRef())) throw LocalSessionAccess.readFailure("NOT_FOUND");
        TurnEntry turn = turns.get(target.turnId());
        if (turn == null) throw LocalSessionAccess.readFailure("NOT_FOUND");
        if (closed || sealed) throw rejected("SESSION_SEALED");
        if (turn.status.terminal()) throw rejected("TARGET_TERMINAL");
        return turn;
    }

    TurnPauseResponse pauseState(TurnRef target, ReadCut cut) {
        if (!profile.value().execution().actions().contains(EffectiveProfile.Action.PAUSE_TURN) || profile.value().limits().session().maxSessionPauseCauses() == 0) throw LocalSessionAccess.readFailure("OBSERVATION_UNAVAILABLE");
        if (!publicRef.equals(target.sessionRef())) throw LocalSessionAccess.readFailure("NOT_FOUND");
        TurnEntry turn = turns.get(target.turnId());
        if (turn == null) throw LocalSessionAccess.readFailure("NOT_FOUND");
        List<PauseCauseRef> activeCauses = turn.pauseCauses.values().stream().filter(c -> c.release == null).map(c -> c.ref).toList();
        TurnPauseResponse.Gate gate = pauseGate(turn);
        var fact = new LinkedHashMap<String,Object>();
        fact.put("schema", "cfa.local-pause-state/1");
        fact.put("turnRef", turnRef(turn));
        fact.put("profileRef", profile.digest());
        fact.put("causeRevision", Long.toString(turn.causeRevision));
        fact.put("systemControlRevision", "0");
        fact.put("gate", gate.name());
        fact.put("systemBlocked", false);
        List<Map<String,Object>> stops = new ArrayList<>();
        if (turn.stopCommand != null) stops.add(Map.of("kind", "CANCEL_TURN", "commandRef", commandRef(turn.stopCommand.original.commandRef()),
            "requestedAt", WireScalars.microInstant(turn.stopCommand.original.acceptedAt())));
        if (closed) stops.add(Map.of("kind", "OWNER_CLOSE", "sessionRef", sessionRef(), "revision", Long.toString(ownerClosedRevision),
            "requestedAt", WireScalars.microInstant(ownerClosedAt)));
        fact.put("terminationRequests", stops);
        fact.put("terminal", turn.status.terminal());
        fact.put("ordinaryInFlight", Long.toString(turn.ordinaryAdmissions));
        fact.put("activeCauses", activeCauses.stream().map(PauseControlCodec::cause).toList());
        if (turn.executionId != null) fact.put("execution", execution(turn.executionId));
        // Ephemeral authenticated observation identity, not a retained per-poll evidence object.
        String stateRef = InternalMaterialCodec.encode(fact, 4_194_304).digest();
        var source = new TurnPauseResponse.Source(turn.executionId == null ? TurnPauseResponse.Source.Kind.SESSION_AUTHORITY
            : TurnPauseResponse.Source.Kind.LOCAL_RUN, turn.causeRevision, now(), stateRef,
            Optional.ofNullable(turn.executionId).map(v -> TurnView.ExecutionRef.of(TurnView.ExecutionRef.Kind.LOCAL, v)));
        return new TurnPauseResponse(cut, target, gate, activeCauses, false, source);
    }

    private TurnPauseResponse.Gate pauseGate(TurnEntry turn) {
        if (turn.status.terminal()) return TurnPauseResponse.Gate.TERMINAL;
        if (turn.firstCancelAdmitted || closed) return TurnPauseResponse.Gate.STOPPING;
        if (turn.pauseCauses.values().stream().noneMatch(c -> c.release == null)) return TurnPauseResponse.Gate.OPEN;
        return turn.ordinaryAdmissions == 0 ? TurnPauseResponse.Gate.PAUSED : TurnPauseResponse.Gate.PAUSE_REQUESTED;
    }

    private boolean ordinaryBlocked(TurnEntry turn) {
        return turn.firstCancelAdmitted || closed || turn.pauseCauses.values().stream().anyMatch(c -> c.release == null);
    }
    private void awaitBoundary(Instant deadline) throws InterruptedException {
        Duration remaining = Duration.between(now(), deadline);
        long millis = remaining.compareTo(Duration.ofSeconds(1)) >= 0 ? 1000L : Math.max(1L, remaining.toMillis());
        lock.wait(millis);
    }
    RunControlInbox.OrdinaryPermit acquireOrdinary(TurnEntry turn, Instant deadline, BooleanSupplier cancelled)
            throws InterruptedException {
        synchronized (lock) {
            while (ordinaryBlocked(turn) && !cancelled.getAsBoolean() && now().isBefore(deadline) && !turn.status.terminal())
                awaitBoundary(deadline);
            // Core rechecks cancellation/deadline before invoking the capability. This permit only
            // accounts logical outstanding ordinary work; it is never a physical thread-exit proof.
            turn.ordinaryAdmissions++;
            return new RunControlInbox.OrdinaryPermit() {
                private boolean released;
                @Override public void close() {
                    synchronized (lock) {
                        if (released) return;
                        released = true;
                        if (--turn.ordinaryAdmissions < 0) throw new IllegalStateException("Ordinary admission underflow");
                        lock.notifyAll();
                    }
                }
            };
        }
    }

    CommandReceipt updateSession(UpdateSessionRequest request, String key,
            CommandIntentInput.IntentActor actor, Runnable authorization) {
        var intent = CommandIntentCodec.encode(new CommandIntentInput.UpdateSession(publicRef, actor, request, Optional.empty()));
        synchronized (lock) {
            authorization.run();
            var old = previous(CommandKeys.require(key), intent.digest());
            if (old != null) return old.original;
            if (closed || sealed) throw rejected("SESSION_SEALED");
            if (configuration == null) throw rejected("REQUIRED_GUARANTEE_UNSUPPORTED");
            if (configuration.revision() >= profile.value().limits().session().maxSessionUpdates()) throw rejected("COMMAND_CAPACITY");
            if (request.expectedRevision() != configuration.revision()) throw rejected("PRECONDITION_FAILED");
            CommandRef commandRef = CommandRef.of(publicRef.scope(), "command_" + UUID.randomUUID());
            SessionConfiguration next;
            try { next = configuration.updated(request, commandRef, revision + 1); }
            catch (IllegalArgumentException invalid) { throw rejected("PRECONDITION_FAILED"); }
            var original = CommandReceipt.of(commandRef,
                    CommandReceipt.Kind.UPDATE_SESSION,
                    IntentFingerprint.of(FINGERPRINT_VERSION, intent.digest()), revision + 1, now(), profile,
                    CommandReceipt.SessionUpdated.of(next));
            CommandEntry command = new CommandEntry(null, null, original, intent);
            commands.put(key, command);
            configurations.put(next.digest(), next);
            privateEvidence.put(next.digest(), next.bytes());
            configuration = next;
            append(null, "command.accepted", command);
            return original;
        }
    }

    CommandReceipt boundary(boolean seal, String key, Runnable authorization) {
        var kind = seal ? CommandReceipt.Kind.SEAL_COMMANDS
                : CommandReceipt.Kind.CLOSE_NEW_WORK;
        CommandIntentInput input = seal ? new CommandIntentInput.SealCommands(publicRef, actor, Optional.empty())
                : new CommandIntentInput.CloseNewWork(publicRef, actor, Optional.empty());
        var intent = CommandIntentCodec.encode(input);
        synchronized (lock) {
            authorization.run();
            var old = previous(CommandKeys.require(key), intent.digest());
            if (old != null) return old.original;
            if (closed || sealed) throw rejected("ALREADY_SEALED");
            if (seal && turns.values().stream().anyMatch(turn -> !turn.status.terminal()
                    && turn.pauseCauses.values().stream().anyMatch(cause -> cause.release == null))) {
                throw rejected("PRECONDITION_FAILED");
            }
            if(seal&&childWork!=null&&turns.values().stream().anyMatch(childWork::unresolved))throw rejected("TURN_BARRIER_PENDING");
            if (!seal && newWorkClosed) throw rejected("ALREADY_NEW_WORK_CLOSED");
            var result = CommandReceipt.SessionBoundaryTargeted.of(publicRef,
                seal ? CommandReceipt.Boundary.SEALED
                     : CommandReceipt.Boundary.NEW_WORK_CLOSED);
            var original = original(kind, result, intent);
            var entry = new CommandEntry(null,
                new ControlDisposition(ControlApplicationStatus.APPLIED, "SESSION_ATOMIC", revision + 1), original, intent);
            entry.atomicBeforeRevision = revision;
            commands.put(key, entry);
            newWorkClosed = true;
            sealed |= seal;
            append(null, "command.accepted", entry);
            entry.dispositionAt = now();
            retainControlEvidence(entry, revision);
            return original;
        }
    }

    private static SessionCommandRejectedException rejected(String code) {
        return new SessionCommandRejectedException(code);
    }

    private ControlDispatch claim(CommandEntry command, AgentRunHandle handle) {
        if (command.dispatched || command.claimClosed || command.disposition.status() != ControlApplicationStatus.PENDING) {
            return null;
        }
        // The original handle, not request data or a later active Run, supplies this association.
        command.deliveryExecutionId = handle.id().value();
        command.deliveryNo = 1;
        command.dispatched = true;
        return new ControlDispatch(command, handle);
    }

    private void apply(ControlDispatch dispatch) {
        try {
            controlHooks
                .apply(dispatch.handle(), "Session turn cancelled")
                .whenComplete((result, failure) -> {
                    synchronized (lock) {
                        if (failure != null || result == null) {
                            dispose(dispatch.command(), ControlApplicationStatus.UNKNOWN, "APPLICATION_ACK_UNKNOWN");
                        } else {
                            dispatch.command().authorityResult = result;
                            dispose(dispatch.command(),
                                    result.accepted() ? ControlApplicationStatus.APPLIED : ControlApplicationStatus.NOT_APPLIED,
                                    result.accepted() ? "CANCELLATION_APPLIED" : "EXECUTOR_REJECTED_APPLICATION");
                        }
                    }
                });
        } catch (Throwable failure) {
            synchronized (lock) {
                dispose(dispatch.command(), ControlApplicationStatus.UNKNOWN, "APPLICATION_ACK_UNKNOWN");
            }
        }
    }

    // The admission receipt never changes; only unresolved knowledge may refine.
    private void dispose(CommandEntry command, ControlApplicationStatus next, String code) {
        ControlApplicationStatus current = command.disposition.status();
        if (current == ControlApplicationStatus.APPLIED || current == ControlApplicationStatus.NOT_APPLIED
                || current == next) {
            return;
        }
        command.disposition = new ControlDisposition(next, code, revision + 1);
        command.dispositionAt = now();
        if (next == ControlApplicationStatus.NOT_APPLIED && !command.dispatched) command.claimClosed = true;
        retainControlEvidence(command, revision + 1);
        append(command.turn, "command.disposition", command);
    }

    // These materials are saved at the original decision under the Session lock. Reads only project
    // their retained identity; ordinary negative handle acknowledgements are not first-stop proofs.
    private void retainControlEvidence(CommandEntry command, long atRevision) {
        var status = command.disposition.status();
        if (status != ControlApplicationStatus.APPLIED && status != ControlApplicationStatus.NOT_APPLIED) return;
        if (status == ControlApplicationStatus.NOT_APPLIED && command.dispatched) return;
        Map<String,Object> fact = new LinkedHashMap<>();
        fact.put("commandRef", commandRef(command.original.commandRef()));
        fact.put("observedCut", observedCut(atRevision, command.dispositionAt));
        if (command.original.result() instanceof CommandReceipt.PauseCauseTargeted target) {
            if (status != ControlApplicationStatus.APPLIED || command.pauseGateBefore == null)
                throw new IllegalStateException("Missing original atomic pause transition");
            fact.put("schema", "cfa.turn-pause-application/1");
            fact.put("factSource", "LOCAL_SESSION_ATOMIC");
            fact.put("deliveryNo", "0");
            fact.put("wasUnbound", command.turn.executionId == null);
            fact.put("target", Map.of("kind", "PAUSE_CAUSE", "turnRef", turnRef(command.turn), "causeRef", PauseControlCodec.cause(target.causeRef())));
            fact.put("operation", command.original.kind().name());
            fact.put("beforeRevision", Long.toString(command.atomicBeforeRevision));
            fact.put("afterRevision", Long.toString(atRevision));
            fact.put("causeRevision", Long.toString(command.turn.causeRevision));
            fact.put("gateBefore", command.pauseGateBefore.name());
            fact.put("gateAfter", pauseGate(command.turn).name());
            fact.put("ordinaryInFlight", Long.toString(command.turn.ordinaryAdmissions));
            fact.put("result", "APPLIED");
            if (command.turn.executionId != null) fact.put("execution", execution(command.turn.executionId));
            command.evidenceBasis = ControlObservation.Application.Basis.SESSION_ATOMIC;
        } else if (status == ControlApplicationStatus.APPLIED && command.dispatched) {
            if (command.deliveryNo != 1 || command.deliveryExecutionId == null
                    || command.authorityResult == null || !command.authorityResult.accepted())
                throw new IllegalStateException("Missing original Local cancellation acknowledgement");
            fact.put("schema", "cfa.control-authority-ack/1");
            fact.put("turnRef", turnRef(command.turn));
            fact.put("execution", execution(command.deliveryExecutionId));
            fact.put("deliveryNo", Long.toString(command.deliveryNo));
            fact.put("ackKind", "CANCEL_POSTCONDITION_CONFIRMED");
            fact.put("factSource", "LOCAL_HANDLE_CANCEL_ACK");
            fact.put("authorityResult", Map.of("accepted", command.authorityResult.accepted(), "reason", command.authorityResult.reason()));
            command.evidenceBasis = ControlObservation.Application.Basis.CONTROL_AUTHORITY_ACK;
        } else if (status == ControlApplicationStatus.APPLIED) {
            fact.put("schema", "cfa.session-atomic-control/1");
            fact.put("target", controlTarget(command));
            fact.put("operation", command.turn == null ? command.original.kind().name() : "QUEUED_CANCEL");
            fact.put("beforeRevision", Long.toString(command.atomicBeforeRevision));
            fact.put("afterRevision", Long.toString(atRevision));
            fact.put("result", "APPLIED");
            if (command.turn != null) {
                if (command.turn.executionId != null || command.turn.status != TurnStatus.CANCELLED)
                    throw new IllegalStateException("Queued cancellation must be unbound and terminal");
                fact.put("wasUnbound", true);
                fact.put("deliverySeq", "0");
                fact.put("termination", Map.of("reason", "CANCELLED", "at", WireScalars.microInstant(command.turn.outcome.finishedAt())));
            }
            command.evidenceBasis = ControlObservation.Application.Basis.SESSION_ATOMIC;
        } else {
            if (!command.claimClosed || command.deliveryNo != 0 || command.turn == null || command.turn.outcome == null)
                throw new IllegalStateException("Missing never-claimed Local closure");
            Map<String,Object> terminal = new LinkedHashMap<>();
            terminal.put("schema", "cfa.local-terminal-target/1");
            terminal.put("turnRef", turnRef(command.turn));
            terminal.put("submitCommandRef", Map.of("scope", publicRef.scope(), "commandId", command.turn.receipt.commandRef().commandId()));
            terminal.put("outcomeScope", "LOCAL_TURN");
            terminal.put("status", command.turn.outcome.status().name());
            terminal.put("finishedAt", WireScalars.microInstant(command.turn.outcome.finishedAt()));
            command.turn.outcome.termination().ifPresent(v -> terminal.put("termination", v.name()));
            command.turn.outcome.failureCode().ifPresent(v -> terminal.put("failureCode", v));
            if (command.turn.executionId != null) terminal.put("execution", execution(command.turn.executionId));
            terminal.put("observedCut", observedCut(atRevision, command.dispositionAt));
            fact.put("schema", "cfa.control-never-claimed-closure/1");
            fact.put("target", controlTarget(command));
            if (command.turn.executionId != null) fact.put("execution", execution(command.turn.executionId));
            fact.put("deliverySeq", "0");
            fact.put("claimClosed", true);
            fact.put("closeReason", command.disposition.code());
            fact.put("terminalTargetEvidenceRef", retainPrivate(terminal));
            command.evidenceBasis = ControlObservation.Application.Basis.NEVER_CLAIMED_CLOSED;
        }
        command.evidenceRef = retainPrivate(fact);
    }

    String retainPrivate(Map<String,Object> value) {
        CanonicalMaterial material = InternalMaterialCodec.encode(value, 16_384);
        privateEvidence.putIfAbsent(material.digest(), material.bytes());
        return material.digest();
    }
    private Map<String,Object> observedCut(long atRevision, Instant observedAt) {
        return Map.of("scope", publicRef.scope(), "revision", Long.toString(atRevision),
                "observedAt", WireScalars.microInstant(observedAt));
    }
    private Map<String,Object> sessionRef() { return Map.of("scope", publicRef.scope(), "sessionId", publicRef.sessionId()); }
    private Map<String,Object> turnRef(TurnEntry turn) { return Map.of("sessionRef", sessionRef(), "turnId", turn.turnRef().turnId()); }
    private static Map<String,Object> commandRef(CommandRef ref) { return Map.of("scope", ref.scope(), "commandId", ref.commandId()); }
    private static Map<String,Object> execution(String executionId) { return Map.of("kind", "LOCAL", "executionId", executionId); }
    private Map<String,Object> controlTarget(CommandEntry command) {
        if (command.turn != null) return Map.of("kind", "TURN", "turnRef", turnRef(command.turn));
        var boundary = (CommandReceipt.SessionBoundaryTargeted) command.original.result();
        return Map.of("kind", "SESSION_BOUNDARY", "sessionRef", sessionRef(), "boundary", boundary.boundary().name());
    }

    private void cancelQueued(TurnEntry turn, String code) {
        turn.status = TurnStatus.CANCELLED;
        turn.input = null;
        turn.outcome = new TurnOutcome(turn.turnRef().turnId(), TurnStatus.CANCELLED, "", Optional.empty(),
                Optional.of(code), now(), "NOT_REQUESTED");
        append(turn, "turn.completed", null);
        lock.notifyAll();
    }

    private void execute(TurnEntry entry) {
        TurnOutcome outcome;
        Error fatalFailure = null;
        boolean childBlocked;
        AgentRunHandle startedHandle = null;
        try {
            synchronized (lock) {
                while(active!=null&&active!=entry&&!active.status.terminal()&&!closed)lock.wait(100);
                while (!entry.status.terminal() && ordinaryBlocked(entry)) {
                    Instant deadline = entry.authorizedDeadline;
                    if (!now().isBefore(deadline)) throw new BeforeStartDeadline();
                    awaitBoundary(deadline);
                }
                if (entry.status.terminal()) return;
                // Queue claim and the initial ordinary permit share the cause-adoption lock.
                active = entry;
                entry.startupAdmission = true;
                entry.ordinaryAdmissions++;
                entry.status = TurnStatus.RUNNING;
                append(entry, "turn.started", null);
            }
            SubmitRequest input = entry.input;
            RunLimits limits = entry.limits;
            if (input.deadline().isPresent()) {
                Duration remaining = Duration.between(now(), input.deadline().get());
                if (remaining.isZero() || remaining.isNegative()) throw new BeforeStartDeadline();
                if (remaining.compareTo(limits.maxDuration()) < 0) limits = limits.toBuilder().maxDuration(remaining).build();
            }
            AgentRequest request = new AgentRequest(List.of(AgentMessage.user(
                    MessageId.of("input_" + entry.turnRef().turnId()), input.content())),
                    input.metadata().orElse(Map.of()), limits);
            final RunLimits appliedLimits = limits;
            AgentRunHandle handle = runner.start(definition, request, new SessionAgentRunner.LocalObserver() {
                @Override public Instant absoluteDeadline() { return entry.authorizedDeadline; }
                @Override public RunControlInbox.OrdinaryPermit acquireOrdinary(Instant deadline, BooleanSupplier cancelled) throws InterruptedException {
                    return AgentSession.this.acquireOrdinary(entry, deadline, cancelled);
                }
                @Override public void wakeOrdinary() { synchronized (lock) { lock.notifyAll(); } }
                @Override public void bound(RunId runId, Instant deadline) {
                    synchronized (lock) {
                        if (entry.outcome != null) {
                            throw new IllegalStateException("Turn closed before execution binding");
                        }
                        if (input.history().isPresent() && input.history().get().kind() == SubmitRequest.History.Kind.EXACT_COMMITTED_HEAD
                                && input.history().get().head().getAsLong() != historyHead) throw new BeforeStartPrecondition();
                        entry.executionId = runId.value();
                        entry.executionDeadline = deadline;
                        entry.boundAt = now();
                        entry.historyHead = historyHead;
                        releaseStartup(entry);
                        append(entry, "turn.bound", null);
                    }
                }
                @Override public List<ToolTextPreviewGroup> toolTextPreviewSources(
                        HarnessStepContext context) {
                    return LocalToolTextSources.resolve(AgentSession.this,entry,context);
                }
                @Override public List<AgentMessage> summarySourcePrefix() {
                    return contextWork == null ? List.of() : contextWork.summarySourcePrefix(entry);
                }
                @Override public Optional<StepSourceResolver> stepSources(){
                    StepSourceResolver base=contextWork!=null?contextWork.sources(entry):memory==null?null:new LocalMemorySources(AgentSession.this,entry);
                    return forkOrigin==null?Optional.ofNullable(base):Optional.of(new LocalForkSources(AgentSession.this,entry,base));
                }
                @Override public Agent stepAgent(Agent base){return childWork==null?base:childWork.tools(base,entry);}
                @Override public void modelCalls(RunModelCallScope scope) {
                    synchronized (lock) {
                        if (!scope.runId().value().equals(entry.executionId))
                            throw new IllegalStateException("Context model scope belongs to another Run");
                        entry.modelCalls = scope;
                    }
                }
                @Override public void step(RunStepBinding binding) {
                    synchronized (lock) {
                        entry.currentStep = binding;
                        if(childWork!=null)childWork.step(entry,binding);
                        if (entry.configuration != null) {
                            if (entry.executionId == null || configurations.get(entry.configuration.digest()) != entry.configuration)
                                throw new IllegalStateException("Original Turn configuration unavailable");
                            var fact = new LinkedHashMap<String,Object>();
                            fact.put("schema", "cfa.local-step-configuration/1");
                            fact.put("sessionRef", Map.of("scope", publicRef.scope(), "sessionId", publicRef.sessionId()));
                            fact.put("turnId", entry.turnRef().turnId());
                            fact.put("submitCommandId", entry.receipt.commandRef().commandId());
                            fact.put("executionId", entry.executionId);
                            fact.put("stepNo", Integer.toString(++entry.configurationSteps));
                            fact.put("snapshotIdentity", binding.snapshotIdentity());
                            fact.put("configurationRef", entry.configuration.digest());
                            fact.put("appliedRunLimits", SessionConfigurationCodec.limits(appliedLimits));
                            entry.stepConfigurationRefs.add(retainPrivate(fact));
                        }
                    }
                }
            });
            startedHandle = handle;
            controlHooks.beforeHandleBinding(handle);
            List<ControlDispatch> dispatches = new ArrayList<>();
            boolean closing;
            synchronized (lock) {
                entry.input = null;
                entry.handle = handle;
                closing = closed;
                for (CommandEntry command : entry.controls) {
                    ControlDispatch dispatch = claim(command, handle);
                    if (dispatch != null) {
                        dispatches.add(dispatch);
                    }
                }
            }
            dispatches.forEach(this::apply);
            if (closing) {
                handle.cancel("Session closed");
            }
            AgentResult result = handle.await();
            TurnStatus status = result.terminalFailure().filter(f -> f.commitOutcomeUnknown()).isPresent()
                    ? TurnStatus.UNKNOWN : switch (result.termination()) {
                case COMPLETED -> TurnStatus.SUCCEEDED;
                case CANCELLED -> TurnStatus.CANCELLED;
                case MODEL_OUTCOME_UNKNOWN, TOOL_OUTCOME_UNKNOWN -> TurnStatus.UNKNOWN;
                default -> TurnStatus.FAILED;
            };
            outcome = new TurnOutcome(entry.turnRef().turnId(), status, result.text(), Optional.of(result.termination()),
                    result
                        .terminalFailure()
                        .map(failure -> failure.reasonCode()), now(), "NOT_REQUESTED");
        } catch (Throwable failure) {
            if (startedHandle != null && entry.handle == null) {
                try {
                    // The Session has not installed its ownership pointer yet,
                    // so explicitly revoke a Run admitted before the binding hook
                    // failed. Cancellation is logical cleanup; the runner owns
                    // eventual physical/provider quiescence and semaphore release.
                    startedHandle.cancel("Session binding failed").toCompletableFuture().join();
                } catch (Throwable cancellationFailure) {
                    if (cancellationFailure != failure) failure.addSuppressed(cancellationFailure);
                }
            }
            // AgentLoopRunner deliberately preserves fatal VM/linkage failures by
            // completing its handle exceptionally. Unwrap that completion here so
            // a Session cannot silently turn an Error into an UNKNOWN Turn while
            // still performing the normal owned-state cleanup below.
            fatalFailure = fatalCause(failure);
            synchronized (lock) {
                boolean neverBound = entry.handle == null;
                boolean expired = failure instanceof BeforeStartDeadline;
                boolean precondition = failure instanceof BeforeStartPrecondition;
                outcome = new TurnOutcome(entry.turnRef().turnId(),
                        expired || precondition ? TurnStatus.FAILED : closed && neverBound ? TurnStatus.CANCELLED : TurnStatus.UNKNOWN, "", Optional.empty(),
                        Optional.of(expired ? "session.deadline-before-start" : precondition ? "session.history-changed-before-start" : closed && neverBound ? "session.closed" : "session.execution-failed"),
                        now(), "NOT_REQUESTED");
            }
        }
        synchronized (lock) {
            releaseStartup(entry);
            entry.input = null;
            entry.outcome = outcome;
            entry.handle = null;
            entry.finalClosed=true;
            if(childWork!=null&&childWork.unresolved(entry)){
                entry.status=TurnStatus.RUNNING;append(entry,"turn.child-blocked",null);lock.notifyAll();
                childBlocked = true;
            } else {
                childBlocked = false;
                entry.status = outcome.status();
                if(childWork!=null&&childWork.failedDisposition(entry)&&entry.status==TurnStatus.SUCCEEDED){entry.outcome=childFailure(outcome);entry.status=TurnStatus.FAILED;}
                active = null;
                append(entry, "turn.completed", null);
                lock.notifyAll();
                for (CommandEntry command : entry.controls) {
                    if (command.disposition.status() == ControlApplicationStatus.PENDING) {
                        dispose(command,
                                command.dispatched ? ControlApplicationStatus.UNKNOWN : ControlApplicationStatus.NOT_APPLIED,
                                command.dispatched ? "TARGET_TERMINATED_BEFORE_ACK" : "TARGET_TERMINATED_BEFORE_APPLICATION");
                    }
                }
            }
        }
        if (childBlocked) {
            if (fatalFailure != null) throw fatalFailure;
            return;
        }
        publishCompletion(entry);
        if (fatalFailure != null) {
            throw fatalFailure;
        }
    }

    private static Error fatalCause(Throwable failure) {
        Throwable current = failure;
        while ((current instanceof CompletionException || current instanceof ExecutionException)
                && current.getCause() != null) {
            current = current.getCause();
        }
        return current instanceof Error error ? error : null;
    }

    private static TurnOutcome childFailure(TurnOutcome original){return new TurnOutcome(original.turnId(),TurnStatus.FAILED,original.text(),original.termination(),Optional.of("CHILD_WORK_NOT_ADOPTED"),original.finishedAt(),original.verification());}
    void finishChildBarrier(TurnEntry entry){
        if(entry.outcome==null||entry.status.terminal()||childWork==null||childWork.unresolved(entry))return;
        if(entry.outcome.status()==TurnStatus.SUCCEEDED)entry.outcome=childFailure(entry.outcome);
        entry.status=entry.outcome.status();if(active==entry)active=null;append(entry,"turn.completed",null);lock.notifyAll();
        for(CommandEntry command:entry.controls)if(command.disposition.status()==ControlApplicationStatus.PENDING)dispose(command,command.dispatched?ControlApplicationStatus.UNKNOWN:ControlApplicationStatus.NOT_APPLIED,command.dispatched?"TARGET_TERMINATED_BEFORE_ACK":"ORIGINAL_RUN_ALREADY_TERMINAL");
        publishCompletion(entry);
    }
    private void releaseStartup(TurnEntry entry) {
        if (entry.startupAdmission) {
            entry.startupAdmission = false;
            if (--entry.ordinaryAdmissions < 0) throw new IllegalStateException("Startup admission underflow");
            lock.notifyAll();
        }
    }

    private static CommandSnapshot snapshot(CommandEntry command) {
        return new CommandSnapshot(command.original, Optional.ofNullable(command.disposition));
    }

    void append(TurnEntry turn, String type, CommandEntry command) {
        revision++;
        events.add(
                new SessionEvent(events.size() + 1L, id, turn == null ? "" : turn.turnRef().turnId(), type, turn == null ? TurnStatus.QUEUED : turn.status, now(),
                        Optional.ofNullable(command).map(AgentSession::snapshot)));
    }

    /**
     * Closes new admission, retains receipts, and attempts every owned cleanup
     * obligation. Cleanup failures are retained for later calls. A concurrent call
     * while cleanup is active fails explicitly; same-thread callback reentry belongs
     * to the original cleanup invocation. Completion does not prove physical provider
     * exit, remote cancellation, or business rollback.
     *
     * @throws IllegalStateException if another thread is still performing cleanup
     */
    @Override
    public void close() {
        List<TurnEntry> owned;
        List<RunModelCallScope> modelScopes;
        synchronized (lock) {
            if (closed) {
                // A callback reentering this same cleanup must not wait for itself.
                if (cleanupThread == Thread.currentThread()) return;
                owned = null;
                modelScopes = List.of();
            } else {
                closed = true;
                cleanupThread = Thread.currentThread();
                owned = List.copyOf(turns.values());
                modelScopes = owned.stream().map(turn -> turn.modelCalls).filter(Objects::nonNull).toList();
                lock.notifyAll();
            }
        }
        if (owned == null) {
            if (!cleanup.isDone()) throw new IllegalStateException("Session cleanup is in progress");
            throwCleanupFailure(cleanup.getNow(null));
            return;
        }
        Throwable failure = null;
        try {
            synchronized (lock) {
                try { ownerClosedAt = now(); }
                catch (RuntimeException | Error problem) { failure = retainCleanupFailure(failure, problem); }
                try { if (childWork != null) childWork.ownerClosed(); }
                catch (RuntimeException | Error problem) { failure = retainCleanupFailure(failure, problem); }
                for (TurnEntry entry : owned) {
                    if (entry.status == TurnStatus.QUEUED) {
                        try { cancelQueued(entry, "session.closed-before-start"); }
                        catch (RuntimeException | Error problem) {
                            failure = retainCleanupFailure(failure, problem);
                            // Admission is closed even when its timestamped outcome cannot be formed.
                            entry.status = TurnStatus.CANCELLED;
                            entry.input = null;
                        }
                    }
                }
                try {
                    SessionEvent event = new SessionEvent(events.size() + 1L, id, "", "session.closed",
                            TurnStatus.CANCELLED, now(), Optional.empty());
                    revision++;
                    ownerClosedRevision = revision;
                    events.add(event);
                } catch (RuntimeException | Error problem) { failure = retainCleanupFailure(failure, problem); }
                try { dispatcher.shutdown(); }
                catch (RuntimeException | Error problem) { failure = retainCleanupFailure(failure, problem); }
                try { if (contextWork != null) contextWork.close(); }
                catch (RuntimeException | Error problem) { failure = retainCleanupFailure(failure, problem); }
                lock.notifyAll();
            }
            for (RunModelCallScope scope : modelScopes) {
                try { scope.revoke("session.owner-closed"); }
                catch (RuntimeException | Error problem) { failure = retainCleanupFailure(failure, problem); }
            }
            try { runner.close(); }
            catch (RuntimeException | Error problem) { failure = retainCleanupFailure(failure, problem); }
            for (TurnEntry entry : owned) {
                TurnOutcome outcome;
                synchronized (lock) { outcome = entry.status.terminal() ? entry.outcome : null; }
                try {
                    if (outcome != null) {
                        entry.completion.completeAsync(() -> outcome);
                    } else if (failure != null) {
                        // No fabricated time or business outcome; observation of this owner failed.
                        Throwable original = failure;
                        entry.completion.completeAsync(() -> {
                            throw new java.util.concurrent.CompletionException(original);
                        });
                    }
                } catch (RuntimeException | Error problem) { failure = retainCleanupFailure(failure, problem); }
            }
        } finally {
            cleanup.complete(failure);
            synchronized (lock) { cleanupThread = null; }
        }
        throwCleanupFailure(failure);
    }

    private static Throwable retainCleanupFailure(Throwable first, Throwable next) {
        if (first == null || first == next) return next;
        if (next instanceof Error && !(first instanceof Error)) {
            next.addSuppressed(first);
            return next;
        }
        first.addSuppressed(next);
        return first;
    }

    private static void throwCleanupFailure(Throwable failure) {
        if (failure instanceof Error fatal) throw fatal;
        if (failure != null) throw (RuntimeException) failure;
    }

    private static void publishCompletion(TurnEntry entry) {
        TurnOutcome value = entry.outcome;
        entry.completion.completeAsync(() -> value);
    }

    interface ControlHooks {
        default void beforeHandleBinding(AgentRunHandle handle) {}

        default CompletionStage<ControlResult> apply(AgentRunHandle handle, String reason) {
            return handle.cancel(reason);
        }
    }

    private record ControlDispatch(CommandEntry command, AgentRunHandle handle) {}

    static final class CommandEntry {
        final TurnEntry turn;
        ControlDisposition disposition;
        boolean dispatched;
        boolean claimClosed;
        long deliveryNo;
        String deliveryExecutionId;
        ControlResult authorityResult;
        long atomicBeforeRevision;
        TurnPauseResponse.Gate pauseGateBefore;
        String evidenceRef;
        ControlObservation.Application.Basis evidenceBasis;

        final CommandReceipt original;
        final CanonicalMaterial intent;
        Instant dispositionAt;
        CommandEntry(TurnEntry turn, ControlDisposition disposition,
                CommandReceipt original, CanonicalMaterial intent) {
            this.turn = turn;
            this.disposition = disposition;
            this.original = original;
            this.intent = intent;
            this.dispositionAt = original.acceptedAt();
        }
    }

    private static final class PauseCause {
        final PauseCauseRef ref;
        final CommandIntentInput.IntentActor actor;
        final CommandEntry add;
        CommandEntry release;
        PauseCause(PauseCauseRef ref, CommandIntentInput.IntentActor actor, CommandEntry add) {
            this.ref = ref; this.actor = actor; this.add = add;
        }
    }

    static final class TurnEntry {
        final CommandReceipt receipt;
        private final CompletableFuture<TurnOutcome> completion = new CompletableFuture<>();
        private final List<CommandEntry> controls = new ArrayList<>();
        SubmitRequest input;
        final Optional<MemoryUse> memoryUse;
        final Optional<ContextUse> contextUse;
        Runnable contextAuthorization=()->{throw rejected("REQUIRED_GUARANTEE_UNSUPPORTED");};
        PreparedSourceContext contextPrepared;
        LocalContextOperations.Work contextAdopted;
        long contextAdoptionRevision;
        Runnable memoryAuthorization=()->{throw rejected("REQUIRED_GUARANTEE_UNSUPPORTED");};
        LocalSourcePermit sourcePermit;
        final SessionConfiguration configuration;
        final RunLimits limits;
        int configurationSteps;
        final List<String> stepConfigurationRefs = new ArrayList<>();
        Instant boundAt;
        long historyHead;
        String executionId;
        RunModelCallScope modelCalls;
        Instant authorizedDeadline,executionDeadline;
        Runnable childAuthorization=()->{throw rejected("CHILD_AUTHORITY_UNAVAILABLE");};
        boolean finalClosed;
        long workRevision;
        RunStepBinding currentStep;
        final Map<String, ToolProvenance> toolSources = new LinkedHashMap<>();
        TurnStatus status = TurnStatus.QUEUED;
        AgentRunHandle handle;
        TurnOutcome outcome;
        private boolean firstCancelAdmitted;
        CommandEntry stopCommand;
        private final Map<CommandRef, PauseCause> pauseCauses = new LinkedHashMap<>();
        private long causeRevision;
        private long ordinaryAdmissions;
        private boolean startupAdmission;

        TurnRef turnRef() {
            return ((CommandReceipt.TurnAccepted) receipt.result()).turnRef();
        }

        private TurnEntry(CommandReceipt receipt, SubmitRequest input, SessionConfiguration configuration) {
            this.receipt = receipt;
            this.input = input;this.memoryUse=input.memory();this.contextUse=input.context();
            this.configuration = configuration;
            this.limits = configuration == null ? RunLimits.defaults() : configuration.runLimits();
        }
    }

    // Captured once from the actual Run/Step at the original proposal commit; null fields mean
    // unavailable provenance, never a future permission to reconstruct from the current Step.
    record ToolProvenance(long proposalSequence, String executionId,
            EffectKind kind, Boolean dispatchable) {}

    private static final class BeforeStartPrecondition extends RuntimeException { private static final long serialVersionUID = 1L; }

    private static final class BeforeStartDeadline extends RuntimeException { private static final long serialVersionUID = 1L; }

    // Causal validation belongs to AgentTranscript. Resolve this exact journal occurrence,
    // not a Provider ID reused by a later Run, or the Run that writes a recovered result.
    SessionEntry toolProposal(SessionEntry result, List<SessionEntry> pending) {
        if (result.message().role() != MessageRole.TOOL) return null;
        for (var source : List.of(pending, committed)) {
            for (int i = source.size() - 1; i >= 0; i--) {
                var candidate = source.get(i);
                if (candidate.sequence() >= result.sequence()) continue;
                if (candidate.message().role() == MessageRole.TOOL) continue;
                long offset = result.sequence() - candidate.sequence() - 1;
                var calls = candidate.message().toolCalls();
                if (offset < 0 || offset >= calls.size()) return null;
                var call = calls.get(Math.toIntExact(offset));
                return result.message().inResponseTo().filter(call.id()::equals).isPresent()
                    ? candidate : null;
            }
        }
        return null;
    }

    private final class OwnedStore implements SessionStore {
        @Override public CompletionStage<SessionHead> head(SessionId session) {
            synchronized (lock) { return journal.head(session); }
        }
        @Override public CompletionStage<SessionPage> page(SessionCursor cursor, int max) {
            synchronized (lock) { return journal.page(cursor, max); }
        }
        @Override public CompletionStage<SessionCommit> append(SessionId session, long expected, List<SessionEntry> entries) {
            synchronized (lock) {synchronized(memory==null?lock:memory.lock){
                for(var value:entries){String boundary=value.metadata().get("causalBoundary");var original=turns.values().stream().filter(t->value.runId().value().equals(t.executionId)).findFirst().orElse(null);if(original!=null&&(memory!=null||contextWork!=null||forkOrigin!=null)&&Set.of("tool-intent","final","finalization-continuation").contains(boundary)){
                    if(original.sourcePermit==null)throw new SessionAppendRejectedException("memory.provenance-unavailable","Original Step source permit is missing");
                    var decision=original.sourcePermit.beforeCausalAppend(switch(boundary){case "tool-intent"->LocalSourcePermit.CausalBoundary.TOOL_INTENT;case "final"->LocalSourcePermit.CausalBoundary.FINAL;default->LocalSourcePermit.CausalBoundary.CONTINUATION;},entries);
                    if(decision.outcome()!=AdmissionDecision.Outcome.ACCEPT)throw new SessionAppendRejectedException(decision.reasonCode(),decision.explanation());
                }}
                // This owner borrows only its final in-memory store: completion is synchronous and no user callback runs here.
                for(SessionEntry entry:entries)if("final".equals(entry.metadata().get("causalBoundary"))){
                    TurnEntry turn=turns.values().stream().filter(t->entry.runId().value().equals(t.executionId)).findFirst().orElse(null);
                    if(turn!=null){if(childWork!=null)childWork.beforeFinal(turn);else turn.finalClosed=true;}
                }
                Map<MessageId,LocalMemorySources.OwnedLineage> stagedLineage=new LinkedHashMap<>();
                if(memory!=null||contextWork!=null)for(var value:entries){
                    var original=turns.values().stream().filter(t->value.runId().value().equals(t.executionId)).findFirst().orElse(null);
                    String sourceRef=null;
                    if(value.message().role()==MessageRole.USER&&"input".equals(value.metadata().get("causalBoundary")))sourceRef=StepSourceEvidence.NONE.digest();
                    else if(value.message().role()==MessageRole.TOOL){var proposal=toolProposal(value,entries);if(proposal!=null){var old=memoryLineage.get(proposal.message().id());if(old==null)old=stagedLineage.get(proposal.message().id());if(old!=null)sourceRef=old.sourceEvidenceRef();}}
                    else if(original!=null&&original.sourcePermit!=null)sourceRef=original.sourcePermit.sourceEvidence().digest();
                    if(sourceRef!=null)stagedLineage.put(value.message().id(),LocalMemorySources.committed(AgentSession.this,value,sourceRef));
                }
                var result = journal.append(session, expected, entries);
                var future = result.toCompletableFuture();
                if (!future.isDone()) throw new IllegalStateException("Owner store must complete synchronously");
                if (!future.isCompletedExceptionally()) {
                    var proof = future.join();
                    for (SessionEntry entry : entries) {
                        TurnEntry original = turns.values().stream()
                            .filter(turn -> entry.runId().value().equals(turn.executionId)).findFirst().orElse(null);
                        if (original == null) continue; // Missing original provenance stays unavailable; never borrow the active Run.
                        String bits = entry.metadata().getOrDefault("toolDispatchableCalls", "");
                        for (int i = 0; i < entry.message().toolCalls().size(); i++) {
                            var call = entry.message().toolCalls().get(i);
                            var tool = original.currentStep == null ? Optional.<Tool>empty()
                                : original.currentStep.agent().findTool(call.toolName());
                            Boolean dispatchable = bits.length() == entry.message().toolCalls().size()
                                && (bits.charAt(i) == '0' || bits.charAt(i) == '1') ? bits.charAt(i) == '1' : null;
                            original.toolSources.putIfAbsent(call.id().value(), new ToolProvenance(entry.sequence(),
                                entry.runId().value(), tool.map(Tool::effectKind).orElse(null), dispatchable));
                        }
                    }
                    Instant observed = now();
                    for (SessionEntry entry : entries) committedAt.put(entry.sequence(), observed);
                    memoryLineage.putAll(stagedLineage);
                    committed.addAll(entries);
                    if(childWork!=null)for(SessionEntry entry:entries)childWork.committed(entry);
                    historyHead = proof.head().version();
                    if (active != null && !entries.isEmpty()) {
                        if (active.executionId == null) {
                            active.executionId = entries.get(0).runId().value();
                            active.boundAt = now();
                            active.historyHead = expected;
                        }
                        AgentSession.this.append(active, "turn.committed", null);
                    }
                }
                return result;
            }}
        }
    }
}
