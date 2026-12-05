package io.github.ohyusu.longo.harness.session;

import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.SessionSnapshot;
import io.github.ohyusu.longo.api.error.ErrorInfo;
import io.github.ohyusu.longo.api.profile.EffectiveProfile;
import io.github.ohyusu.longo.api.profile.ProfileOffer;
import io.github.ohyusu.longo.api.session.*;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.IntentActor;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/** Borrowed process-local access to the original Harness owner and Session authorities. */
public final class LocalSessionAccess implements SessionAccess {
    /**
     * Current-permission vocabulary for the trusted first-party access seam.
     * A permission value does not authenticate a caller; the bound predicate supplies
     * the current authorization decision.
     */
    public enum Permission {
        /** Admit a new Session in the original owner partition. */
        CREATE_SESSION,
        /** Derive a Session from an exact original history cut. */
        FORK_SESSION,
        /** Admit new Turn input. */
        SUBMIT,
        /** Admit use of original Memory under its current source authority. */
        USE_MEMORY,
        /** Admit an original contribution to a Memory scope. */
        CONTRIBUTE_MEMORY,
        /** Admit revocation of an original Memory source binding. */
        REVOKE_MEMORY_SOURCE,
        /** Admit preparation of Context work for the original Session. */
        PREPARE_CONTEXT,
        /** Admit cancellation of original Context work. */
        CANCEL_CONTEXT_WORK,
        /** Admit use of original prepared Context. */
        USE_CONTEXT,
        /** Admit submission through the original bounded child-work adapter. */
        SUBMIT_CHILD,
        /** Admit settlement of an original child-work result. */
        SETTLE_CHILD_WORK,
        /** Admit conditional defaults updates for later Turns. */
        UPDATE_SESSION,
        /** Admit a cancellation intent for an existing Turn. */
        CANCEL_TURN,
        /** Admit a USER pause cause for a Turn. */
        PAUSE_TURN,
        /** Admit release of an exact USER pause cause. */
        RESUME_TURN,
        /** Admit a response to an existing interaction. */
        RESPOND,
        /** Admit the boundary that closes new work. */
        CLOSE_NEW_WORK,
        /** Admit the boundary that seals new commands. */
        SEAL_COMMANDS,
        /** Read currently authorized observations or retained material. */
        READ }
    private final Owner owner;
    private final Partition partition;
    private final Predicate<Permission> authorized;

    private LocalSessionAccess(Owner owner, Partition partition, Predicate<Permission> authorized) {
        this.owner = owner;
        this.partition = partition;
        this.authorized = Objects.requireNonNull(authorized, "currentAuthority");
    }

    /**
     * The original owner-held parent index for process-local Session authorities.
     *
     * <p>This index partitions authenticated actor and owner-binding identities. It
     * does not replace each Session's command ledger or own a second execution loop.</p>
     */
    public static final class Owner {
        private final IntFunction<AgentSession> open;
        private final Clock clock;
        private final Object lifecycleLock;
        private final String incarnation = id("owner");
        private final String assembly = id("assembly");
        private final IntentActor directActor = new IntentActor("cfa-local", incarnation, CommandIntentInput.ActorKind.SERVICE);
        private final String directBinding = id("binding");
        private final Map<OwnerKey, Partition> partitions = new LinkedHashMap<>();
        private volatile boolean closed;
        private final int maxSessionUpdates;
        private final int maxSessionPauseCauses;
        private final ChildSessionRuntime children;
        private final MemoryOptions memoryOptions;
        private final ContextOptions contextOptions;
        private final EffectiveProfile.ForkLimits forks;
        private HttpDomain httpDomain;

        /**
         * Creates a profile-one owner index using a private lifecycle monitor.
         *
         * @param open original owner callback that opens a Session for the supplied lifetime Turn bound
         * @param clock borrowed clock used for authority observation times
         */
        public Owner(IntFunction<AgentSession> open, Clock clock) {
            this(open, clock, new Object());
        }
        /**
         * Uses the original owner's lifecycle monitor throughout CREATE admission.
         *
         * @param open original owner callback that opens a Session for the supplied lifetime Turn bound
         * @param clock borrowed clock used for authority observation times
         * @param lifecycleLock original owner monitor shared with lifecycle closure
         */
        public Owner(IntFunction<AgentSession> open, Clock clock, Object lifecycleLock) {
            this(open, clock, lifecycleLock, 0);
        }
        /**
         * Configures the original owner's independent defaults-update allowance.
         * Zero omits Session updates; a positive allowance declares their independent capacity.
         *
         * @param open original owner callback that opens a Session for the supplied lifetime Turn bound
         * @param clock borrowed clock used for authority observation times
         * @param lifecycleLock original owner monitor shared with lifecycle closure
         * @param maxSessionUpdates lifetime Session update allowance, from zero to 1024
         */
        public Owner(IntFunction<AgentSession> open, Clock clock, Object lifecycleLock, int maxSessionUpdates) {
            this(open, clock, lifecycleLock, maxSessionUpdates, 0);
        }
        /**
         * Configures update and pause-cause allowances for the original owner.
         * Each admitted USER pause cause retains its own reserved release capacity.
         *
         * @param open original owner callback that opens a Session for the supplied lifetime Turn bound
         * @param clock borrowed clock used for authority observation times
         * @param lifecycleLock original owner monitor shared with lifecycle closure
         * @param maxSessionUpdates lifetime Session update allowance, from zero to 1024
         * @param maxSessionPauseCauses lifetime USER pause-cause allowance, independently from zero to 1024
         */
        public Owner(IntFunction<AgentSession> open, Clock clock, Object lifecycleLock, int maxSessionUpdates, int maxSessionPauseCauses) {
            this(open,clock,lifecycleLock,maxSessionUpdates,maxSessionPauseCauses,null);
        }
        /**
         * Explicitly enables the bounded child adapter for this original owner.
         *
         * @param open original owner callback opening a Session with the supplied lifetime Turn bound
         * @param clock borrowed clock for authority observation times
         * @param lifecycleLock original owner monitor shared with lifecycle closure
         * @param maxSessionUpdates independent lifetime Session update allowance from zero through 1024
         * @param maxSessionPauseCauses independent lifetime USER pause-cause allowance from zero through 1024
         * @param childOptions bounded child-work adapter options, or null to leave it disabled
         */
        public Owner(IntFunction<AgentSession> open,Clock clock,Object lifecycleLock,int maxSessionUpdates,int maxSessionPauseCauses,ChildSessionOptions childOptions) {
            this(open,clock,lifecycleLock,maxSessionUpdates,maxSessionPauseCauses,childOptions,null);
        }
        /**
         * Explicit Memory opt-in, independent of update, pause and child options.
         *
         * @param open original owner callback opening a Session with the supplied lifetime Turn bound
         * @param clock borrowed clock for authority observation times
         * @param lifecycleLock original owner monitor shared with lifecycle closure
         * @param maxSessionUpdates independent lifetime Session update allowance from zero through 1024
         * @param maxSessionPauseCauses independent lifetime USER pause-cause allowance from zero through 1024
         * @param childOptions bounded child-work adapter options, or null to leave it disabled
         * @param memoryOptions explicit original Memory options, or null to leave Memory disabled
         */
        public Owner(IntFunction<AgentSession> open,Clock clock,Object lifecycleLock,int maxSessionUpdates,int maxSessionPauseCauses,ChildSessionOptions childOptions,MemoryOptions memoryOptions) {
            this(open,clock,lifecycleLock,maxSessionUpdates,maxSessionPauseCauses,childOptions,memoryOptions,null);
        }
        /**
         * Explicit Context opt-in, independent of update, pause, child and Memory options.
         *
         * @param open original owner callback opening a Session with the supplied lifetime Turn bound
         * @param clock borrowed clock for authority observation times
         * @param lifecycleLock original owner monitor shared with lifecycle closure
         * @param maxSessionUpdates independent lifetime Session update allowance from zero through 1024
         * @param maxSessionPauseCauses independent lifetime USER pause-cause allowance from zero through 1024
         * @param childOptions bounded child-work adapter options, or null to leave it disabled
         * @param memoryOptions explicit original Memory options, or null to leave Memory disabled
         * @param contextOptions explicit Context preparation options, or null to leave preparation disabled
         */
        public Owner(IntFunction<AgentSession> open,Clock clock,Object lifecycleLock,int maxSessionUpdates,int maxSessionPauseCauses,ChildSessionOptions childOptions,MemoryOptions memoryOptions,ContextOptions contextOptions) {
            this(open,clock,lifecycleLock,maxSessionUpdates,maxSessionPauseCauses,childOptions,memoryOptions,contextOptions,null);
        }
        /**
         * Explicit bounded history fork support; other capabilities remain independently configured.
         *
         * @param open original owner callback opening a Session with the supplied lifetime Turn bound
         * @param clock borrowed clock for authority observation times
         * @param lifecycleLock original owner monitor shared with lifecycle closure
         * @param maxSessionUpdates independent lifetime Session update allowance from zero through 1024
         * @param maxSessionPauseCauses independent lifetime USER pause-cause allowance from zero through 1024
         * @param childOptions bounded child-work adapter options, or null to leave it disabled
         * @param memoryOptions explicit original Memory options, or null to leave Memory disabled
         * @param contextOptions explicit Context preparation options, or null to leave preparation disabled
         * @param forks supported bounded history-fork limits, or null to leave forks disabled
         */
        public Owner(IntFunction<AgentSession> open,Clock clock,Object lifecycleLock,int maxSessionUpdates,int maxSessionPauseCauses,ChildSessionOptions childOptions,MemoryOptions memoryOptions,ContextOptions contextOptions,EffectiveProfile.ForkLimits forks) {
            if(forks!=null && (forks.maxDepth()>LocalSessionForks.LOCAL_LIMITS.maxDepth()
                    ||forks.maxSourceFacts()>LocalSessionForks.LOCAL_LIMITS.maxSourceFacts()
                    ||forks.maxSourceMessages()>LocalSessionForks.LOCAL_LIMITS.maxSourceMessages()
                    ||forks.maxSourceBytes()>LocalSessionForks.LOCAL_LIMITS.maxSourceBytes()))throw new IllegalArgumentException("Local fork limits exceed this implementation");
            this.forks=forks;
            this.contextOptions=contextOptions;
            this.memoryOptions=memoryOptions;
            this.children=childOptions==null?null:new ChildSessionRuntime(childOptions);
            if (maxSessionPauseCauses < 0 || maxSessionPauseCauses > 1024)
                throw new IllegalArgumentException("Session pause allowance bound");
            this.maxSessionPauseCauses = maxSessionPauseCauses;
            if (maxSessionUpdates < 0 || maxSessionUpdates > 1024) throw new IllegalArgumentException("Session update allowance bound");
            this.maxSessionUpdates = maxSessionUpdates;
            this.open = Objects.requireNonNull(open, "open");
            this.clock = Objects.requireNonNull(clock, "clock");
            this.lifecycleLock = Objects.requireNonNull(lifecycleLock, "lifecycleLock");
        }
        /**
         * Returns access for the owner's direct embedded actor and binding.
         * This trusted local path admits the owner's own permission decisions.
         *
         * @return borrowed direct access with an unrestricted local permission predicate
         */
        public LocalSessionAccess access() { return access(directActor, directBinding, ignored -> true); }
        /**
         * Retains or reuses the original partition for a trusted actor and owner binding.
         *
         * <p>At most 64 partitions are retained. The caller authenticates the identities;
         * current permission is supplied separately and is rechecked during access.</p>
         *
         * @param actor authenticated actor identity
         * @param ownerBindingRef nonempty authenticated owner-binding identity of at most 256 characters
         * @param currentAuthority nonblocking predicate for the caller's current permission
         * @return borrowed access using that exact partition and predicate
         */
        public synchronized LocalSessionAccess access(IntentActor actor, String ownerBindingRef,
                Predicate<Permission> currentAuthority) {
            Objects.requireNonNull(actor, "actor");
            Objects.requireNonNull(ownerBindingRef, "ownerBindingRef");
            if (ownerBindingRef.isEmpty() || ownerBindingRef.length() > 256) throw new IllegalArgumentException("Owner binding bound");
            if (closed) throw readFailure("SCOPE_UNAVAILABLE");
            OwnerKey key = new OwnerKey(actor, ownerBindingRef);
            Partition p = partitions.get(key);
            if (p == null) {
                if (partitions.size() >= 64) throw readFailure("OBSERVATION_CAPACITY");
                p = new Partition(key, id("parent"),memoryOptions!=null);
                partitions.put(key, p);
            }
            return new LocalSessionAccess(this, p, currentAuthority);
        }
        /**
         * Binds this owner to one exact HTTP domain and rejects a different later domain.
         *
         * @param tenant exact authenticated tenant identity
         * @param application exact authenticated application identity
         */
        public void bindDomain(String tenant, String application) {
            HttpDomain exact = new HttpDomain(WireScalars.opaqueRef(tenant, "tenant"), WireScalars.opaqueRef(application, "application"));
            synchronized (lifecycleLock) {
                if (httpDomain != null && !httpDomain.equals(exact))
                    throw new IllegalArgumentException("Local authority is already bound to another HTTP domain");
                httpDomain = exact;
            }
        }
        /**
         * Ends access under the original lifecycle monitor.
         * The HarnessAgent remains responsible for cleaning up its owned runners.
         */
        public void end() { synchronized (lifecycleLock) { closed = true; } List<Partition> all; synchronized(this){all=List.copyOf(partitions.values());}for(var p:all)if(p.memory!=null)p.memory.close();if(children!=null)children.close(); }
        Instant now() { return clock.instant().truncatedTo(ChronoUnit.MICROS); }
    }
    private record HttpDomain(String tenant, String application) {}
    private record OwnerKey(IntentActor actor, String binding) {}
    private static final class Partition {
        final OwnerKey owner;
        final String scope;
        final Map<String, Creation> creations = new LinkedHashMap<>();
        final Map<SessionRef, AgentSession> sessions = new LinkedHashMap<>();
        final SnapshotBudget snapshots = new SnapshotBudget();
        long revision;
        final LocalMemoryProjection memory;
        Partition(OwnerKey owner, String scope,boolean enabled) { this.owner = owner; this.scope = scope;this.memory=enabled?new LocalMemoryProjection(new MemoryScopeRef(id("memory"))):null; }
    }
    private record Creation(CanonicalMaterial intent, CommandReceipt receipt) {}

    @Override public CompletionStage<ParentScopeView> creationScope() {
        return read(() -> {
            synchronized (partition) {
                check(Permission.READ);
                var profile = profile(128,32,262_144);
                return ParentScopeView.of(partition.scope, parentCut(), ReceiptCoverage.of(partition.revision),
                    List.of(ProfileOffer.of(profile.value().id(), profile.value().capabilities(), profile.value().guarantees())));
            }
        });
    }

    @Override public CompletionStage<CommandReply<CommandReceipt.SessionCreated>> createSession(
            ParentScopeRef scope, CreateSessionRequest request, CommandKey key) {
        CommandLookupRef lookup = CommandLookupRef.of(scope.value(), key);
        return command(lookup, CommandReceipt.SessionCreated.class, () -> {
            synchronized (owner.lifecycleLock) {
            synchronized (partition) {
                check(Permission.CREATE_SESSION);
                if (!partition.scope.equals(scope.value())) throw readFailure("SCOPE_UNAVAILABLE");
                var intent = CommandIntentCodec.encode(new CommandIntentInput.CreateSession(partition.scope, partition.owner.actor(),
                    createRequest(request), Optional.empty()));
                Creation previous = partition.creations.get(key.value());
                if (previous != null) {
                    if (!previous.intent().digest().equals(intent.digest())) throw new SessionCommandConflictException();
                    return previous.receipt();
                }
                var plan = creationPlan(request);
                AgentSession session = newSession(plan);
                EffectiveProfile profile = plan.profile();
                var receipt = CommandReceipt.of(CommandRef.of(partition.scope, id("command")),
                    CommandReceipt.Kind.CREATE_SESSION,
                    IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION, intent.digest()), partition.revision + 1,
                    owner.now(), profile, CommandReceipt.SessionCreated.of(session.publicRef));
                partition.creations.put(key.value(), new Creation(intent, receipt));
                partition.sessions.put(session.publicRef, session);
                partition.revision++;
                return receipt;
            }
            }
        });
    }

    private EffectiveProfile profile(int turns,int queued,long bytes) {
        var base=LocalProfiles.create(owner.incarnation,turns,queued,bytes,owner.maxSessionUpdates,owner.maxSessionPauseCauses,owner.children==null?0:owner.children.options.maxChildSessions(),owner.children==null?0:owner.children.options.maxChildGoals(),owner.memoryOptions!=null,owner.contextOptions);
        return owner.forks==null?base:EffectiveProfile.withSessionForks(base,owner.forks);
    }
    private record CreationPlan(int turns,EffectiveProfile profile) {}
    private CreationPlan creationPlan(CreateSessionRequest request) {
        if (request.releaseRef().isPresent()) throw new SessionCommandRejectedException("MATERIAL_UNAVAILABLE");
        int turns = 128, queued = 32; long bytes = 262_144;
        if (request.requestedLimits().isPresent()) {
            var limits = request.requestedLimits().get();
            long requestedTurns = limits.maxAcceptedTurns().orElse(turns);
            long requestedQueued = limits.maxQueuedTurns().orElse(Math.min(queued, requestedTurns));
            bytes = limits.maxInputBytesPerCommand().orElse(bytes);
            if (requestedTurns > 128 || requestedQueued > Math.min(32, requestedTurns) || bytes > 262_144)
                throw new SessionCommandRejectedException("PRECONDITION_FAILED");
            turns = (int) requestedTurns;
            queued = (int) requestedQueued;
        }
        EffectiveProfile profile = profile(turns,queued,bytes);
        if (request.requiredGuarantees().isPresent() && !profile.value().guarantees().containsAll(request.requiredGuarantees().get()))
            throw new SessionCommandRejectedException("REQUIRED_GUARANTEE_UNSUPPORTED");
        return new CreationPlan(turns,profile);
    }
    private AgentSession newSession(CreationPlan plan) {
        // No model, tool, or Session runner is started by creation.
        AgentSession session = owner.open.apply(plan.turns());
        session.bindPublic(owner.incarnation, owner.assembly, partition.owner.actor(), plan.profile());
        if(owner.children!=null)session.childWork=new LocalChildWork(session,owner.children);
        session.memory=partition.memory;
        if(owner.contextOptions!=null)session.contextWork=new LocalContextOperations(session,owner.contextOptions);
        session.initializeMemory();
        session.views.budget = partition.snapshots;
        return session;
    }
    @Override public CompletionStage<CommandReply<CommandReceipt.SessionForked>> forkSession(
            ParentScopeRef scope,ForkSessionRequest request,CommandKey key) {
        var lookup=CommandLookupRef.of(scope.value(),key);
        return command(lookup,CommandReceipt.SessionForked.class,()->{
            synchronized(owner.lifecycleLock){ synchronized(partition){
                check(Permission.FORK_SESSION); check(Permission.CREATE_SESSION); check(Permission.READ);
                if(!partition.scope.equals(scope.value()))throw readFailure("SCOPE_UNAVAILABLE");
                var intent=CommandIntentCodec.encode(new CommandIntentInput.ForkSession(partition.scope,partition.owner.actor(),request,Optional.empty()));
                var previous=partition.creations.get(key.value());
                if(previous!=null){
                    if(!previous.intent().digest().equals(intent.digest()))throw new SessionCommandConflictException();
                    return previous.receipt();
                }
                if(owner.forks==null)throw new SessionCommandRejectedException("REQUIRED_GUARANTEE_UNSUPPORTED");
                var source=partition.sessions.get(request.source());
                if(source==null)throw readFailure("NOT_FOUND");
                var plan=creationPlan(request.target());
                synchronized(source.lock){
                    var frozen=LocalSessionForks.freeze(source,request,plan.profile(),forkReadFence());
                    AgentSession target=newSession(plan);
                    frozen.install(target);
                    var receipt=CommandReceipt.of(CommandRef.of(partition.scope,id("command")),CommandReceipt.Kind.FORK_SESSION,
                        IntentFingerprint.of(CommandIntentCodec.INTENT_VERSION,intent.digest()),partition.revision+1,owner.now(),plan.profile(),
                        new CommandReceipt.SessionForked(target.publicRef,frozen.source,target.historyHead));
                    partition.creations.put(key.value(),new Creation(intent,receipt));
                    partition.sessions.put(target.publicRef,target); partition.revision++;
                    return receipt;
                }
            }}
        });
    }
    Runnable forkReadFence(){return ()->check(Permission.READ);}

    @Override public CompletionStage<CommandLookup> creationCommand(CommandLookupRef lookup) {
        return read(() -> {
            synchronized (partition) {
                check(Permission.READ);
                if (!partition.scope.equals(lookup.scope())) throw readFailure("SCOPE_UNAVAILABLE");
                var old = partition.creations.get(lookup.key().value());
                ReadCut cut = parentCut();
                return old == null ? CommandLookup.absent(partition.scope, cut, ReceiptCoverage.of(partition.revision))
                    : CommandLookup.found(partition.scope, cut, ReceiptCoverage.of(partition.revision), CommandView.of(old.receipt(), Optional.empty()));
            }
        });
    }

    @Override public SessionHandle session(SessionRef ref) { return new Handle(Objects.requireNonNull(ref, "ref")); }

    private AgentSession resolve(SessionRef ref, Permission permission) {
        check(permission);
        synchronized (partition) {
            AgentSession session = partition.sessions.get(ref);
            if (session == null) throw readFailure("NOT_FOUND");
            return session;
        }
    }
    private <T> T observe(SessionRef ref, Function<AgentSession,T> action) {
        AgentSession session = resolve(ref, Permission.READ);
        synchronized (session.lock) { check(Permission.READ); if(session.forkOrigin!=null)session.forkOrigin.requireCurrent(); return action.apply(session); }
    }
    private LocalMemoryProjection.ResolvedSource source(MemorySourceRef ref){
        SessionRef original=ref instanceof MemorySourceRef.SubmissionSource x?x.session():((MemorySourceRef.OutputSource)ref).turn().sessionRef();
        return observe(original,s->LocalMemoryProjection.resolve(s,ref));
    }
    private void check(Permission permission) {
        if (owner.closed) throw readFailure("SCOPE_UNAVAILABLE");
        if (!authorized.test(permission)) throw readFailure("FORBIDDEN");
    }
    private ReadCut parentCut() { return ReadCut.of(partition.scope, partition.revision, "owner-view", owner.now()); }

    /**
     * Reads exact retained public-material bytes rooted in one currently authorized Session.
     *
     * @param session complete original Session identity
     * @param ref typed material identity retained by that Session
     * @return stage yielding the retained material bytes
     */
    public CompletionStage<byte[]> contentBytes(SessionRef session, PublicMaterialRef ref) {
        return read(() -> observe(session, s -> s.views.bytes(ref)));
    }
    /**
     * Resolves one exact Session scope and its retained material.
     * The lookup never searches all owner Sessions by digest alone, and READ permission
     * is rechecked on the original Session.
     *
     * @param exactSessionScope exact scope of a Session in this actor's partition
     * @param digest identity of material retained by that Session
     * @return stage yielding bytes from the resolved Session
     */
    public CompletionStage<byte[]> readContent(String exactSessionScope, String digest) {
        return read(() -> {
            SessionRef ref;
            synchronized (partition) {
                check(Permission.READ);
                ref = partition.sessions.keySet().stream().filter(s -> s.scope().equals(exactSessionScope)).findFirst()
                    .orElseThrow(() -> readFailure("NOT_FOUND"));
            }
            AgentSession session = resolve(ref, Permission.READ);
            // The view captures retained identities under the owner lock and reads
            // original Host evidence outside it, then rechecks current READ.
            return session.views.bytes(digest, () -> { check(Permission.READ); if(session.forkOrigin!=null)session.forkOrigin.requireCurrent(); });
        });
    }
    /**
     * Reads a fixed output collection through the original Session authority.
     *
     * @param turn complete Turn identity
     * @param token opaque output-page token from the original observation
     * @param page explicit page bound
     * @return stage yielding the associated output page
     */
    public CompletionStage<OutputPage> outputs(TurnRef turn, String token, PageReadLimits page) {
        return read(() -> observe(turn.sessionRef(), s -> s.views.outputs(turn, token, page)));
    }
    /**
     * Reads fixed effect knowledge without dispatching or upgrading an uncertain effect.
     *
     * @param turn complete Turn identity
     * @param token opaque effect-page token from the original observation
     * @param page explicit page bound
     * @return stage yielding the associated effect page
     */
    public CompletionStage<EffectPage> effects(TurnRef turn, String token, PageReadLimits page) {
        return read(() -> observe(turn.sessionRef(), s -> s.views.effects(turn, token, page)));
    }
    /**
     * Reads an event continuation after rechecking current Session READ permission.
     *
     * @param session complete original Session identity
     * @param token opaque event continuation token
     * @param page explicit page bound
     * @return stage yielding the ordered event page
     */
    public CompletionStage<EventPage> events(SessionRef session, String token, PageReadLimits page) {
        return read(() -> observe(session, s -> s.views.events(token, page)));
    }
    /**
     * Reads a page belonging to one retained Session snapshot under current READ permission.
     *
     * @param session complete original Session identity
     * @param snapshotRef opaque identity of the original retained snapshot
     * @param pageRef opaque page reference within that snapshot
     * @return stage yielding the fixed snapshot page
     */
    public CompletionStage<SnapshotPage> snapshotPage(SessionRef session, String snapshotRef, String pageRef) {
        return read(() -> observe(session, s -> s.views.snapshotPage(snapshotRef, pageRef)));
    }

    private final class Handle implements SessionHandle {
        final SessionRef ref;
        volatile boolean detached;
        Handle(SessionRef ref) { this.ref = ref; }
        @Override public SessionRef ref() { return ref; }
        void attached() { if (detached) throw ReadFailure.of(ReadFailure.Reason.DETACHED); }
        <T> CompletionStage<T> observeHandle(Function<AgentSession,T> action) {
            return read(() -> { attached(); return observe(ref, action); });
        }
        <R extends CommandReceipt.Result> CompletionStage<CommandReply<R>> send(
                CommandKey key, Permission permission, Class<R> type, Function<AgentSession,CommandReceipt> action) {
            return LocalSessionAccess.command(CommandLookupRef.of(ref.scope(), key), type, () -> {
                attached(); AgentSession session = resolve(ref, permission);
                // Admission rechecks the same nonblocking authority callback inside the original Session lock.
                return action.apply(session);
            });
        }
        @Override public CompletionStage<ContextStateResponse> contextState(){return observeHandle(s->{if(s.contextWork==null)throw readFailure("OBSERVATION_UNAVAILABLE");return s.contextWork.state();});}
        @Override public CompletionStage<ContextWorkResponse> contextWork(CommandRef preparation) {
            return read(() -> {
                attached();
                AgentSession session = resolve(ref, Permission.READ);
                LocalContextOperations context;
                synchronized (session.lock) {
                    attached(); check(Permission.READ);
                    if (session.forkOrigin != null) session.forkOrigin.requireCurrent();
                    context = session.contextWork;
                    if (context == null) throw readFailure("OBSERVATION_UNAVAILABLE");
                }
                return context.observe(preparation, () -> {
                    attached(); check(Permission.READ);
                    if (session.forkOrigin != null) session.forkOrigin.requireCurrent();
                    if (session.contextWork != context) throw readFailure("OBSERVATION_UNAVAILABLE");
                });
            });
        }
        @Override public CompletionStage<CommandReply<CommandReceipt.ContextWorkAccepted>> prepareContext(ContextPreparationRequest request,CommandKey key){return send(key,Permission.PREPARE_CONTEXT,CommandReceipt.ContextWorkAccepted.class,s->{if(s.contextWork==null)throw new SessionCommandRejectedException("REQUIRED_GUARANTEE_UNSUPPORTED");return s.contextWork.prepare(request,key.value(),partition.owner.actor(),()->check(Permission.PREPARE_CONTEXT),()->check(Permission.USE_CONTEXT),()->check(Permission.USE_MEMORY));});}
        @Override public CompletionStage<CommandReply<CommandReceipt.ContextWorkTargeted>> cancelContextWork(CommandRef preparation,CommandKey key){return send(key,Permission.CANCEL_CONTEXT_WORK,CommandReceipt.ContextWorkTargeted.class,s->{if(s.contextWork==null)throw new SessionCommandRejectedException("REQUIRED_GUARANTEE_UNSUPPORTED");return s.contextWork.cancel(preparation,key.value(),partition.owner.actor(),()->check(Permission.CANCEL_CONTEXT_WORK));});}
        @Override public CompletionStage<MemoryScopeResponse> memory(){return observeHandle(s->{if(s.memory==null)throw readFailure("OBSERVATION_UNAVAILABLE");try{return s.memory.observe(s.publicRef,owner.now());}catch(SessionCommandRejectedException unavailable){throw readFailure("OBSERVATION_UNAVAILABLE");}});}
        @Override public CompletionStage<CommandReply<CommandReceipt.MemoryClaimCommitted>> contributeMemory(MemoryWriteRequest request,CommandKey key){return send(key,Permission.CONTRIBUTE_MEMORY,CommandReceipt.MemoryClaimCommitted.class,s->{
            if(s.memory==null)throw new SessionCommandRejectedException("REQUIRED_GUARANTEE_UNSUPPORTED");
            var intent=CommandIntentCodec.encode(new CommandIntentInput.ContributeMemory(ref,partition.owner.actor(),request,Optional.empty()));
            synchronized(s.lock){check(Permission.CONTRIBUTE_MEMORY);var old=s.previous(CommandKeys.require(key.value()),intent.digest());if(old!=null)return old.original;}
            var sources=request.sources().stream().map(LocalSessionAccess.this::source).toList();
            return s.memory.contribute(s,request,key.value(),intent,sources,()->{check(Permission.CONTRIBUTE_MEMORY);check(Permission.READ);});});}
        @Override public CompletionStage<CommandReply<CommandReceipt.MemorySourceRevoked>> revokeMemorySource(MemoryRevokeRequest request,CommandKey key){return send(key,Permission.REVOKE_MEMORY_SOURCE,CommandReceipt.MemorySourceRevoked.class,s->{
            if(s.memory==null)throw new SessionCommandRejectedException("REQUIRED_GUARANTEE_UNSUPPORTED");
            var intent=CommandIntentCodec.encode(new CommandIntentInput.RevokeMemorySource(ref,partition.owner.actor(),request,Optional.empty()));
            synchronized(s.lock){check(Permission.REVOKE_MEMORY_SOURCE);var old=s.previous(CommandKeys.require(key.value()),intent.digest());if(old!=null)return old.original;}
            var source=LocalSessionAccess.this.source(request.source());
            return s.memory.revoke(s,request,key.value(),intent,source,()->{check(Permission.REVOKE_MEMORY_SOURCE);check(Permission.READ);});});}
        @Override public CompletionStage<SessionConfigurationResponse> configuration() {
            return observeHandle(s -> s.views.configuration());
        }
        @Override public CompletionStage<CommandReply<CommandReceipt.SessionUpdated>> updateSession(UpdateSessionRequest request, CommandKey key) {
            return send(key, Permission.UPDATE_SESSION, CommandReceipt.SessionUpdated.class,
                    s -> s.updateSession(request, key.value(), partition.owner.actor(), () -> check(Permission.UPDATE_SESSION)));
        }
        @Override public CompletionStage<CommandReply<CommandReceipt.TurnAccepted>> submit(SubmitRequest request, CommandKey key) {
            return send(key, Permission.SUBMIT, CommandReceipt.TurnAccepted.class,
                s -> s.submit(request, key.value(), partition.owner.actor(), () -> check(Permission.SUBMIT), () -> check(Permission.SUBMIT_CHILD),()->check(Permission.USE_MEMORY),()->check(Permission.USE_CONTEXT)));
        }
        @Override public CompletionStage<CommandReply<CommandReceipt.ChildWorkAccepted>> submitChild(TurnRef target,ChildSubmitRequest request,CommandKey key){
            return send(key,Permission.SUBMIT_CHILD,CommandReceipt.ChildWorkAccepted.class,s->{if(s.childWork==null)throw new SessionCommandRejectedException("REQUIRED_GUARANTEE_UNSUPPORTED");return s.childWork.submit(target,request,key.value(),partition.owner.actor(),()->check(Permission.SUBMIT_CHILD));});
        }
        @Override public CompletionStage<ChildWorkResponse> childWork(CommandRef command){
            try{attached();var s=resolve(ref,Permission.READ);if(s.childWork==null)throw readFailure("OBSERVATION_UNAVAILABLE");return s.childWork.authorizedObservation(command,()->{attached();check(Permission.READ);});}
            catch(RuntimeException failure){return CompletableFuture.failedFuture(failure);}
        }
        @Override public CompletionStage<CommandReply<CommandReceipt.ChildWorkTargeted>> settleChildWork(TurnRef target,ChildSettlementRequest request,CommandKey key){
            return send(key,Permission.SETTLE_CHILD_WORK,CommandReceipt.ChildWorkTargeted.class,s->{if(s.childWork==null)throw new SessionCommandRejectedException("REQUIRED_GUARANTEE_UNSUPPORTED");return s.childWork.settle(target,request,key.value(),partition.owner.actor(),()->check(Permission.SETTLE_CHILD_WORK));});
        }
        @Override public CompletionStage<CommandReply<CommandReceipt.TurnTargeted>> cancelTurn(TurnRef target, CommandKey key) {
            return send(key, Permission.CANCEL_TURN, CommandReceipt.TurnTargeted.class, s -> {
                if (!target.sessionRef().equals(ref)) throw readFailure("NOT_FOUND");
                try { return s.cancel(target.turnId(), key.value(), () -> check(Permission.CANCEL_TURN)); }
                catch (SessionCommandRejectedException rejection) {
                    if (rejection.code().equals("TARGET_NOT_FOUND")) throw readFailure("NOT_FOUND");
                    throw rejection;
                }
            });
        }
        @Override public CompletionStage<CommandReply<CommandReceipt.PauseCauseTargeted>> pauseTurn(
                TurnRef target, PauseTurnRequest request, CommandKey key) {
            return send(key, Permission.PAUSE_TURN, CommandReceipt.PauseCauseTargeted.class, s -> {
                if (!target.sessionRef().equals(ref)) throw readFailure("NOT_FOUND");
                return s.pauseTurn(target, request, key.value(), partition.owner.actor(), () -> check(Permission.PAUSE_TURN));
            });
        }
        @Override public CompletionStage<CommandReply<CommandReceipt.PauseCauseTargeted>> resumeTurn(
                TurnRef target, ResumeTurnRequest request, CommandKey key) {
            return send(key, Permission.RESUME_TURN, CommandReceipt.PauseCauseTargeted.class, s -> {
                if (!target.sessionRef().equals(ref)) throw readFailure("NOT_FOUND");
                return s.resumeTurn(target, request, key.value(), partition.owner.actor(), () -> check(Permission.RESUME_TURN));
            });
        }
        @Override public CompletionStage<TurnPauseResponse> pauseState(TurnRef target) {
            return observeHandle(s -> s.pauseState(target, s.views.readCut()));
        }
        @Override public CompletionStage<CommandReply<CommandReceipt.InteractionTargeted>> respond(InteractionRef target, RespondRequest request, CommandKey key) {
            return send(key, Permission.RESPOND, CommandReceipt.InteractionTargeted.class,
                s -> {
                    synchronized (s.lock) {
                        check(Permission.RESPOND);
                        if (!target.turnRef().sessionRef().equals(ref)) throw readFailure("NOT_FOUND");
                        CommandIntentInput.Decision decision = request.decision() == RespondRequest.Decision.APPROVE
                            ? new CommandIntentInput.Approve(request.preparedCallRef().orElseThrow())
                            : new CommandIntentInput.Reject(request.reasonCode().orElseThrow());
                        var intent = CommandIntentCodec.encode(new CommandIntentInput.Respond(target, partition.owner.actor(),
                            new CommandIntentInput.RespondRequest(request.expectedRevision(), decision), Optional.empty()));
                        var previous = s.previous(key.value(), intent.digest());
                        if (previous != null) return previous.original;
                        throw new SessionCommandRejectedException("REQUIRED_GUARANTEE_UNSUPPORTED");
                    }
                });
        }
        @Override public CompletionStage<CommandReply<CommandReceipt.SessionBoundaryTargeted>> closeNewWork(CommandKey key) {
            return send(key, Permission.CLOSE_NEW_WORK, CommandReceipt.SessionBoundaryTargeted.class,
                s -> s.boundary(false, key.value(), () -> check(Permission.CLOSE_NEW_WORK)));
        }
        @Override public CompletionStage<CommandReply<CommandReceipt.SessionBoundaryTargeted>> sealCommands(CommandKey key) {
            return send(key, Permission.SEAL_COMMANDS, CommandReceipt.SessionBoundaryTargeted.class,
                s -> s.boundary(true, key.value(), () -> check(Permission.SEAL_COMMANDS)));
        }
        @Override public CompletionStage<CommandLookup> command(CommandKey key) { return observeHandle(s -> s.views.command(key.value())); }
        @Override public CompletionStage<TurnResponse> turn(TurnRef target) { return observeHandle(s -> s.views.turn(target)); }
        @Override public CompletionStage<InteractionResponse> interaction(InteractionRef target) { return observeHandle(s -> { throw readFailure("NOT_FOUND"); }); }
        @Override public CompletionStage<OutputPage> outputs(OutputCursor cursor, PageReadLimits page) {
            return observeHandle(s -> { if (!cursor.turnRef().sessionRef().equals(ref)) throw readFailure("INVALID_CURSOR");
                OutputPage result = s.views.outputs(cursor.turnRef(), cursor.token(), page); cursor.requirePage(result); return result; });
        }
        @Override public CompletionStage<EffectPage> effects(EffectCursor cursor, PageReadLimits page) {
            return observeHandle(s -> { if (!cursor.turnRef().sessionRef().equals(ref)) throw readFailure("INVALID_CURSOR");
                EffectPage result = s.views.effects(cursor.turnRef(), cursor.token(), page); cursor.requirePage(result); return result; });
        }
        @Override public CompletionStage<PublicContent> content(PublicMaterialRef material, ContentReadOptions options) {
            return observeHandle(s -> s.views.content(material, options));
        }
        @Override public CompletionStage<SessionSnapshot> snapshot() { return observeHandle(s -> s.views.snapshot()); }
        @Override public CompletionStage<SnapshotPage> snapshotPage(SnapshotPageRef page) {
            return observeHandle(s -> { if (!page.sessionRef().equals(ref)) throw readFailure("INVALID_CURSOR");
                SnapshotPage result = s.views.snapshotPage(page.snapshotRef(), page.token());
                page.requirePage(result); return result; });
        }
        @Override public CompletionStage<EventPage> events(EventCursor cursor, PageReadLimits page) {
            return observeHandle(s -> { if (!cursor.sessionRef().equals(ref)) throw readFailure("INVALID_CURSOR");
                var result = s.views.events(cursor.token(), page); cursor.requirePage(result); return result; });
        }
        @Override public void close() { detached = true; }
    }

    static CommandIntentInput.Submit submitIntent(SessionRef ref, IntentActor actor, SubmitRequest request) {
        Optional<CommandIntentInput.History> history = request.history().map(h -> h.kind() == SubmitRequest.History.Kind.SERIAL_COMMITTED_AT_START
            ? new CommandIntentInput.SerialCommittedAtStart() : new CommandIntentInput.ExactCommittedHead(h.head().getAsLong()));
        return new CommandIntentInput.Submit(ref, actor,
            new CommandIntentInput.SubmitRequest(new CommandIntentInput.UserInput(request.content(), request.metadata()), history,
                request.expectedConfigRevision(), request.deadline(),request.memory(),request.context()), Optional.empty());
    }
    static CommandIntentInput.CreateRequest createRequest(CreateSessionRequest request) {
        return new CommandIntentInput.CreateRequest(request.releaseRef(),
            request.requiredGuarantees().map(g -> g.stream().map(v -> new CommandIntentInput.RequiredGuarantee(v.id(), v.version())).toList()),
            request.requestedLimits().map(l -> new CommandIntentInput.RequestedLimits(l.maxAcceptedTurns(), l.maxQueuedTurns(), l.maxInputBytesPerCommand())));
    }
    private static <T> CompletionStage<T> read(Supplier<T> work) {
        try { return CompletableFuture.completedFuture(work.get()); }
        catch (RuntimeException failure) { return CompletableFuture.failedFuture(failure); }
    }
    private static <R extends CommandReceipt.Result> CompletionStage<CommandReply<R>> command(
            CommandLookupRef lookup, Class<R> type, Supplier<CommandReceipt> work) {
        try { return CompletableFuture.completedFuture(CommandReply.Accepted.of(lookup, work.get(), type)); }
        catch (SessionCommandConflictException conflict) { return CompletableFuture.completedFuture(CommandReply.Rejected.of(lookup, error("COMMAND_CONFLICT", ErrorInfo.Phase.MATCH, ErrorInfo.AdmissionKnowledge.KEY_OCCUPIED_BY_OTHER_INTENT))); }
        catch (SessionCommandRejectedException rejected) {
            String code = rejected.code();
            if (code.equals("CONTROL_CAPACITY")||code.equals("CHILD_GOAL_CAPACITY")||code.equals("CHILD_SESSION_CAPACITY")) code = "COMMAND_CAPACITY";
            else if(code.startsWith("memory."))code="PRECONDITION_FAILED";
            else if(code.startsWith("CHILD_"))code="PRECONDITION_FAILED";
            return CompletableFuture.completedFuture(CommandReply.Rejected.of(lookup,
                error(code, ErrorInfo.Phase.ADMIT, ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT)));
        }
        catch (SessionCapacityException capacity) { return CompletableFuture.completedFuture(CommandReply.Rejected.of(lookup, error("COMMAND_CAPACITY", ErrorInfo.Phase.ADMIT, ErrorInfo.AdmissionKnowledge.NOT_ACCEPTED_THIS_ATTEMPT))); }
        catch (ReadFailure failure) { return CompletableFuture.completedFuture(CommandReply.AcceptanceUnconfirmed.of(lookup,
            failure.reason() == ReadFailure.Reason.DETACHED || failure.reason() == ReadFailure.Reason.CLOSED
                ? CommandReply.AcceptanceUnconfirmed.Reason.CLIENT_CLOSED : CommandReply.AcceptanceUnconfirmed.Reason.AUTHORITY_UNDISCLOSED,
            failure.errorDeclaration())); }
        catch (RuntimeException failure) { return CompletableFuture.completedFuture(CommandReply.AcceptanceUnconfirmed.of(lookup,
            CommandReply.AcceptanceUnconfirmed.Reason.AUTHORITY_UNDETERMINED,
            Optional.of(error("ADMISSION_UNCONFIRMED", ErrorInfo.Phase.UNKNOWN, ErrorInfo.AdmissionKnowledge.UNDETERMINED)))); }
    }
    static ErrorInfo error(String code, ErrorInfo.Phase phase, ErrorInfo.AdmissionKnowledge knowledge) {
        return ErrorInfo.of(code, phase, knowledge, List.of(), Optional.empty(), Optional.empty(), Optional.empty());
    }
    static ReadFailure readFailure(String code) {
        ErrorInfo.Phase phase = switch (code) { case "FORBIDDEN" -> ErrorInfo.Phase.AUTHORIZE;
            case "NOT_FOUND" -> ErrorInfo.Phase.RESOLVE; case "SCOPE_UNAVAILABLE" -> ErrorInfo.Phase.LOOKUP; default -> ErrorInfo.Phase.OBSERVE; };
        var knowledge = phase == ErrorInfo.Phase.AUTHORIZE || phase == ErrorInfo.Phase.RESOLVE ? ErrorInfo.AdmissionKnowledge.UNDISCLOSED
            : phase == ErrorInfo.Phase.LOOKUP ? ErrorInfo.AdmissionKnowledge.COVERAGE_UNAVAILABLE : ErrorInfo.AdmissionKnowledge.UNDETERMINED;
        return ReadFailure.of(ReadFailure.Reason.AUTHORITY_ERROR, error(code, phase, knowledge));
    }
    static String id(String prefix) { return prefix + "_" + UUID.randomUUID(); }

    static final class SnapshotBudget {
        final Map<String, Instant> live = new HashMap<>();
        synchronized void reserve(String id, Instant now, Instant expires) {
            live.values().removeIf(at -> !at.isAfter(now));
            if (live.size() >= 32) throw readFailure("OBSERVATION_CAPACITY");
            live.put(id, expires);
        }
    }
}
