package io.github.ohyusu.longo.durable.postgres;

import io.github.ohyusu.longo.api.runtime.AgentResult;
import io.github.ohyusu.longo.api.session.ContextStateResponse;
import io.github.ohyusu.longo.api.session.ForkSessionRequest;
import io.github.ohyusu.longo.api.session.ForkSource;
import io.github.ohyusu.longo.api.session.MemoryScopeResponse;
import io.github.ohyusu.longo.api.session.MemoryClaimVersion;
import io.github.ohyusu.longo.api.session.MemoryScopeRef;
import io.github.ohyusu.longo.api.session.ContextWorkResponse;
import io.github.ohyusu.longo.api.session.ChildWorkResponse;
import io.github.ohyusu.longo.api.session.ReadCut;
import io.github.ohyusu.longo.durable.context.DurableContextControllerAuthority;
import io.github.ohyusu.longo.durable.evidence.EvidenceDigests;
import io.github.ohyusu.longo.durable.runtime.ReleaseExecutionSubject;
import com.alibaba.compileflow.durable.postgres.PostgresAdmissionWork;
import java.time.Clock;
import java.util.stream.Collectors;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionCommands.controlView;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionCommands.digest;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionCommands.kind;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionCommands.match;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionCommands.publicBasis;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionCommands.receipt;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionCommands.scope;
import static io.github.ohyusu.longo.durable.postgres.PostgresSessionCommands.session;

import io.github.ohyusu.longo.api.RunLimits;
import io.github.ohyusu.longo.api.identity.MessageId;
import io.github.ohyusu.longo.api.identity.RunId;
import io.github.ohyusu.longo.api.message.AgentMessage;
import io.github.ohyusu.longo.api.message.MessageRole;
import io.github.ohyusu.longo.api.profile.*;
import io.github.ohyusu.longo.api.runtime.AgentRequest;
import io.github.ohyusu.longo.api.session.CommandReceipt;
import io.github.ohyusu.longo.api.session.CommandRef;
import io.github.ohyusu.longo.api.session.ContextPreparationRequest;
import io.github.ohyusu.longo.api.session.InteractionRef;
import io.github.ohyusu.longo.api.session.SessionRef;
import io.github.ohyusu.longo.api.session.SessionConfiguration;
import io.github.ohyusu.longo.api.session.SessionConfigurationResponse;
import io.github.ohyusu.longo.api.session.TurnRef;
import io.github.ohyusu.longo.api.session.PauseCauseRef;
import io.github.ohyusu.longo.api.session.TurnPauseResponse;
import com.alibaba.compileflow.durable.api.control.ExecutionHoldPolicy;
import io.github.ohyusu.longo.api.wire.*;
import io.github.ohyusu.longo.api.wire.CommandIntentInput.*;
import io.github.ohyusu.longo.durable.DurableAgentInvocationHistory;
import io.github.ohyusu.longo.durable.admission.DurableAgentCommand;
import io.github.ohyusu.longo.durable.admission.DurableAgentProtocolException;
import io.github.ohyusu.longo.durable.protocol.DurableAgentResult;
import io.github.ohyusu.longo.durable.session.*;
import io.github.ohyusu.longo.durable.session.SessionAuthorityException.Reason;
import io.github.ohyusu.longo.protocol.decode.*;
import io.github.ohyusu.longo.protocol.json.RawJsonDocument;
import com.alibaba.compileflow.durable.api.run.ProcessRunId;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import tools.jackson.databind.json.JsonMapper;

/**
 * Same-domain command authority over the existing Session head, submission and Run binding.
 * @hidden
 */
public final class PostgresSessionAuthority {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final PostgresDurableAgentApplication application;
    private final PostgresDurableAgentProtocol protocol;
    private final SessionContractSettings settings;
    private final PostgresSessionObservations observations;
    private final PostgresSessionEffects effects;
    private final PostgresSessionControls controls;
    private final PostgresSessionViews views;
    private final PostgresSessionInteractions interactions;
    private final PostgresSessionTurnLifecycle turns;
    private final PostgresSessionPublication publications;
    private volatile ContextAssembly contextAssembly;
    private volatile PostgresContextAdoptions sourceAdoptions;
    private volatile MemoryAssembly memoryAssembly;
    private boolean assemblyUsed;
    private final boolean targetContractView;

    private volatile PostgresSessionChildren children;
    private volatile PostgresSessionChildWakes childWakes;
    private volatile PostgresChildCancellation childCancellation;

    /** Binds exact Host targets once; disabled profiles cannot gain a capability through this binding. */
    public synchronized PostgresSessionChildren installChildren(List<PostgresChildTarget> targets, PostgresSessionChildren.ChildAuthorization authorization) {
        if (children != null || assemblyUsed || settings.profile().value().limits().session().maxChildGoals() == 0)
            throw fail(Reason.UNSUPPORTED);
        children = new PostgresSessionChildren(this, protocol, settings, targets, authorization);
        return children;
    }
    PostgresSessionChildren children() {
        var value = children; if (value == null) throw fail(Reason.UNSUPPORTED); return value;
    }
    PostgresDurableAgentApplication application() { return application; }
    synchronized PostgresSessionChildWakes installChildWakes(PostgresSessionChildren exact) {
        if (children != exact || childWakes != null) throw fail(Reason.INTEGRITY_FAILURE);
        childWakes = new PostgresSessionChildWakes(application,protocol,exact,settings);
        childCancellation=new PostgresChildCancellation(application,protocol,exact,settings);return childWakes;
    }
    PostgresSessionChildWakes childWakes() { var value=childWakes;if(value==null)throw fail(Reason.UNSUPPORTED);return value; }
    EffectiveProfile profileForSubmission(String requestId) {
        return protocol.transaction(c -> profile(c, one(c,"SELECT h.* FROM cfa_durable_session_head h JOIN cfa_durable_submission t ON t.scope_id=h.scope_id AND t.session_id=h.session_id WHERE t.scope_id=? AND t.request_id=?",protocol.scope(),requestId)));
    }
    /** Reads only the original SUBMIT selection; Step adoption retains current source authority. */
    Optional<List<AgentMessage>> summaryInputForSubmission(String requestId) {
        return protocol.transaction(c -> {
            Row turn = one(c, "SELECT * FROM cfa_durable_submission WHERE scope_id=? AND request_id=?",
                    protocol.scope(), requestId);
            Row head = one(c, "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?",
                    protocol.scope(), turn.text("session_id"));
            Row command = one(c, "SELECT * FROM cfa_durable_command WHERE scope_id=? AND command_id=?",
                    protocol.scope(), turn.text("submit_command_id"));
            var original = receipt(command);
            var target = TurnRef.of(SessionRef.of(head.text("command_scope_ref"), head.text("session_id")),
                    turn.text("turn_id"));
            if (!requestId.equals(command.text("command_id")) || original.kind() != CommandReceipt.Kind.SUBMIT
                    || !(original.result() instanceof CommandReceipt.TurnAccepted accepted)
                    || !target.equals(accepted.turnRef())
                    || !digest(original.effectiveProfile().digest()).equals(head.text("profile_ref"))
                    || !original.acceptedAt().equals(turn.instant("accepted_at"))) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            byte[] bytes = command.bytes("intent_bytes");
            if (!sha(bytes).equals(command.text("intent_digest"))) throw fail(Reason.INTEGRITY_FAILURE);
            var intent = JSON.readTree(bytes);
            var actor = new IntentActor(intent.path("actor").path("issuerId").asString(),
                    intent.path("actor").path("subjectId").asString(),
                    ActorKind.valueOf(intent.path("actor").path("kind").asString()));
            var decoded = SelectedCommandReader.forVersion(command.text("intent_schema")).read(
                    io.github.ohyusu.longo.protocol.json.StrictJsonReader.read(
                            JSON.writeValueAsBytes(intent.get("request")), 1_048_576),
                    new CommandReadContext.Submit(target.sessionRef(), actor, Optional.empty()));
            if (!Arrays.equals(decoded.canonicalIntent().bytes(), bytes)
                    || !(decoded.input() instanceof Submit submit)
                    || !Arrays.equals(CommandIntentCodec.encodeUserInput(submit.request().input()).bytes(),
                            turn.bytes("input_bytes"))) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            return submit.request().context().isEmpty() ? Optional.empty()
                    : sourceAdoptions().summaryInput(c, head, submit.request().context().orElseThrow());
        });
    }

    String childDomain() { return ((EffectiveProfile.PgExecution)settings.profile().value().execution()).transactionDomainRef(); }
    boolean sameChildSource(PostgresSessionAuthority other) {
        return application == other.application && other.targetContractView
                && application.transactionSourceIdentity() == other.application.transactionSourceIdentity()
                && protocol == other.protocol
                && protocol.scope().equals(other.protocol.scope()) && childDomain().equals(other.childDomain());
    }
    EffectiveProfile childTargetProfile(CreateRequest request) { return negotiate(request); }
    void requireChildSources(Connection c, SessionRef session, TurnRef turn) throws SQLException {
        sourceAdoptions.requireChildSourceFree(c, session, turn);
    }
    void childCommand(Connection c, TrustedOwner owner, String key, CommandReceipt receipt,
            CanonicalMaterial intent, TurnRef parent) throws SQLException {
        storeCommand(c,owner,key,receipt,intent,parent.sessionRef().sessionId(),null,parent.turnId(),null,receipt.acceptedAt(),null);
    }
    record PreparedChildCreate(CommandRef work, PostgresChildTarget target, CreateSession input,
            CanonicalMaterial intent, String definition, SessionBindingResolver.Prepared binding,
            PostgresReleaseAdmissionPolicies.Snapshot policy, Optional<ReleaseExecutionSubject> subject) {}
    PreparedChildCreate prepareChildCreate(CommandRef work, PostgresChildTarget target) {
        if (target.authority != this) throw fail(Reason.INTEGRITY_FAILURE);
        target.requireCurrent(true);
        String release = target.creation.releaseRef().orElseThrow();
        var input = new CreateSession(target.parent.value(),target.owner.actor(),target.creation,Optional.empty());
        var policy = application.releaseAdmissionEnabled() ? protocol.transaction(c -> application.releasePolicies().current(c)) : null;
        String definition = application.requireSessionRelease(release);
        var subject = application.executionSubjectForAdmission(release);
        if (policy != null && !policy.policy().admittedReleaseRefs().contains(release)) throw fail(Reason.RELEASE_NOT_ADMITTED);
        var profile = negotiate(target.creation); requireConfiguredProfile(profile);
        var binding = application.executionRouting().registered()
                ? settings.sessionBindings().prepare(target.owner,release,definition,profile) : null;
        if (binding == null) throw fail(Reason.UNSUPPORTED);
        return new PreparedChildCreate(work,target,input,CommandIntentCodec.encode(input),definition,binding,policy,subject);
    }
    Row lockChildParent(Connection c, PostgresChildTarget target) throws SQLException {
        target.requireCurrent(true);
        return lockAuthority(c,target.owner,new CommandReadContext.Create(target.parent.value(),target.owner.actor(),Optional.empty()));
    }
    Row lockChildSession(Connection c, PostgresChildTarget target, SessionRef child) throws SQLException {
        target.requireCurrent(false);
        return lockAuthorizedSession(c,target.owner,child,TrustedOwner.Action.SUBMIT);
    }
    Row lockChildCancellation(Connection c,PostgresChildTarget target,SessionRef child)throws SQLException {
        target.owner.require(TrustedOwner.Action.READ);target.owner.require(TrustedOwner.Action.CANCEL_TURN);
        return lockAuthorizedSession(c,target.owner,child,TrustedOwner.Action.CANCEL_TURN);
    }
    void lockChildRelease(Connection c, PreparedChildCreate prepared) throws SQLException {
        if (prepared.policy() == null) {
            one(c,"SELECT scope_id FROM cfa_durable_application_domain WHERE scope_id=? FOR SHARE",protocol.scope());
            if (application.releasePolicies().initialized(c)) throw fail(Reason.CONFIG_REVISION_CONFLICT);
        } else application.releasePolicies().lockForCreate(c,prepared.policy(),prepared.target().creation.releaseRef().orElseThrow(),prepared.subject());
    }
    CommandReceipt createChild(Connection c, Row parent, String key, PreparedChildCreate prepared) throws SQLException {
        var target = prepared.target(); target.requireCurrent(true);
        var context = new CommandReadContext.Create(target.parent.value(),target.owner.actor(),Optional.empty());
        Row previous = commandRow(c,target.parent.value(),key);
        if (previous != null) throw fail(Reason.INTENT_CONFLICT);
        return create(c,target.owner,parent,key,prepared.input(),prepared.intent(),now(c),prepared.definition(),prepared.binding(),
                target.creation.releaseRef().orElseThrow(),prepared.policy());
    }
    CommandReceipt configureChild(Connection c, PostgresChildTarget target, SessionRef child, String key) throws SQLException {
        target.requireCurrent(true);
        Row head = lockAuthorizedSession(c,target.owner,child,TrustedOwner.Action.UPDATE_SESSION);
        var input = new UpdateSession(child,target.owner.actor(),target.initialUpdate,Optional.empty());
        var context = new CommandReadContext.UpdateSession(child,target.owner.actor(),Optional.empty());
        Row previous = commandRow(c,child.scope(),key);
        if (previous != null) throw fail(Reason.INTENT_CONFLICT);
        EffectiveProfile profile = profile(c,head);
        if (!"OPEN".equals(head.text("lifecycle")) || !profile.value().execution().actions().contains(EffectiveProfile.Action.UPDATE_SESSION))
            throw fail(Reason.UNSUPPORTED);
        if (head.number("accepted_command_count") >= head.number("max_logical_commands")) throw fail(Reason.CAPACITY_EXCEEDED);
        return updateSession(c,target.owner,head,key,input,CommandIntentCodec.encode(input),profile,now(c));
    }
    CommandReceipt submitChildOwned(Connection c, PostgresChildTarget target, SessionRef child, String key,
            CommandIntentInput.SubmitRequest request) throws SQLException {
        target.requireCurrent(false);
        Row head = lockAuthorizedSession(c,target.owner,child,TrustedOwner.Action.SUBMIT);
        var input = new Submit(child,target.owner.actor(),request,Optional.empty());
        var context = new CommandReadContext.Submit(child,target.owner.actor(),Optional.empty());
        Row previous = commandRow(c,child.scope(),key);
        if (previous != null) throw fail(Reason.INTENT_CONFLICT);
        EffectiveProfile profile = profile(c,head);
        if (!profile.value().execution().actions().contains(EffectiveProfile.Action.SUBMIT)) throw fail(Reason.UNSUPPORTED);
        return submit(c,target.owner,head,key,input,CommandIntentCodec.encode(input),profile,now(c));
    }
    CommandReceipt cancelChildOwned(Connection c,PostgresChildTarget target,TurnRef child,String key)throws SQLException {
        target.owner.require(TrustedOwner.Action.READ);target.owner.require(TrustedOwner.Action.CANCEL_TURN);
        Row head=lockAuthorizedSession(c,target.owner,child.sessionRef(),TrustedOwner.Action.CANCEL_TURN);
        var input=new CancelTurn(child,target.owner.actor(),Optional.empty());
        var context=new CommandReadContext.Cancel(child,target.owner.actor(),Optional.empty());
        Row old=commandRow(c,child.sessionRef().scope(),key);
        if(old!=null)return match(old,io.github.ohyusu.longo.protocol.json.StrictJsonReader.read(CommandIntentCodec.encodeRequest(input).bytes(),1048576),context);
        var profile=profile(c,head);
        if(!profile.value().execution().actions().contains(EffectiveProfile.Action.CANCEL_TURN))throw fail(Reason.UNSUPPORTED);
        if("SEALED".equals(head.text("lifecycle")))throw fail(Reason.COMMANDS_SEALED);
        if(head.number("accepted_command_count")>=head.number("max_logical_commands"))throw fail(Reason.CAPACITY_EXCEEDED);
        return cancel(c,target.owner,head,key,input,CommandIntentCodec.encode(input),profile,now(c));
    }
    SessionConfiguration childConfiguration(Connection c, PostgresChildTarget target, SessionRef child) throws SQLException {
        target.owner.require(TrustedOwner.Action.READ);
        Row head = lockAuthorizedSession(c,target.owner,child,TrustedOwner.Action.READ);
        return PostgresSessionConfigurations.current(c,settings,protocol.scope(),child).orElseThrow(()->fail(Reason.UNSUPPORTED));
    }

    void bindChildController(Connection c, String requestId,
            io.github.ohyusu.longo.durable.child.DurableChildControllerAuthority.Origin origin) throws SQLException {
        Row turn = one(c, "SELECT t.session_id,t.turn_id,h.command_scope_ref FROM cfa_durable_submission t "
                + "JOIN cfa_durable_session_head h ON h.scope_id=t.scope_id AND h.session_id=t.session_id "
                + "WHERE t.scope_id=? AND t.request_id=? AND t.run_id=?", protocol.scope(), requestId, UUID.fromString(origin.runId()));
        children().bindController(c, TurnRef.of(SessionRef.of(turn.text("command_scope_ref"), turn.text("session_id")),
                turn.text("turn_id")), origin);
    }

    private record MemoryAssembly(PostgresSessionMemory memory, MemoryAuthorization authorization,
            PostgresMemorySources sources) {}

    /** Installs current Memory authority before any Memory-capable CREATE binding is prepared. @hidden */
    public synchronized void installMemory(MemoryAuthorization authorization) {
        Objects.requireNonNull(authorization);
        if (assemblyUsed || memoryAssembly != null) throw new IllegalStateException("Memory bindings are already fixed");
        if (!ManagedProfileCapabilities.memory(settings.profile())) throw fail(Reason.UNSUPPORTED);
        if (ManagedProfileCapabilities.context(settings.profile()) && contextAssembly == null)
            throw new IllegalStateException("Context must be installed before Memory");
        var memory = new PostgresSessionMemory(protocol.scope(), settings);
        var sources = new PostgresMemorySources(protocol.scope(), settings, publications, observations, sourceAdoptions);
        sourceAdoptions.installMemory(memory, authorization, sources);
        memoryAssembly = new MemoryAssembly(memory, authorization, sources);
    }

    boolean memoryEnabled() { return memoryAssembly != null; }
    PostgresContextAdoptions sourceAdoptions() { return sourceAdoptions; }

    private MemoryAssembly requireMemoryAssembly() {
        MemoryAssembly selected = memoryAssembly;
        if (selected == null) throw fail(Reason.UNSUPPORTED);
        return selected;
    }

    private synchronized void requireConfiguredProfile(EffectiveProfile profile) {
        if (ManagedProfileCapabilities.context(profile)) requireContextAssembly();
        if (ManagedProfileCapabilities.memory(profile)) requireMemoryAssembly();
        if (ManagedProfileCapabilities.child(profile)) children();
        assemblyUsed = true;
    }

    private record ContextAssembly(PostgresSessionContextOperations operations,
            PostgresSessionContextWakes wakes, PostgresSessionContextViews views,
            PostgresContextControllerRuntime runtime, PostgresContextAdoptions adoptions) {}

    /** Installs one trusted, exact binding before this runtime admits Context-capable Sessions. */
    public synchronized PostgresContextControllerRuntime installContextOperations(PostgresContextRetrievalBindings bindings) {
        return installContextOperations(bindings, Optional.empty());
    }

    /** Installs the complete explicitly declared Context policy universe. @hidden */
    public synchronized PostgresContextControllerRuntime installContextOperations(PostgresContextRetrievalBindings bindings,
            Optional<PostgresContextSummaryBindings> summaries) {
        Objects.requireNonNull(bindings);
        Objects.requireNonNull(summaries);
        if (assemblyUsed || contextAssembly != null || memoryAssembly != null) throw new IllegalStateException("Context bindings are already fixed");
        if (!ManagedProfileCapabilities.context(settings.profile())) throw fail(Reason.UNSUPPORTED);
        if (ManagedProfileCapabilities.summaries(settings.profile()) != summaries.isPresent()) throw fail(Reason.INTEGRITY_FAILURE);
        var declared = settings.profile().value().contextCapabilities().orElseThrow().policies().stream()
                .filter(policy -> policy.kind() == ContextPreparationRequest.Kind.RETRIEVAL)
                .map(EffectiveProfile.ContextPolicy::policyId).collect(Collectors.toSet());
        if (!declared.equals(bindings.policyIds())) throw fail(Reason.INTEGRITY_FAILURE);
        var declaredSummaries = settings.profile().value().contextCapabilities().orElseThrow().policies().stream()
                .filter(policy -> policy.kind() == ContextPreparationRequest.Kind.SUMMARY)
                .map(EffectiveProfile.ContextPolicy::policyId).collect(Collectors.toSet());
        if (!declaredSummaries.equals(summaries.map(PostgresContextSummaryBindings::policyIds).orElse(Set.of())))
            throw fail(Reason.INTEGRITY_FAILURE);
        var operations = new PostgresSessionContextOperations(protocol.scope(), settings, bindings, summaries);
        var wakes = new PostgresSessionContextWakes(application, protocol, settings);
        var runtime = new PostgresContextControllerRuntime(protocol, operations, bindings, wakes::verify,
                Clock.systemUTC(), summaries);
        sourceAdoptions = new PostgresContextAdoptions(protocol.scope(), settings, bindings, summaries);
        operations.sourceAdoptions(sourceAdoptions);
        var contextViews = new PostgresSessionContextViews(protocol.scope(), settings, bindings, summaries);
        contextViews.sourceAdoptions(sourceAdoptions);
        contextAssembly = new ContextAssembly(operations, wakes, contextViews, runtime, sourceAdoptions);
        return runtime;
    }

    PostgresSessionContextOperations contextOperations() { return requireContextAssembly().operations(); }
    PostgresSessionContextWakes contextWakes() { return requireContextAssembly().wakes(); }
    PostgresContextAdoptions contextAdoptions() { return requireContextAssembly().adoptions(); }
    boolean contextEnabled() { return contextAssembly != null; }
    void bindContextController(Connection c, String requestId,
            DurableContextControllerAuthority.Origin origin) throws SQLException {
        Row turn = one(c, "SELECT t.session_id,t.turn_id,h.command_scope_ref FROM cfa_durable_submission t "
                + "JOIN cfa_durable_session_head h ON h.scope_id=t.scope_id AND h.session_id=t.session_id "
                + "WHERE t.scope_id=? AND t.request_id=? AND t.run_id=?", protocol.scope(), requestId, UUID.fromString(origin.runId()));
        contextOperations().bindController(c, TurnRef.of(SessionRef.of(turn.text("command_scope_ref"),
                turn.text("session_id")), turn.text("turn_id")), origin);
    }

    private ContextAssembly requireContextAssembly() {
        ContextAssembly selected = contextAssembly;
        if (selected == null) throw fail(Reason.UNSUPPORTED);
        return selected;
    }

    PostgresSessionAuthority(PostgresDurableAgentApplication application, PostgresDurableAgentProtocol protocol,
            SessionContractSettings settings) {
        this(application, protocol, settings, false);
    }
    PostgresSessionAuthority(PostgresDurableAgentApplication application, PostgresDurableAgentProtocol protocol,
            SessionContractSettings settings, boolean targetContractView) {
        this.targetContractView = targetContractView;
        this.application = Objects.requireNonNull(application);
        this.protocol = Objects.requireNonNull(protocol);
        this.settings = Objects.requireNonNull(settings);
        if (ManagedProfileCapabilities.pause(settings.profile())) {
            PostgresSessionPauses.policy(protocol.scope(),settings.profile().value().limits().session().maxSessionPauseCauses());
            application.requireHoldSupport();
        }
        this.effects = new PostgresSessionEffects(protocol.scope(), settings, application.observationDeployments());
        this.observations = new PostgresSessionObservations(protocol.scope(), settings, effects);
        this.interactions = new PostgresSessionInteractions(application, protocol, settings);
        this.controls = new PostgresSessionControls(application, protocol, settings, interactions);
        this.views = new PostgresSessionViews(protocol.scope(), settings);
        this.turns = new PostgresSessionTurnLifecycle(application, protocol, settings, interactions, this);
        this.publications = new PostgresSessionPublication(protocol, settings, this);
        this.sourceAdoptions = new PostgresContextAdoptions(protocol.scope(), settings, null, Optional.empty());
        protocol.transaction(c -> {
            try (var schema = c.createStatement()) {
                schema
                    .executeQuery(
                            "SELECT 1 FROM cfa_durable_session_effect_revision,cfa_durable_session_turn_effect,"
                            + "cfa_session_effect_item,cfa_session_effect_material LIMIT 0")
                    .close();
            }
            var pg = (EffectiveProfile.PgExecution) settings.profile().value().execution();
            var row = one(c, "SELECT * FROM cfa_durable_application_domain WHERE singleton=true FOR UPDATE");
            if (!protocol.scope().equals(row.text("scope_id"))) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            if (!"cfa.pg-session/1".equals(row.text("schema_contract"))
                    || !pg.transactionDomainRef().equals(row.text("transaction_domain_ref"))
                    || !digest(pg.qualificationRef()).equals(row.text("deployment_qualification_ref"))
                    || !settings.storageNamespaceRef().equals(row.text("content_tenant"))) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            return null;
        });
        if (!targetContractView && (interactions.enabled() || ManagedProfileCapabilities.context(settings.profile())
                || ManagedProfileCapabilities.child(settings.profile()))) {
            application.inbox().installSessionAuthority(interactions);
        }
    }

    /**
     * Accepts an exact interaction response under the actor's current response authority.
     * The retained receipt does not by itself prove that the native wait adopted the response.
     * @param actor currently authenticated interaction actor
     * @param key stable actor-scoped command key used for exact replay
     * @param raw original response command document
     * @param context exact interaction context in which the response is decoded
     * @return the retained response command receipt
     */
    public CommandReceipt respond(TrustedInteractionActor actor, String key, RawJsonDocument raw,
            CommandReadContext.Respond context) {
        return interactions.respond(actor, key, raw, context);
    }

    /**
     * Reads an interaction through the actor's current disclosure authority.
     * @param actor currently authenticated interaction actor
     * @param target exact original interaction
     * @return the authorized interaction observation and its read cut
     */
    public ObservationDocument interaction(TrustedInteractionActor actor, InteractionRef target) {
        return interactions.view(actor, target);
    }

    /**
     * Reads retained interaction material after checking current actor disclosure authority.
     * @param actor currently authenticated interaction actor
     * @param scope exact original Session command scope
     * @param contentRef original content identity to disclose
     * @return the authorized material view
     */
    public MaterialView interactionMaterial(TrustedInteractionActor actor, String scope, String contentRef) {
        return interactions.material(actor, scope, contentRef);
    }

    /**
     * Looks up the original actor-scoped response receipt under current read authority.
     * @param actor currently authenticated interaction actor
     * @param target exact original Session
     * @param key original response command key
     * @return the original receipt and observed application state, or an empty receipt when not observed
     */
    public CommandLookup lookupResponse(TrustedInteractionActor actor, SessionRef target, String key) {
        return interactions.lookup(actor, target, key);
    }

    /**
     * Joins an original approval observation to its prepared call, response, and native adoption.
     * An expired or non-approving observation does not yield a verified approval.
     * @param runId exact original native Run identity
     * @param requestRef original approval request content identity
     * @param preparedCallRef original prepared call content identity
     * @param approvalEffectId native approval effect identity
     * @param originalObservationRef original retained approval observation identity
     * @return the verified original approval and native adoption, when present
     */
    public Optional<VerifiedAppliedApproval> observeApproval(String runId, String requestRef, String preparedCallRef,
            String approvalEffectId, String originalObservationRef) {
        return interactions.observeApproval(runId, requestRef, preparedCallRef, approvalEffectId, originalObservationRef);
    }

    void deliverControls(int limit) {
        RuntimeException first=null;
        try{var cancellations=childCancellation;if(cancellations!=null)cancellations.deliver(limit);}catch(RuntimeException failure){first=failure;}
        // A corrupt Context Inbox row must not prevent independent control commands from being delivered.
        try{if(ManagedProfileCapabilities.context(settings.profile()))contextWakes().deliver(limit);}catch(RuntimeException failure){if(first==null)first=failure;else if(first!=failure)first.addSuppressed(failure);}
        try{controls.deliver(limit);}catch(RuntimeException failure){if(first==null)first=failure;else if(first!=failure)first.addSuppressed(failure);}
        try{var wakes=childWakes;if(wakes!=null)wakes.deliver(limit);}catch(RuntimeException failure){if(first==null)first=failure;else if(first!=failure)first.addSuppressed(failure);}
        if(first!=null)throw first;
    }

    /**
     * Returns the owner's open creation scope, allocating one within the original quotas when needed.
     * @param owner currently authenticated owner with read authority
     * @return the open parent scope, supported profile offer, and observed read cut
     */
    public ParentView creationScope(TrustedOwner owner) {
        check(owner, TrustedOwner.Action.READ);
        return protocol.transaction(c -> {
            check(owner, TrustedOwner.Action.READ);
            protocol.lockRequest(c, "owner:" + owner.ownerBindingRef());
            Row parent = optional(c,
                    "SELECT * FROM cfa_durable_parent_scope WHERE scope_id=? AND owner_binding_ref=? AND state='OPEN' FOR UPDATE",
                    protocol.scope(), digest(owner.ownerBindingRef()));
            if (parent == null) {
                if (count(c, "SELECT count(*) FROM cfa_durable_parent_scope WHERE scope_id=? AND owner_binding_ref=?",
                        protocol.scope(), digest(owner.ownerBindingRef())) >= settings.maxParentsPerOwner()) {
                    throw fail(Reason.CAPACITY_EXCEEDED);
                }
                String scope = id();
                Instant now = now(c);
                identity(c, scope, "PARENT", now);
                update(c,
                        "INSERT INTO cfa_durable_parent_scope(parent_scope_ref,scope_id,owner_binding_ref,max_"
                        + "accepted_creates,created_at) VALUES(?,?,?,?,?)", scope, protocol.scope(),
                        digest(owner.ownerBindingRef()), settings.maxCreatesPerParent(), now);
                parent = one(c, "SELECT * FROM cfa_durable_parent_scope WHERE parent_scope_ref=?", scope);
            }
            requireRetainedCommandScope(c, parent, parent.text("parent_scope_ref"));
            var value = settings.profile().value();
            return new ParentView(parent.text("parent_scope_ref"), parent.number("revision"),
                    List.of(ProfileOffer.of(value.id(), value.capabilities(), value.guarantees())),
                    cut(c, owner, parent.text("parent_scope_ref"), parent.number("revision"), 0), "FULL");
        });
    }

    /**
     * Replays an exact original command or atomically accepts a new command in its source domain.
     * Current command authority is checked before original receipt lookup or new admission.
     * @param owner currently authenticated owner with the command's required authority
     * @param key stable command key within the original command scope
     * @param raw original command document used for canonical identity
     * @param context exact target and profile context used to decode the command
     * @return the retained acceptance receipt; control settlement is observed separately
     */
    public CommandReceipt command(TrustedOwner owner, String key, RawJsonDocument raw, CommandReadContext context) {
        if (targetContractView) throw fail(Reason.UNSUPPORTED);
        Objects.requireNonNull(raw);
        Objects.requireNonNull(context);
        key = WireScalars.opaqueRef(key, "commandKey");
        requireContext(owner, context);
        final String originalKey = key;
        Optional<CommandReceipt> existing = original(owner, key, raw, context);
        if (existing.isPresent()) {
            return existing.orElseThrow();
        }
        SelectedCommandReader.DecodedCommand decoded =
                SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION).read(raw, context);
        requireMemoryCommandAuthority(owner, decoded.input());
        if (decoded.input().delegation().isPresent()) {
            throw fail(Reason.UNSUPPORTED);
        }
        if (decoded.input() instanceof ForkSession fork) return fork(owner, originalKey, raw, (CommandReadContext.Fork) context, fork, decoded.canonicalIntent());
        String definition = null;
        SessionBindingResolver.Prepared preparedBinding = null;
        PostgresReleaseAdmissionPolicies.Snapshot policy = null;
        String selectedRelease = null;
        Optional<ReleaseExecutionSubject> preparedSubject=Optional.empty();
        try {
            if (decoded.input() instanceof CreateSession create) {
                if (application.releaseAdmissionEnabled()) {
                    policy = protocol.transaction(c -> application.releasePolicies().current(c));
                    selectedRelease = create.request().releaseRef().orElse(policy.policy().defaultReleaseRef());
                } else {
                    selectedRelease = create.request().releaseRef().orElse(settings.defaultReleaseRef());
                }
                definition = application.requireSessionRelease(selectedRelease);
                preparedSubject=application.executionSubjectForAdmission(selectedRelease);
                if (policy != null && !policy.policy().admittedReleaseRefs().contains(selectedRelease)) {
                    throw fail(Reason.RELEASE_NOT_ADMITTED);
                }
                EffectiveProfile accepted = negotiate(create.request());
                requireConfiguredProfile(accepted);
                if (application.executionRouting().registered()) {
                    try {
                        preparedBinding = settings
                            .sessionBindings()
                            .prepare(owner, selectedRelease, definition, accepted);
                    } catch (SessionAuthorityException controlled) {
                        throw controlled;
                    } catch (RuntimeException unavailable) {
                        throw fail(Reason.RELEASE_UNAVAILABLE);
                    }
                }
            } else if (decoded.input() instanceof Submit submit
                    && submit.request().history().orElse(null) instanceof ExactCommittedHead exact) {
                application.history().atSnapshot(submit.target().sessionId(), exact.head(), 0);
            }
        } catch (RuntimeException unavailable) {
            Optional<CommandReceipt> winner = original(owner, key, raw, context);
            if (winner.isPresent()) {
                return winner.orElseThrow();
            }
            throw unavailable;
        }
        final String preparedDefinition = definition;
        final SessionBindingResolver.Prepared originalBinding = preparedBinding;
        final PostgresReleaseAdmissionPolicies.Snapshot originalPolicy = policy;
        final String originalRelease = selectedRelease;
        final var originalSubject=preparedSubject;
        return protocol.transaction(c -> {
            Row authority = lockAuthority(c, owner, context);
            Row old = commandRow(c, scope(context), originalKey);
            if (old != null) {
                CommandReceipt winner = match(old, raw, context);
                requireMemoryCommandAuthority(owner, decoded.input());
                return winner;
            }
            Instant now = now(c);
            if (decoded.input() instanceof CreateSession create) {
                if (originalPolicy == null) {
                    // A first policy installation takes the same original domain row FOR UPDATE.
                    // The unconfigured policy decision and CREATE remain atomic until commit.
                    one(c, "SELECT scope_id FROM cfa_durable_application_domain WHERE scope_id=? FOR SHARE",
                            protocol.scope());
                    if (application.releasePolicies().initialized(c)) {
                        throw fail(Reason.CONFIG_REVISION_CONFLICT);
                    }
                } else {
                    application.releasePolicies().lockForCreate(c, originalPolicy, originalRelease, originalSubject);
                }
                return create(c, owner, authority, originalKey, create, decoded.canonicalIntent(), now,
                        preparedDefinition, originalBinding, originalRelease, originalPolicy);
            }
            if ("SEALED".equals(authority.text("lifecycle"))) {
                throw fail(Reason.COMMANDS_SEALED);
            }
            EffectiveProfile profile = profile(c, authority);
            CommandReceipt.Kind kind = kind(context);
            if (!profile.value().execution().actions().contains(EffectiveProfile.Action.valueOf(kind.name()))) {
                throw fail(Reason.UNSUPPORTED);
            }
            requireMemoryCommandAuthority(owner, decoded.input());
            if(decoded.input() instanceof SettleChildWork child) {
                return children().lifecycle().settle(c,owner,originalKey,child,decoded.canonicalIntent(),profile,now);
            }
            if (decoded.input() instanceof SubmitChild child) {
                return children().accept(c,owner,originalKey,child,decoded.canonicalIntent(),profile,now);
            }
            if (decoded.input() instanceof ContributeMemory contribute) {
                return memoryCommand(c, owner, originalKey, contribute, decoded.canonicalIntent(), profile, now);
            }
            if (decoded.input() instanceof RevokeMemorySource revoke) {
                return memoryCommand(c, owner, originalKey, revoke, decoded.canonicalIntent(), profile, now);
            }
            if (decoded.input() instanceof PrepareContext prepare) {
                return contextOperations().prepare(c, owner, originalKey, prepare, decoded.canonicalIntent(), profile,
                        now, this::storeContextCommand);
            }
            if (decoded.input() instanceof CancelContextWork cancel) {
                return contextOperations().cancel(c, owner, originalKey, cancel, decoded.canonicalIntent(), profile,
                        now, this::storeContextCommand);
            }
            if (decoded.input() instanceof Submit submit) {
                return submit(c, owner, authority, originalKey, submit, decoded.canonicalIntent(), profile, now);
            }
            if (decoded.input() instanceof UpdateSession update) {
                return updateSession(c, owner, authority, originalKey, update, decoded.canonicalIntent(), profile, now);
            }
            if (decoded.input() instanceof CloseNewWork close) {
                return boundary(c, owner, authority, originalKey, close.target(), false, decoded.canonicalIntent(),
                        profile, now);
            }
            if (decoded.input() instanceof SealCommands seal) {
                return boundary(c, owner, authority, originalKey, seal.target(), true, decoded.canonicalIntent(),
                        profile, now);
            }
            if (decoded.input() instanceof CancelTurn cancel) {
                return cancel(c, owner, authority, originalKey, cancel, decoded.canonicalIntent(), profile, now);
            }
            if (decoded.input() instanceof PauseTurn pause) {
                return pause(c, owner, authority, originalKey, pause.target(), pause, decoded.canonicalIntent(), profile, now);
            }
            if (decoded.input() instanceof ResumeTurn resume) {
                return pause(c, owner, authority, originalKey, resume.target(), resume, decoded.canonicalIntent(), profile, now);
            }
            throw fail(Reason.UNSUPPORTED);
        });
    }

    private Optional<CommandReceipt> original(TrustedOwner owner, String key, RawJsonDocument raw,
            CommandReadContext context) {
        return protocol.transaction(c -> {
            lockAuthority(c, owner, context);
            Row old = commandRow(c, scope(context), key);
            if (old == null) return Optional.empty();
            CommandReceipt original = match(old, raw, context);
            requireMemoryCommandAuthority(owner, SelectedCommandReader.forVersion(CommandIntentCodec.INTENT_VERSION)
                    .read(raw, context).input());
            return Optional.of(original);
        });
    }

    /**
     * Observes an original command receipt and control state in an authorized command scope.
     * @param owner currently authenticated owner with read authority
     * @param scope exact original parent or Session command scope
     * @param key original scoped command key
     * @return the original receipt and current observation cut, or an empty receipt when not observed
     */
    public CommandLookup lookup(TrustedOwner owner, String scope, String key) {
        check(owner, TrustedOwner.Action.READ);
        WireScalars.opaqueRef(scope, "scope");
        WireScalars.opaqueRef(key, "commandKey");
        return protocol.transaction(c -> {
            check(owner, TrustedOwner.Action.READ);
            Row authority = lockScope(c, owner, scope);
            requireRetainedCommandScope(c, authority, scope);
            Row command = commandRow(c, scope, key);
            Optional<ControlView> control = controlView(command);
            return new CommandLookup(scope, authority.number("revision"),
                    command == null ? Optional.empty() : Optional.of(receipt(command)), control,
                    cut(c, owner, scope, authority.number("revision"), authority.numberOr("visibility_revision", 0)),
                    "FULL");
        });
    }

    /**
     * Observes an original command receipt and control state for the exact Session.
     * @param owner currently authenticated owner with read authority
     * @param target exact original Session
     * @param key original scoped command key
     * @return the original receipt and current observation cut, or an empty receipt when not observed
     */
    public CommandLookup lookup(TrustedOwner owner, SessionRef target, String key) {
        check(owner, TrustedOwner.Action.READ);
        WireScalars.opaqueRef(key, "commandKey");
        return protocol.transaction(c -> {
            Row head = lockAuthorizedSession(c, owner, target, TrustedOwner.Action.READ);
            requireRetainedCommandScope(c, head, target.scope());
            refreshSessionEffects(c, target, head.number("revision"), effects);
            head = one(c, "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?",
                    protocol.scope(), target.sessionId());
            Row command = commandRow(c, target.scope(), key);
            Optional<ControlView> control = controlView(command);
            return new CommandLookup(target.scope(), head.number("revision"),
                    command == null ? Optional.empty() : Optional.of(receipt(command)), control,
                    cut(c, owner, target.scope(), head.number("revision"), head.number("visibility_revision")), "FULL");
        });
    }

    /** Reads shared-owner Memory without changing any command or current claim selection. */
    public MemoryScopeResponse memory(TrustedOwner owner, SessionRef target) {
        requireMemoryAuthority(owner, false);
        try {
            return observed(owner, c -> {
                Row head = lockAuthorizedSession(c, owner, target, TrustedOwner.Action.READ);
                if (!ManagedProfileCapabilities.memory(profile(c, head))) throw fail(Reason.UNSUPPORTED);
                var assembly = requireMemoryAssembly();
                MemoryScopeRef scope = assembly.memory().scope(c, owner, target);
                var inspected = assembly.memory().inspectAll(c, scope);
                var current = sourceAdoptions().lockMemorySources(c, inspected.originalSources());
                // Another Session may have contributed while Context locks were acquired. Do not
                // inspect new sources after taking Memory; the caller can retry this observation.
                var locked = assembly.memory().lock(c, scope);
                if (locked.state().revision != inspected.scopeRevision()) throw fail(Reason.VIEW_CHANGED);
                requireMemoryAuthority(owner, false);
                var result = assembly.memory().observe(c, owner, target, current);
                requireMemoryAuthority(owner, false);
                return result;
            });
        } catch (PostgresSessionMemory.Refused refused) { throw memoryFailure(refused, true); }
    }

    private CommandReceipt memoryCommand(Connection c, TrustedOwner owner, String key, CommandIntentInput input,
            CanonicalMaterial intent, EffectiveProfile profile, Instant now) throws SQLException {
        if (!ManagedProfileCapabilities.memory(profile)) throw fail(Reason.UNSUPPORTED);
        var assembly = requireMemoryAssembly();
        try {
            SessionRef target = input instanceof ContributeMemory value ? value.target() : ((RevokeMemorySource) input).target();
            var scope = assembly.memory().scope(c, owner, target);
            var references = input instanceof ContributeMemory value ? value.request().sources()
                    : List.of(((RevokeMemorySource) input).request().source());
            var resolved = new ArrayList<PostgresMemorySource>();
            for (var reference : references) resolved.add(assembly.sources().resolve(c, owner, reference));
            List<MemoryClaimVersion> inherited = resolved.stream().flatMap(value -> value.inheritedClaims().stream()).distinct().toList();
            var closure = new ArrayList<>(resolved);
            closure.addAll(assembly.memory().inspect(c, scope, inherited).originalSources());
            var current = sourceAdoptions().lockMemorySources(c, closure);
            requireMemoryCommandAuthority(owner, input);
            if (input instanceof ContributeMemory value)
                return assembly.memory().contribute(c, owner, key, value, intent, profile, now, resolved, current, this::storeMemoryCommand);
            return assembly.memory().revoke(c, owner, key, (RevokeMemorySource) input, intent, profile, now,
                    resolved.get(0), current, this::storeMemoryCommand);
        } catch (PostgresSessionMemory.Refused refused) { throw memoryFailure(refused, false); }
    }

    private void storeMemoryCommand(Connection c, TrustedOwner owner, String key, CommandReceipt receipt,
            CanonicalMaterial intent, SessionRef target) throws SQLException {
        storeCommand(c, owner, key, receipt, intent, target.sessionId(), null, null, null, receipt.acceptedAt(), null);
    }

    private void requireMemoryCommandAuthority(TrustedOwner owner, CommandIntentInput input) {
        if (input instanceof ContributeMemory) {
            check(owner, TrustedOwner.Action.CONTRIBUTE_MEMORY); requireMemoryAuthority(owner, false);
        } else if (input instanceof RevokeMemorySource) {
            check(owner, TrustedOwner.Action.REVOKE_MEMORY_SOURCE); requireMemoryAuthority(owner, false);
        } else if (input instanceof Submit submit && submit.request().memory().isPresent()) {
            requireMemoryAuthority(owner, true);
        }
    }

    private void requireMemoryAuthority(TrustedOwner owner, boolean use) {
        check(owner, TrustedOwner.Action.READ);
        if (use) check(owner, TrustedOwner.Action.USE_MEMORY);
        var authorization = requireMemoryAssembly().authorization();
        if (!authorization.permits(owner.actor(), owner.ownerBindingRef(), MemoryAuthorization.Access.READ)
                || use && !authorization.permits(owner.actor(), owner.ownerBindingRef(), MemoryAuthorization.Access.USE_MEMORY))
            throw fail(Reason.UNAUTHORIZED);
    }

    static SessionAuthorityException memoryFailure(PostgresSessionMemory.Refused refused, boolean observation) {
        return fail(switch (refused.code()) {
            case "memory.revision-conflict" -> Reason.MEMORY_REVISION_CONFLICT;
            case "memory.source-invalidated" -> Reason.MEMORY_SOURCE_INVALIDATED;
            case "memory.scope-closed" -> Reason.MEMORY_SCOPE_CLOSED;
            case "memory.provenance-unavailable" -> Reason.MEMORY_PROVENANCE_UNAVAILABLE;
            case "memory.source-closure-capacity", "memory.capacity-exceeded" -> observation ? Reason.OBSERVATION_CAPACITY : Reason.CAPACITY_EXCEEDED;
            default -> Reason.INTEGRITY_FAILURE;
        });
    }

    /** Reads Context revisions without starting or adopting work. */
    public ContextStateResponse contextState(TrustedOwner owner, SessionRef target) {
        check(owner, TrustedOwner.Action.READ);
        return observed(owner, c -> {
            Row head = lockAuthorizedSession(c, owner, target, TrustedOwner.Action.READ);
            requireContextProfile(c, head);
            io.github.ohyusu.longo.durable.session.ReadCut observed = cut(c, owner, target.scope(), head.number("revision"), head.number("visibility_revision"));
            return new ContextStateResponse(target, publicCut(observed),
                    head.number("context_revision"), head.number("head_position"));
        });
    }

    /** Reads the exact original preparation under current owner disclosure authority. */
    public ContextWorkResponse contextWork(TrustedOwner owner,
            SessionRef target, CommandRef preparation) {
        check(owner, TrustedOwner.Action.READ);
        if (!target.scope().equals(preparation.scope())) throw fail(Reason.NOT_FOUND);
        return observed(owner, c -> {
            Row head = lockAuthorizedSession(c, owner, target, TrustedOwner.Action.READ);
            requireContextProfile(c, head);
            Row command = one(c, "SELECT * FROM cfa_durable_command WHERE scope_id=? AND owner_session_id=? AND command_id=?",
                    protocol.scope(), target.sessionId(), preparation.commandId());
            CommandReceipt original = receipt(command);
            if (original.kind() != CommandReceipt.Kind.PREPARE_CONTEXT) throw fail(Reason.NOT_FOUND);
            io.github.ohyusu.longo.durable.session.ReadCut observed = cut(c, owner, target.scope(), head.number("revision"), head.number("visibility_revision"));
            return requireContextAssembly().views().work(c, head, original, publicCut(observed));
        });
    }

    /** Reads original Child work with current READ authority; it never dispatches or adopts. */
    public ChildWorkResponse childWork(TrustedOwner owner,SessionRef target,CommandRef work) {
        check(owner,TrustedOwner.Action.READ);
        if(!target.scope().equals(work.scope()))throw fail(Reason.NOT_FOUND);
        return observed(owner,c->{
            Row head=lockAuthorizedSession(c,owner,target,TrustedOwner.Action.READ);
            if(!ManagedProfileCapabilities.child(profile(c,head)))throw fail(Reason.UNSUPPORTED);
            return children().observe(c,head,target,work,publicCut(cut(c,owner,target.scope(),head.number("revision"),head.number("visibility_revision"))));
        });
    }

    private void requireContextProfile(Connection c, Row head) throws SQLException {
        requireContextAssembly();
        if (!ManagedProfileCapabilities.context(profile(c, head))) throw fail(Reason.UNSUPPORTED);
    }

    private static ReadCut publicCut(io.github.ohyusu.longo.durable.session.ReadCut cut) {
        return ReadCut.of(cut.scope(), cut.revision(), cut.viewRef(), cut.observedAt());
    }

    /**
     * Rechecks whether this original Turn's model-derived contents may be disclosed now.
     * This uses the same retained source and current resource policy as outputs and history;
     * a readable status alone does not authorize payload disclosure. The boolean is not a grant
     * for a later observation and is never retained by the authority.
     *
     * @param owner currently authenticated original owner with READ authority
     * @param target exact original Turn
     * @return current source-content disclosure decision
     */
    public boolean canDiscloseTurnContents(TrustedOwner owner, TurnRef target) {
        check(owner, TrustedOwner.Action.READ);
        return observed(owner, c -> {
            ReadSession read = readSession(c, owner, target.sessionRef());
            turn(c, target);
            return read.observations().outputsDisclosable(c, owner, target.sessionRef());
        });
    }

    /**
     * Reads a bounded page of adopted Turn outputs under current disclosure authority.
     * @param owner currently authenticated owner with read authority
     * @param target exact original Turn
     * @param pageRef retained page continuation, or empty for the initial page
     * @return the authorized output page with its read cut
     */
    public OutputPage outputs(TrustedOwner owner, TurnRef target, Optional<String> pageRef) {
        check(owner, TrustedOwner.Action.READ);
        return observed(owner, c -> {
            ReadSession read = readSession(c, owner, target.sessionRef());
            Row head = read.head();
            return read.observations().outputs(c, owner, target,
                    cut(c, owner, target.sessionRef().scope(), head.number("revision"),
                            head.number("visibility_revision")), Objects.requireNonNull(pageRef));
        });
    }

    /**
     * Reads a bounded page of original Turn effects under current disclosure authority.
     * @param owner currently authenticated owner with read authority
     * @param target exact original Turn
     * @param pageRef retained page continuation, or empty for the initial page
     * @return the authorized effect observations with their read cut
     */
    public EffectPage effects(TrustedOwner owner, TurnRef target, Optional<String> pageRef) {
        check(owner, TrustedOwner.Action.READ);
        return observed(owner, c -> {
            ReadSession read = readSession(c, owner, target.sessionRef());
            Row head = read.head();
            turn(c, target);
            return read.observations().effects(c, owner, target,
                    cut(c, owner, target.sessionRef().scope(), head.number("revision"),
                            head.number("visibility_revision")), Objects.requireNonNull(pageRef));
        });
    }

    /**
     * Reads retained material through the original scope and current disclosure policy.
     * @param owner currently authenticated owner with read authority
     * @param scope exact original parent or Session command scope
     * @param contentRef original content identity to disclose
     * @return the authorized material view
     */
    public MaterialView material(TrustedOwner owner, String scope, String contentRef) {
        check(owner, TrustedOwner.Action.READ);
        return observed(owner, c -> {
            check(owner, TrustedOwner.Action.READ);
            Row head = lockScope(c, owner, WireScalars.opaqueRef(scope, "scope"));
            if (head.text("session_id") != null) {
                EffectiveProfile sessionProfile = profile(c, head);
                if (ManagedProfileCapabilities.memory(sessionProfile)) {
                    var assembly = requireMemoryAssembly();
                    var memoryMaterial = PostgresMemoryMaterials.material(c, settings, assembly.memory(),
                            assembly.authorization(), owner, SessionRef.of(scope, head.text("session_id")), contentRef);
                    if (memoryMaterial.isPresent()) return memoryMaterial.orElseThrow();
                }
                if (ManagedProfileCapabilities.context(sessionProfile)) {
                    var contextMaterial = requireContextAssembly().views().material(c, head, contentRef);
                    if (contextMaterial.isPresent()) return contextMaterial.orElseThrow();
                }
                var scopedEffects = effects.forRead(c, SessionRef.of(scope, head.text("session_id")));
                refreshSessionEffects(c, SessionRef.of(scope, head.text("session_id")), head.number("revision"), scopedEffects);
                return new PostgresSessionObservations(protocol.scope(), settings, scopedEffects)
                        .material(c, owner, scope, contentRef);
            }
            return observations.material(c, owner, scope, contentRef);
        });
    }

    /**
     * Observes the original Turn, its adopted state, and closure evidence at one read cut.
     * @param owner currently authenticated owner with read authority
     * @param target exact original Turn
     * @return the authorized Turn observation
     */
    public TurnView turn(TrustedOwner owner, TurnRef target) {
        check(owner, TrustedOwner.Action.READ);
        return observed(owner, c -> {
            ReadSession read = readSession(c, owner, target.sessionRef());
            Row head = read.head();
            io.github.ohyusu.longo.durable.session.ReadCut cut =
                    cut(c, owner, target.sessionRef().scope(), head.number("revision"),
                            head.number("visibility_revision"));
            return turnView(c, owner, target, cut, null, read);
        });
    }

    /**
     * Reads only through the original Session authority; unsupported projections never invent an empty view.
     * @param owner currently authenticated owner with read authority
     * @param target exact original interaction
     * @return the authorized interaction observation and its read cut
     */
    public ObservationDocument interaction(TrustedOwner owner, InteractionRef target) {
        check(owner, TrustedOwner.Action.READ);
        return observed(owner, c -> {
            ReadSession read = readSession(c, owner, target.turnRef().sessionRef());
            Row head = read.head();
            turn(c, target.turnRef());
            return interactions.ownerView(c, target,
                    cut(c, owner, target.turnRef().sessionRef().scope(), head.number("revision"),
                            head.number("visibility_revision")));
        });
    }

    TurnView turnView(Connection c, TrustedOwner owner, TurnRef target, io.github.ohyusu.longo.durable.session.ReadCut observed, String parentSnapshot,
            ReadSession read)
            throws SQLException {
        Row turn = turn(c, target);
        CommandReceipt submit =
                receipt(one(c, "SELECT * FROM cfa_durable_command WHERE command_id=?", turn.text("submit_command_id")));
        UUID run = (UUID) turn.value("run_id");
        boolean discloseResults = read.observations().outputsDisclosable(c, owner, target.sessionRef());
        Optional<DurableAgentResult> result = !discloseResults || run == null || !"TERMINAL".equals(turn.text("state"))
                ? Optional.empty()
                : Optional.of(application.sessionResult(c, new ProcessRunId(run.toString())));
        Optional<AgentResult> agentResult = result
            .filter(v -> v instanceof DurableAgentResult.Completed)
            .map(v -> ((DurableAgentResult.Completed) v).result());
        Optional<TurnView.TerminationReason> termination =
                Optional.ofNullable(turn.text("rejection_reason")).map(TurnView.TerminationReason::valueOf);
        OutputPage outputs = read.observations().outputs(c, owner, target, observed, Optional.empty(), parentSnapshot);
        EffectPage effects = read.observations().effects(c, owner, target, observed, Optional.empty(), parentSnapshot);
        var interactionView = interactions.forTurn(c, target, run);
        boolean childBlocked=headChildEnabled(read.head())&&children().lifecycle().blocked(c,turn);
        boolean nativeReview = run != null && PostgresSessionNativeReview.atCut(
                c, protocol.scope(), target, run, observed.revision());
        TurnView.State progress = PostgresSessionNativeReview.progress(
                turn.text("state"), childBlocked, nativeReview, !interactionView.pending().isEmpty());
        List<InteractionRef> waiting = progress == TurnView.State.WAITING ? interactionView.pending() : List.of();
        long revision = Math.max(turn.number("revision"), interactionView.revision());
        // effects() has already checked every original source and current disclosure in this
        // transaction, including redacted effects. Re-decoding every source solely to compute
        // Turn revision doubles the expensive provenance traversal for each snapshot Turn.
        // Both maxima are source facts at the same cut, not a new observation authority.
        Row sourceRevisions = one(c,
                "SELECT (SELECT COALESCE(MAX(e.revision),0) FROM cfa_durable_session_turn_effect t "
                + "JOIN cfa_durable_session_effect_revision e USING(scope_id,session_id,operation_id) "
                + "WHERE t.scope_id=? AND t.session_id=? AND t.turn_id=? AND t.linked_revision<=? "
                + "AND e.revision<=?) AS effect_revision, "
                + "(SELECT COALESCE(MAX(linked_revision),0) FROM cfa_durable_session_turn_effect "
                + "WHERE scope_id=? AND session_id=? AND turn_id=? AND linked_revision<=?) AS linked_revision",
                protocol.scope(), target.sessionRef().sessionId(), target.turnId(), observed.revision(),
                observed.revision(), protocol.scope(), target.sessionRef().sessionId(), target.turnId(),
                observed.revision());
        revision = Math.max(revision,
                Math.max(sourceRevisions.number("effect_revision"), sourceRevisions.number("linked_revision")));
        if (revision > observed.revision()) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        return new TurnView(target, submit, revision,
                progress, termination, agentResult, submit.acceptedAt(),
                run == null
                ? Optional.empty()
                : Optional.of(
                        new TurnView.Binding(turn.instant("bound_at"), turn.number("applied_history_head"),
                                run.toString())), Optional.ofNullable(turn.instant("terminal_barrier_at")), result,
                observed, outputs, effects, waiting, publications.view(c, turn, observed.revision()));
    }

    /**
     * Observes the exact Turn's pause causes and native settlement under its original v3 profile.
     * @param owner currently authenticated owner with read authority
     * @param target exact original Turn
     * @return the bounded pause-state observation and its read cut
     */
    public TurnPauseResponse pauseState(TrustedOwner owner, TurnRef target) {
        check(owner, TrustedOwner.Action.READ);
        return observed(owner, c -> {
            ReadSession read = readSession(c, owner, target.sessionRef());
            Row head = read.head();
            if (!ManagedProfileCapabilities.pause(profile(c, head))) throw fail(Reason.UNSUPPORTED);
            turn(c, target);
            io.github.ohyusu.longo.durable.session.ReadCut cut = cut(c, owner, target.sessionRef().scope(), head.number("revision"), head.number("visibility_revision"));
            return PostgresSessionPauses.state(c, application, protocol.scope(), target,
                    ReadCut.of(cut.scope(), cut.revision(), cut.viewRef(), cut.observedAt()),
                    head.number("max_session_pause_causes"));
        });
    }

    Optional<ExecutionHoldPolicy> executionHoldPolicy(String requestId) {
        return protocol.transaction(c -> {
            Row head = one(c,"SELECT h.* FROM cfa_durable_session_head h JOIN cfa_durable_submission t ON t.scope_id=h.scope_id AND t.session_id=h.session_id WHERE t.scope_id=? AND t.request_id=?",protocol.scope(),requestId);
            EffectiveProfile profile = profile(c,head);
            long maximum = head.number("max_session_pause_causes");
            if (maximum != profile.value().limits().session().maxSessionPauseCauses()) throw fail(Reason.INTEGRITY_FAILURE);
            if (!ManagedProfileCapabilities.pause(profile)) {
                if (maximum != 0) throw fail(Reason.INTEGRITY_FAILURE);
                return Optional.empty();
            }
            return Optional.of(PostgresSessionPauses.policy(protocol.scope(), maximum));
        });
    }

    /**
     * Observes the current configuration selected by the original Session's retained pointer.
     * @param owner currently authenticated owner with read authority
     * @param target exact original Session with configuration support
     * @return the verified current configuration and its read cut
     */
    public SessionConfigurationResponse configuration(TrustedOwner owner, SessionRef target) {
        check(owner, TrustedOwner.Action.READ);
        return observed(owner, c -> {
            ReadSession read = readSession(c, owner, target);
            Row head = read.head();
            var value = PostgresSessionConfigurations.current(c, settings, protocol.scope(), target)
                    .orElseThrow(() -> fail(Reason.UNSUPPORTED));
            io.github.ohyusu.longo.durable.session.ReadCut cut = cut(c, owner, target.scope(), head.number("revision"), head.number("visibility_revision"));
            return new SessionConfigurationResponse(ReadCut.of(
                    cut.scope(), cut.revision(), cut.viewRef(), cut.observedAt()), value);
        });
    }

    /**
     * Creates a bounded snapshot of retained Session commands, Turns, and interactions.
     * @param owner currently authenticated owner with read authority
     * @param target exact original Session
     * @return the authorized snapshot anchored to one observation cut
     */
    public ObservationDocument snapshot(TrustedOwner owner, SessionRef target) {
        check(owner, TrustedOwner.Action.READ);
        return observed(owner, c -> {
            ReadSession read = readSession(c, owner, target);
            Row head = read.head();
            io.github.ohyusu.longo.durable.session.ReadCut observed =
                    cut(c, owner, target.scope(), head.number("revision"), head.number("visibility_revision"));
            return views.snapshot(c, owner, target, observed, head.text("lifecycle"), head.number("head_position"), head.number("configuration_revision"),
                    commandId -> {
                        Row row = one(c,
                                "SELECT * FROM cfa_durable_command WHERE command_id=? AND scope_id=? AND owner_session_id=?",
                                commandId, protocol.scope(), target.sessionId());
                        Optional<ControlView> control = row.text("application") == null
                        ? Optional.empty()
                        : Optional.of(
                                new ControlView(ControlView.Application.valueOf(row.text("application")),
                                        row.text("disposition_code"), row.number("disposition_revision"),
                                        Optional.ofNullable(publicBasis(row.text("ack_basis"))),
                                        Optional.ofNullable(row.instant("claim_closed_at")),
                                        Optional
                                            .ofNullable(row.text("ack_evidence_ref"))
                                            .map(v -> "sha256:" + v)));
                        return SessionViewCodec.commandValue(receipt(row), control);
                    }, (turn, parent) -> SessionViewCodec.turnValue(turnView(c, owner, turn, observed, parent, read)),
                    interaction -> interactions.viewValue(c, interaction));
        });
    }

    /**
     * Reads a retained snapshot page after rechecking current Session disclosure authority.
     * @param owner currently authenticated owner with read authority
     * @param target exact original Session
     * @param snapshotRef original snapshot identity
     * @param pageRef page identity bound to that snapshot
     * @return the authorized retained snapshot page
     */
    public ObservationDocument snapshotPage(TrustedOwner owner, SessionRef target, String snapshotRef, String pageRef) {
        check(owner, TrustedOwner.Action.READ);
        return observed(owner, c -> {
            // A retained page owns its original data cut. Recheck current authority without
            // making this read a synchronization barrier for unrelated Run/effect sources.
            Row head = lockAuthorizedSession(c, owner, target, TrustedOwner.Action.READ);
            io.github.ohyusu.longo.durable.session.ReadCut observed =
                    cut(c, owner, target.scope(), head.number("revision"), head.number("visibility_revision"));
            return views.page(c, owner, target, observed, snapshotRef, pageRef);
        });
    }

    /**
     * Reads Session revision events with current disclosure checks and a bounded continuation.
     * @param owner currently authenticated owner with read authority
     * @param target exact original Session
     * @param cursor exact event continuation interpreted by the original Session view
     * @return the authorized event page and its observation cut
     */
    public ObservationDocument events(TrustedOwner owner, SessionRef target, String cursor) {
        check(owner, TrustedOwner.Action.READ);
        return observed(owner, c -> {
            ReadSession read = readSession(c, owner, target);
            Row head = read.head();
            io.github.ohyusu.longo.durable.session.ReadCut observed =
                    cut(c, owner, target.scope(), head.number("revision"), head.number("visibility_revision"));
            return views.events(c, owner, target, observed, cursor, connection -> read.observations().outputsDisclosable(connection,
                    owner, target));
        });
    }

    /**
     * Reads canonical history at the observed Session head after checking current history disclosure.
     * @param owner currently authenticated owner with read authority
     * @param target exact original Session
     * @param maximumMessages upper bound requested for the retained history snapshot
     * @return history anchored to the observed original Session head
     */
    public DurableAgentInvocationHistory history(TrustedOwner owner, SessionRef target, int maximumMessages) {
        check(owner, TrustedOwner.Action.READ);
        return observed(owner, c -> {
            ReadSession read = readSession(c, owner, target);
            Row head = read.head();
            read.observations().requireHistoryDisclosure(c, owner, target);
            return application.history().atSnapshot(c, target.sessionId(), head.number("head_position"), maximumMessages);
        });
    }

    static CreateRequest createRequest(io.github.ohyusu.longo.api.session.CreateSessionRequest request) {
        return new CreateRequest(request.releaseRef(),request.requiredGuarantees().map(values -> values.stream()
                .map(value -> new RequiredGuarantee(value.id(),value.version())).toList()),request.requestedLimits()
                .map(value -> new RequestedLimits(value.maxAcceptedTurns(),value.maxQueuedTurns(),value.maxInputBytesPerCommand())));
    }

    private CommandReceipt fork(TrustedOwner owner,String key,RawJsonDocument raw,CommandReadContext.Fork context,
            ForkSession input,CanonicalMaterial intent) {
        try {
        owner.require(TrustedOwner.Action.FORK_SESSION);owner.require(TrustedOwner.Action.CREATE_SESSION);owner.require(TrustedOwner.Action.READ);
        CreateRequest request=createRequest(input.request().target());
        var policy=application.releaseAdmissionEnabled()?protocol.transaction(c->application.releasePolicies().current(c)):null;
        String release=request.releaseRef().orElse(policy==null?settings.defaultReleaseRef():policy.policy().defaultReleaseRef());
        String definition=application.requireSessionRelease(release);
        var subject=application.executionSubjectForAdmission(release);
        if(policy!=null&&!policy.policy().admittedReleaseRefs().contains(release))throw fail(Reason.RELEASE_NOT_ADMITTED);
        var profile=negotiate(request);requireConfiguredProfile(profile);
        if(!profile.value().execution().actions().contains(EffectiveProfile.Action.FORK_SESSION))throw fail(Reason.UNSUPPORTED);
        var binding=application.executionRouting().registered()?settings.sessionBindings().prepare(owner,release,definition,profile):null;
        return protocol.transaction(c->{
            // Child T2 also locks a Session before a target parent scope. Never invert that order.
            Row source=lockAuthorizedSession(c,owner,input.request().source(),TrustedOwner.Action.READ);
            Row parent=lockAuthority(c,owner,context);
            Row previous=commandRow(c,input.parentScope(),key);
            if(previous!=null)return match(previous,raw,context);
            owner.require(TrustedOwner.Action.CREATE_SESSION);owner.require(TrustedOwner.Action.FORK_SESSION);
            if(policy==null){one(c,"SELECT scope_id FROM cfa_durable_application_domain WHERE scope_id=? FOR SHARE",protocol.scope());
                if(application.releasePolicies().initialized(c))throw fail(Reason.CONFIG_REVISION_CONFLICT);}
            else application.releasePolicies().lockForCreate(c,policy,release,subject);
            observations.requireHistoryDisclosure(c,owner,input.request().source());
            var prepared=PostgresSessionForks.prepare(c,protocol.scope(),settings,source,input.request(),profile);
            if(children!=null)children.selections().requireForkSources(c,prepared.history(),profile,owner);
            else if(PostgresChildSelections.requiresBinding(c,protocol.scope(),settings,prepared.history()))throw fail(Reason.UNSUPPORTED);
            sourceAdoptions.requireForkSources(c,source,prepared.history(),profile,owner);
            return allocateSession(c,owner,parent,key,input.parentScope(),request,intent,now(c),definition,binding,release,policy,prepared);
        });
        } catch (RuntimeException failure) {
            // A concurrent original winner takes precedence over changed source/configuration preconditions.
            Optional<CommandReceipt> winner=original(owner,key,raw,context);
            if(winner.isPresent())return winner.orElseThrow();
            throw failure;
        }
    }

    List<AgentMessage> forkHistory(Connection c, String sessionId, PostgresDurableAgentProtocol.SessionFact fact, long maximumBytes, int maximumFacts) throws SQLException {
        Row head=one(c,"SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?",protocol.scope(),sessionId);
        if (fact.position()!=1 || !PostgresForkHistory.GENESIS.equals(fact.fact().schema())
                || !head.text("create_command_id").equals(fact.requestId())) throw fail(Reason.INTEGRITY_FAILURE);
        Row creation=one(c,"SELECT kind,created_session_id FROM cfa_durable_command WHERE command_id=? AND scope_id=?",fact.requestId(),protocol.scope());
        if (!"FORK_SESSION".equals(creation.text("kind")) || !sessionId.equals(creation.text("created_session_id"))) throw fail(Reason.INTEGRITY_FAILURE);
        return PostgresForkHistory.load(c,protocol.scope(),settings,SessionRef.of(head.text("command_scope_ref"),sessionId),fact.fact().payload().bytes(),maximumBytes,maximumFacts).messages();
    }

    private CommandReceipt create(Connection c, TrustedOwner owner, Row parent, String key, CreateSession input,
            CanonicalMaterial intent, Instant now, String definition, SessionBindingResolver.Prepared preparedBinding,
            String release, PostgresReleaseAdmissionPolicies.Snapshot originalPolicy) throws SQLException {
        return allocateSession(c,owner,parent,key,input.parentScope(),input.request(),intent,now,definition,preparedBinding,release,originalPolicy,null);
    }

    /** Shared CREATE/FORK allocator; the caller owns the original parent lock and sole command receipt. */
    private CommandReceipt allocateSession(Connection c,TrustedOwner owner,Row parent,String key,String parentScope,CreateRequest request,
            CanonicalMaterial intent,Instant now,String definition,SessionBindingResolver.Prepared preparedBinding,String release,
            PostgresReleaseAdmissionPolicies.Snapshot originalPolicy,PostgresSessionForks.Prepared fork) throws SQLException {
        if (!"OPEN".equals(parent.text("state"))) {
            throw fail(Reason.NEW_WORK_CLOSED);
        }
        if (parent.number("accepted_create_count") >= parent.number("max_accepted_creates")
                || count(c, "SELECT count(*) FROM cfa_durable_session_head WHERE scope_id=? AND owner_binding_ref=?",
                        protocol.scope(), digest(owner.ownerBindingRef())) >= settings.maxSessionsPerOwner()) {
            throw fail(Reason.CAPACITY_EXCEEDED);
        }
        EffectiveProfile profile = negotiate(request);
        requireConfiguredProfile(profile);
        if (release == null) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        String commandId = id(), scope = id(), sessionId = id();
        long revision = Math.addExact(parent.number("revision"), 1);
        SessionRef ref = SessionRef.of(scope, sessionId);
        CommandReceipt receipt = receipt(fork == null ? CommandReceipt.Kind.CREATE_SESSION : CommandReceipt.Kind.FORK_SESSION,
                parentScope,commandId,revision,now,profile,intent,fork == null ? CommandReceipt.SessionCreated.of(ref)
                        : new CommandReceipt.SessionForked(ref,fork.source(),1));
        boolean registered = application.executionRouting().registered();
        if (registered
                && (preparedBinding == null || !preparedBinding.release().digest().equals(release)
                || !preparedBinding.definitionDigest().equals(definition) || !preparedBinding
            .profile()
            .equals(profile))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        identity(c, scope, "SESSION", now);
        String bindingRef = registered
                ? PostgresSessionBindings.retain(c, settings, preparedBinding.bind(ref, now), preparedBinding)
                : null;
        String policyRef = originalPolicy == null
                ? null
                : PostgresSessionMaterials.retain(c, settings, scope, "SESSION", sessionId,
                        originalPolicy.policy().schema(), originalPolicy.material().bytes());
        if (originalPolicy != null && !originalPolicy.policyRef().equals(policyRef)) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        var limits = profile.value().limits().session();
        var retention = (EffectiveProfile.PgRetention) profile.value().retention();
        SessionConfiguration configuration = ManagedProfileCapabilities.configuration(profile)
                ? SessionConfiguration.initial(ref, RunLimits.defaults()) : null;
        String configurationRef = configuration == null ? null
                : digest(PostgresSessionConfigurations.retain(c, settings, configuration, "SESSION", sessionId));
        update(c,
                "INSERT INTO cfa_durable_session_head(scope_id,session_id,command_scope_ref,parent_scope_"
                + "ref,create_command_id,owner_binding_ref,release_ref,definition_digest,profile_ref,session_binding_ref,execution_registration_ref,execution_requirement_ref,creation_policy_ref,created_"
                + "at,max_input_bytes_per_command,max_retained_input_bytes,max_accepted_turns,max_queued_"
                + "turns,max_extra_cancel_commands,max_interactions_per_turn,max_logical_commands,receipt_"
                + "after_seal_seconds,stable_event_after_seal_seconds,configuration_ref,initial_configuration_ref,max_session_updates,max_session_pause_causes,"
                + "max_context_preparations,max_context_pending,max_context_retained_bytes,max_memory_contributions,max_memory_revocations,max_child_sessions,max_child_goals) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?"
                + ",?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)", protocol.scope(), sessionId, scope, parentScope, commandId,
                digest(owner.ownerBindingRef()), digest(release), definition, digest(profile.digest()),
                bindingRef == null ? null : digest(bindingRef),
                registered ? digest(preparedBinding.executionRegistration().digest()) : null,
                registered ? digest(preparedBinding.executionRequirement().digest()) : null,
                policyRef == null ? null : digest(policyRef), now, limits.maxInputBytesPerCommand(),
                limits.maxRetainedInputBytes(), limits.maxAcceptedTurns(), limits.maxQueuedTurns(),
                limits.maxExtraCancelCommands(), limits.maxInteractionsPerTurn(), limits.maxAcceptedCommands(),
                retention.receiptAfterSealSeconds(), retention.stableEventAfterSealOrCommitSeconds(),
                configurationRef, configurationRef, limits.maxSessionUpdates(), limits.maxSessionPauseCauses(),
                profile.value().limits().context().map(EffectiveProfile.ContextLimits::maxPreparations).orElse(0L),
                profile.value().limits().context().map(EffectiveProfile.ContextLimits::maxPendingPreparations).orElse(0L),
                profile.value().limits().context().map(EffectiveProfile.ContextLimits::maxRetainedCandidateBytes).orElse(0L),
                profile.value().limits().memory().map(EffectiveProfile.MemoryLimits::maxContributions).orElse(0L),
                profile.value().limits().memory().map(EffectiveProfile.MemoryLimits::maxSourceRevocations).orElse(0L),
                limits.maxChildSessions(),limits.maxChildGoals());
        if (ManagedProfileCapabilities.memory(profile)) requireMemoryAssembly().memory().bind(c, owner, ref);
        storeCommand(c, owner, key, receipt, intent, null, sessionId, null, null, now, null);
        if (fork != null) PostgresSessionForks.publish(c,protocol.scope(),settings,ref,receipt,intent,fork);
        update(c,
                "UPDATE cfa_durable_parent_scope SET revision=?,accepted_create_count=accepted_create_count+1 WHERE parent_scope_ref=?",
                revision, parentScope);
        return receipt;
    }

    private CommandReceipt submit(Connection c, TrustedOwner owner, Row head, String key, Submit input,
            CanonicalMaterial intent, EffectiveProfile profile, Instant now) throws SQLException {
        if (input.request().memory().isPresent()) {
            if (!ManagedProfileCapabilities.memory(profile)) throw fail(Reason.UNSUPPORTED);
            requireMemoryCommandAuthority(owner, input);
            var scope = requireMemoryAssembly().memory().scope(c, owner, input.target());
            if (!scope.equals(input.request().memory().orElseThrow().scope())) throw fail(Reason.MEMORY_REVISION_CONFLICT);
        }
        if (input.request().context().isPresent()) {
            if (!ManagedProfileCapabilities.context(profile) || !contextEnabled()
                    || !profile.value().execution().actions().contains(EffectiveProfile.Action.USE_CONTEXT)) throw fail(Reason.UNSUPPORTED);
            owner.require(TrustedOwner.Action.READ); owner.require(TrustedOwner.Action.USE_CONTEXT);
            contextAdoptions().requireSubmit(c, head, input.request().context().orElseThrow());
        }
        if (!"OPEN".equals(head.text("lifecycle"))) {
            throw fail(Reason.NEW_WORK_CLOSED);
        }
        Optional<SessionConfiguration> configuration = PostgresSessionConfigurations.current(c, settings, protocol.scope(), input.target());
        if (input.request().expectedConfigRevision().isPresent()
                && input.request().expectedConfigRevision().getAsLong() != configuration.map(SessionConfiguration::revision).orElse(0L)) {
            throw fail(Reason.CONFIG_REVISION_CONFLICT);
        }
        Instant deadline = input.request().deadline().orElse(null);
        if (deadline != null && !deadline.isAfter(now)) {
            throw fail(Reason.DEADLINE_EXCEEDED);
        }
        Long history = input
            .request()
            .history()
            .filter(v -> v instanceof ExactCommittedHead)
            .map(v -> ((ExactCommittedHead) v).head())
            .orElse(null);
        if (history != null && history > head.number("head_position")) {
            throw fail(Reason.INVALID_HISTORY_HEAD);
        }
        CanonicalMaterial content = CommandIntentCodec.encodeUserInput(input.request().input());
        if (head.number("accepted_turn_count") >= head.number("max_accepted_turns")
                || content.byteLength() > head.number("max_input_bytes_per_command")
                || content.byteLength() > head.number("max_retained_input_bytes") - head.number("retained_input_bytes")
                || count(c,
                        "SELECT count(*) FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND state='QUEUED'",
                        protocol.scope(), input.target().sessionId()) >= head.number("max_queued_turns")) {
            throw fail(Reason.CAPACITY_EXCEEDED);
        }
        long revision = Math.addExact(head.number("revision"), 1);
        String commandId = id(), turnId = id();
        var target = TurnRef.of(input.target(), turnId);
        var receipt = receipt(CommandReceipt.Kind.SUBMIT, input.target().scope(), commandId, revision, now, profile,
                intent, CommandReceipt.TurnAccepted.of(target));
        AgentMessage message = AgentMessage
            .builder(MessageId.of(id()), MessageRole.USER)
            .content(input.request().input().content())
            .metadata(input.request().input().metadata().orElse(Map.of()))
            .build();
        var runtimeRequest = new AgentRequest(List.of(message), input.request().input().metadata().orElse(Map.of()),
                configuration.map(SessionConfiguration::runLimits).orElseGet(RunLimits::defaults));
        var command = new DurableAgentCommand(commandId, head.text("definition_digest"), runtimeRequest,
                input.target().sessionId(), history, deadline);
        storeCommand(c, owner, key, receipt, intent, input.target().sessionId(), null, turnId, null, now, null);
        if (configuration.isPresent()) PostgresSessionConfigurations.retain(c, settings, configuration.orElseThrow(), "TURN", turnId);
        update(c,
                "INSERT INTO cfa_durable_submission(scope_id,request_id,session_id,queue_sequence,"
                + "canonical_intent,definition_id,request_payload,fixed_history_head,accepted_at,expires_at,"
                + "execution_deadline,state,turn_id,submit_command_id,input_byte_length,release_ref,input_"
                + "schema,input_bytes,input_digest,history_policy,revision,configuration_ref) VALUES(?,?,?,?,?,?,?,?,?,?,?,"
                + "'QUEUED',?,?,?,?,?,?,?,?,?,?)", protocol.scope(), commandId, input.target().sessionId(),
                head.number("accepted_turn_count") + 1, command.encode(), head.text("definition_digest"),
                command.encode(), history, now, deadline, deadline, turnId, commandId, content.byteLength(),
                head.text("release_ref"), "cfa.user-input/1", content.bytes(), digest(content.digest()),
                history == null ? "SERIAL_COMMITTED_AT_START" : "EXACT_COMMITTED_HEAD", revision,
                configuration.map(v -> digest(v.digest())).orElse(null));
        update(c,
                "UPDATE cfa_durable_session_head SET revision=?,accepted_turn_count=accepted_turn_count+1,"
                + "accepted_command_count=accepted_command_count+1,retained_input_bytes=retained_input_"
                + "bytes+? WHERE scope_id=? AND session_id=?", revision, content.byteLength(), protocol.scope(),
                input.target().sessionId());
        event(c, input.target().sessionId(), revision, "COMMAND_ADMITTED", CommandReceiptCodec.encode(receipt).bytes());
        return receipt;
    }

    private CommandReceipt updateSession(Connection c, TrustedOwner owner, Row head, String key, UpdateSession input,
            CanonicalMaterial intent, EffectiveProfile profile, Instant now) throws SQLException {
        SessionConfiguration current = PostgresSessionConfigurations.current(c, settings, protocol.scope(), input.target())
                .orElseThrow(() -> fail(Reason.UNSUPPORTED));
        if (head.number("accepted_update_count") >= head.number("max_session_updates")) throw fail(Reason.CAPACITY_EXCEEDED);
        if (input.request().expectedRevision() != current.revision()) throw fail(Reason.CONFIG_REVISION_CONFLICT);
        long revision = Math.addExact(head.number("revision"), 1);
        String commandId = id();
        SessionConfiguration next;
        try { next = current.updated(input.request(), CommandRef.of(input.target().scope(), commandId), revision); }
        catch (IllegalArgumentException ceiling) { throw fail(Reason.CONFIGURATION_LIMIT_EXCEEDED); }
        var receipt = receipt(CommandReceipt.Kind.UPDATE_SESSION, input.target().scope(), commandId, revision, now,
                profile, intent, CommandReceipt.SessionUpdated.of(next));
        PostgresSessionConfigurations.retain(c, settings, next, "SESSION", input.target().sessionId());
        PostgresSessionConfigurations.retain(c, settings, next, "COMMAND", commandId);
        storeCommand(c, owner, key, receipt, intent, input.target().sessionId(), null, null, null, now, null);
        update(c, "UPDATE cfa_durable_session_head SET configuration_ref=?,configuration_revision=?,"
                + "accepted_update_count=accepted_update_count+1,accepted_command_count=accepted_command_count+1,revision=? "
                + "WHERE scope_id=? AND session_id=?", digest(next.digest()), next.revision(), revision,
                protocol.scope(), input.target().sessionId());
        event(c, input.target().sessionId(), revision, "COMMAND_ADMITTED", CommandReceiptCodec.encode(receipt).bytes());
        return receipt;
    }

    private CommandReceipt boundary(Connection c, TrustedOwner owner, Row head, String key, SessionRef target,
            boolean seal, CanonicalMaterial intent, EffectiveProfile profile, Instant now) throws SQLException {
        if (!seal && !"OPEN".equals(head.text("lifecycle"))) {
            throw fail(Reason.NEW_WORK_CLOSED);
        }
        if (seal
                && (!"NEW_WORK_CLOSED".equals(head.text("lifecycle"))
                || count(c,
                        "SELECT count(*) FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND state<>'TERMINAL'",
                        protocol.scope(), target.sessionId()) != 0)) {
            throw fail(Reason.NOT_QUIESCENT);
        }
        long revision = Math.addExact(head.number("revision"), 1);
        String commandId = id();
        var receipt = receipt(seal ? CommandReceipt.Kind.SEAL_COMMANDS : CommandReceipt.Kind.CLOSE_NEW_WORK,
                target.scope(), commandId, revision, now, profile, intent,
                CommandReceipt.SessionBoundaryTargeted.of(target,
                        seal ? CommandReceipt.Boundary.SEALED : CommandReceipt.Boundary.NEW_WORK_CLOSED));
        storeCommand(c, owner, key, receipt, intent, target.sessionId(), null, null, "APPLIED", now, "SESSION_ATOMIC");
        update(c,
                seal
                ? "UPDATE cfa_durable_session_head SET lifecycle='SEALED',seal_command_id=?,sealed_at=?,"
                + "revision=?,accepted_command_count=accepted_command_count+1 WHERE scope_id=? AND session_" + "id=?"
                : "UPDATE cfa_durable_session_head SET lifecycle='NEW_WORK_CLOSED',close_command_id=?,closed_"
                + "at=?,revision=?,accepted_command_count=accepted_command_count+1 WHERE scope_id=? AND "
                + "session_id=?", commandId, now, revision, protocol.scope(), target.sessionId());
        event(c, target.sessionId(), revision, "SESSION_BOUNDARY", CommandReceiptCodec.encode(receipt).bytes());
        return receipt;
    }

    private CommandReceipt cancel(Connection c, TrustedOwner owner, Row head, String key, CancelTurn input,
            CanonicalMaterial intent, EffectiveProfile profile, Instant now) throws SQLException {
        Row turn = turn(c, input.target());
        if ("TERMINAL".equals(turn.text("state"))) {
            throw fail(Reason.TARGET_TERMINAL);
        }
        boolean extra = turn.text("first_cancel_command_id") != null;
        if (extra && head.number("extra_cancel_count") >= head.number("max_extra_cancel_commands")) {
            throw fail(Reason.CAPACITY_EXCEEDED);
        }
        boolean bound = "BOUND".equals(turn.text("state"));
        long revision = Math.addExact(head.number("revision"), 1);
        String commandId = id();
        var receipt = receipt(CommandReceipt.Kind.CANCEL_TURN, input.target().sessionRef().scope(), commandId, revision,
                now, profile, intent, CommandReceipt.TurnTargeted.of(input.target()));
        storeCommand(c, owner, key, receipt, intent, input.target().sessionRef().sessionId(), null,
                input.target().turnId(), bound ? "PENDING" : "APPLIED", now, bound ? null : "QUEUED_ATOMIC",
                bound ? (UUID) turn.value("run_id") : null);
        update(c,
                "UPDATE cfa_durable_submission SET first_cancel_command_id=COALESCE(first_cancel_command_"
                + "id,?) WHERE scope_id=? AND session_id=? AND turn_id=?", commandId, protocol.scope(),
                input.target().sessionRef().sessionId(), input.target().turnId());
        if (!bound) {
            turns.terminal(c, turn, TurnView.TerminationReason.CANCELLED, now, revision, null, 0);
        }
        update(c,
                "UPDATE cfa_durable_session_head SET revision=?,accepted_command_count=accepted_command_"
                + "count+1,extra_cancel_count=extra_cancel_count+? WHERE scope_id=? AND session_id=?", revision,
                extra ? 1 : 0, protocol.scope(), input.target().sessionRef().sessionId());
        event(c, input.target().sessionRef().sessionId(), revision, "CONTROL_OBSERVED",
                CommandReceiptCodec.encode(receipt).bytes());
        return receipt;
    }

    private CommandReceipt pause(Connection c, TrustedOwner owner, Row head, String key, TurnRef target,
            CommandIntentInput input, CanonicalMaterial intent, EffectiveProfile profile, Instant now) throws SQLException {
        if (!ManagedProfileCapabilities.pause(profile) || head.number("max_session_pause_causes")!=profile.value().limits().session().maxSessionPauseCauses()) throw fail(Reason.UNSUPPORTED);
        Row turn=turn(c,target);
        if ("TERMINAL".equals(turn.text("state"))) throw fail(Reason.TARGET_TERMINAL);
        boolean add=input instanceof PauseTurn;
        String commandId=id();
        PauseCauseRef cause;
        if(add) {
            if(head.number("accepted_pause_count")>=head.number("max_session_pause_causes")) throw fail(Reason.CAPACITY_EXCEEDED);
            cause=new PauseCauseRef(target,CommandRef.of(target.sessionRef().scope(),commandId));
        } else {
            cause=((ResumeTurn)input).request().causeRef();
            if(!cause.turnRef().equals(target)) throw fail(Reason.NOT_FOUND);
            Row original=optional(c,"SELECT * FROM cfa_durable_command WHERE scope_id=? AND scope_ref=? AND command_id=? AND owner_session_id=? AND target_turn_id=? AND kind='PAUSE_TURN'",
                    protocol.scope(),target.sessionRef().scope(),cause.pauseCommandRef().commandId(),target.sessionRef().sessionId(),target.turnId());
            if(original==null) throw fail(Reason.NOT_FOUND);
            if(!PostgresSessionPauses.originalActor(c,protocol.scope(),cause.pauseCommandRef().commandId()).equals(owner.actor())) throw fail(Reason.UNAUTHORIZED);
            if(original.text("pause_release_command_id")!=null) throw fail(Reason.ALREADY_RELEASED);
        }
        boolean bound="BOUND".equals(turn.text("state"));
        long revision=Math.addExact(head.number("revision"),1);
        CommandReceipt receipt=receipt(add?CommandReceipt.Kind.PAUSE_TURN:CommandReceipt.Kind.RESUME_TURN,target.sessionRef().scope(),commandId,revision,now,profile,intent,
                CommandReceipt.PauseCauseTargeted.of(target,cause));
        storeCommand(c,owner,key,receipt,intent,target.sessionRef().sessionId(),null,target.turnId(),bound?"PENDING":"APPLIED",now,bound?null:"SESSION_ATOMIC",bound?(UUID)turn.value("run_id"):null);
        if(!add) {
            int changed=update(c,"UPDATE cfa_durable_command SET pause_release_command_id=?,queued_pause_active=false WHERE scope_id=? AND command_id=? AND pause_release_command_id IS NULL",commandId,protocol.scope(),cause.pauseCommandRef().commandId());
            if(changed!=1) throw fail(Reason.INTEGRITY_FAILURE);
        }
        if(!bound) update(c,"UPDATE cfa_durable_submission SET pause_revision=pause_revision+1 WHERE scope_id=? AND session_id=? AND turn_id=?",protocol.scope(),target.sessionRef().sessionId(),target.turnId());
        update(c,"UPDATE cfa_durable_session_head SET revision=?,accepted_command_count=accepted_command_count+1,accepted_pause_count=accepted_pause_count+? WHERE scope_id=? AND session_id=?",revision,add?1:0,protocol.scope(),target.sessionRef().sessionId());
        event(c,target.sessionRef().sessionId(),revision,"CONTROL_OBSERVED",CommandReceiptCodec.encode(receipt).bytes());
        return receipt;
    }

    void prepareBinding(Connection c, PostgresDurableSubmissionQueue.Candidate candidate, ProcessRunId run)
            throws SQLException {
        turns.prepareBinding(c, candidate, run);
    }

    void insertBinding(Connection c, String requestId, ProcessRunId run, Long position) throws SQLException {
        turns.insertBinding(c, requestId, run, position);
    }

    EffectiveProfile publicationProfile(Connection c, String sessionId) throws SQLException {
        return profile(c, one(c, "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?",
                protocol.scope(), sessionId));
    }

    Optional<PostgresSessionPublication.Cut> publicationCut(Connection c, ProcessRunId run) throws SQLException {
        return publications.cut(c, run);
    }

    void publishProjection(Connection c, ProcessRunId run, long sequence) throws SQLException {
        publications.publish(c, run, sequence);
    }

    void settlePublication(Connection c, ProcessRunId run, long sequence, String barrier, String reason,
            Instant at, long revision)
            throws SQLException {
        publications.settle(c, run, sequence, barrier, reason, at, revision);
    }

    void recordProjection(Connection c, ProcessRunId run, long sequence) throws SQLException {
        turns.recordProjection(c, run, sequence);
    }

    void completeProjection(Connection c, ProcessRunId run, long finalSequence, String status) throws SQLException {
        turns.completeProjection(c, run, finalSequence, status);
    }

    void expire(Connection c, String sessionId) throws SQLException {
        turns.expire(c, sessionId);
    }

    /** A known preparation rejection closes only the original, still-unbound candidate. */
    void rejectPrepared(PostgresDurableSubmissionQueue.Candidate candidate, String diagnostic) {
        var request = candidate.submission().request();
        protocol.transaction(c -> {
            protocol.lockHead(c, request.sessionId());
            protocol.lockRequest(c, request.requestId());
            Row turn = one(c, "SELECT * FROM cfa_durable_submission WHERE scope_id=? AND request_id=?",
                    protocol.scope(), request.requestId());
            if (!protocol.scope().equals(candidate.submission().scope())
                    || !request.sessionId().equals(turn.text("session_id"))
                    || !Arrays.equals(request.canonicalIntent(), turn.bytes("canonical_intent"))
                    || candidate.submission().sequence() != turn.number("queue_sequence")
                    || !candidate.submission().acceptedAt().equals(turn.instant("accepted_at"))) {
                throw fail(Reason.INTEGRITY_FAILURE);
            }
            turns.expire(c, request.sessionId());
            turn = one(c, "SELECT * FROM cfa_durable_submission WHERE scope_id=? AND request_id=?",
                    protocol.scope(), request.requestId());
            if ("BOUND".equals(turn.text("state")) || "TERMINAL".equals(turn.text("state"))) return null;
            if (!"QUEUED".equals(turn.text("state")) || turn.value("run_id") != null)
                throw fail(Reason.INTEGRITY_FAILURE);
            Row head = one(c, "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?",
                    protocol.scope(), request.sessionId());
            if (head.number("head_position") != candidate.sessionHead()
                    || head.number("revision") != candidate.sessionRevision()) {
                throw new DurableAgentProtocolException(DurableAgentProtocolException.Failure.HEAD_CONFLICT,
                        "Session changed during preparation");
            }
            long expectedHistory = request.fixedHistoryHead() == null ? candidate.sessionHead() : request.fixedHistoryHead();
            if (candidate.historyHead() != expectedHistory) throw fail(Reason.INTEGRITY_FAILURE);
            long revision = Math.addExact(head.number("revision"), 1);
            Instant at = now(c);
            String barrier = turns.terminal(c, turn, TurnView.TerminationReason.FAILED, at, revision, null, 0);
            update(c, "UPDATE cfa_durable_session_head SET revision=? WHERE scope_id=? AND session_id=?",
                    revision, protocol.scope(), request.sessionId());
            event(c, request.sessionId(), revision, "TURN_OBSERVED",
                    facts("preparationFailed", turn.text("turn_id"), diagnostic, barrier));
            return null;
        });
    }

    private EffectiveProfile negotiate(CreateRequest request) {
        return PostgresSessionCommands.negotiate(settings.profile(), request);
    }

    private EffectiveProfile profile(Connection c, Row head) throws SQLException {
        EffectiveProfile value = receipt(
                one(c, "SELECT * FROM cfa_durable_command WHERE command_id=?", head.text("create_command_id")))
            .effectiveProfile();
        if (!digest(value.digest()).equals(head.text("profile_ref"))) {
            throw fail(Reason.INTEGRITY_FAILURE);
        }
        return value;
    }

    private void storeContextCommand(Connection c, TrustedOwner owner, String key, CommandReceipt receipt,
            CanonicalMaterial intent, String targetTurn, String targetContext) throws SQLException {
        String session = receipt.result() instanceof CommandReceipt.ContextWorkAccepted accepted
                ? accepted.originTurn().sessionRef().sessionId()
                : ((CommandReceipt.ContextWorkTargeted) receipt.result()).sessionRef().sessionId();
        storeCommand(c, owner, key, receipt, intent, session, null, targetTurn, null, receipt.acceptedAt(),
                null, null, targetContext);
    }

    private void storeCommand(Connection c, TrustedOwner owner, String key, CommandReceipt receipt,
            CanonicalMaterial intent, String session, String created, String turn, String disposition, Instant now,
            String basis) throws SQLException {
        storeCommand(c, owner, key, receipt, intent, session, created, turn, disposition, now, basis, null);
    }

    private void storeCommand(Connection c, TrustedOwner owner, String key, CommandReceipt receipt,
            CanonicalMaterial intent, String session, String created, String turn, String disposition, Instant now,
            String basis, UUID deliveryRun) throws SQLException {
        storeCommand(c, owner, key, receipt, intent, session, created, turn, disposition, now, basis, deliveryRun, null);
    }

    private void storeCommand(Connection c, TrustedOwner owner, String key, CommandReceipt receipt,
            CanonicalMaterial intent, String session, String created, String turn, String disposition, Instant now,
            String basis, UUID deliveryRun, String targetContext) throws SQLException {
        PostgresSessionCommands.store(c, protocol.scope(), settings, owner, key, receipt, intent, session, created,
                turn, disposition, now, basis, deliveryRun, targetContext);
    }

    private Row lockAuthority(Connection c, TrustedOwner owner, CommandReadContext context) throws SQLException {
        requireContext(owner, context);
        if (context instanceof CommandReadContext.Create || context instanceof CommandReadContext.Fork) {
            Row row = one(c, "SELECT * FROM cfa_durable_parent_scope WHERE scope_id=? AND parent_scope_ref=? FOR UPDATE",
                    protocol.scope(), scope(context));
            owner(row, owner);
            requireRetainedCommandScope(c, row, scope(context));
            return row;
        }
        return lockSession(c, owner, session(context), TrustedOwner.Action.valueOf(kind(context).name()));
    }

    /**
     * The caller holds the original authority row and has checked current owner authority.
     * Share-lock its immutable scope identity until this command/lookup transaction ends.
     * Coverage loss cannot become an empty command lookup or a new admission.
     */
    private void requireRetainedCommandScope(Connection c, Row authority, String scope) throws SQLException {
        requireRetainedCommandScope(c, protocol.scope(), scope, authority.values());
    }

    /** Shared only with the original interaction command/lookup path, after its actor check and head lock. */
    static void requireRetainedCommandScope(Connection c, String executionScope, String scope,
            Map<String, Object> authority) throws SQLException {
        Row identity = one(c,
                "SELECT scope_kind,retired_at FROM cfa_durable_scope_identity WHERE scope_ref=? AND scope_id=? FOR SHARE",
                scope, executionScope);
        boolean complete = switch (identity.text("scope_kind")) {
            case "PARENT" -> "OPEN".equals(authority.get("state"))
                    || "NEW_CREATES_CLOSED".equals(authority.get("state"));
            case "SESSION" -> "FULL".equals(authority.get("receipt_coverage"));
            default -> false;
        };
        if (identity.value("retired_at") != null || !complete) {
            throw fail(Reason.OBSERVATION_UNAVAILABLE);
        }
    }

    private Row lockScope(Connection c, TrustedOwner owner, String scope) throws SQLException {
        Row identity = one(c, "SELECT scope_kind FROM cfa_durable_scope_identity WHERE scope_ref=? AND scope_id=?",
                scope, protocol.scope());
        Row row = switch (identity.text("scope_kind")) {
            case "PARENT" -> one(c, "SELECT * FROM cfa_durable_parent_scope WHERE parent_scope_ref=? FOR UPDATE", scope);
            case "SESSION" -> one(c, "SELECT * FROM cfa_durable_session_head WHERE command_scope_ref=? FOR NO KEY UPDATE", scope);
            // Memory is a retention identity, never a command or material-read scope.
            default -> throw fail(Reason.NOT_FOUND);
        };
        owner(row, owner);
        return row;
    }

    /** Exists only inside one observed transaction; never retained by the authority or a response. */
    record ReadSession(Row head, PostgresSessionEffects effects, PostgresSessionObservations observations) {}

    ReadSession readSession(Connection c, TrustedOwner owner, SessionRef target) throws SQLException {
        PostgresSessionEffects scopedEffects = effects.forRead(c, target);
        Row head = lockSession(c, owner, target, TrustedOwner.Action.READ, scopedEffects);
        return new ReadSession(head, scopedEffects,
                new PostgresSessionObservations(protocol.scope(), settings, scopedEffects));
    }

    private static boolean headChildEnabled(Row head){return head.number("max_child_goals")>0;}

    private Row lockSession(Connection c, TrustedOwner owner, SessionRef target, TrustedOwner.Action action)
            throws SQLException {
        return lockSession(c, owner, target, action, effects);
    }

    private Row lockSession(Connection c, TrustedOwner owner, SessionRef target, TrustedOwner.Action action,
            PostgresSessionEffects observedEffects) throws SQLException {
        Row row = lockAuthorizedSession(c, owner, target, action);
        if (action == TrustedOwner.Action.READ) {
            refreshSessionEffects(c, target, row.number("revision"), observedEffects);
            row = one(c, "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=?", protocol.scope(),
                    target.sessionId());
        }
        return row;
    }

    private Row lockAuthorizedSession(Connection c, TrustedOwner owner, SessionRef target, TrustedOwner.Action action)
            throws SQLException {
        check(owner, action);
        Row row = one(c,
                "SELECT * FROM cfa_durable_session_head WHERE scope_id=? AND session_id=? AND command_scope_ref=? FOR NO KEY UPDATE",
                protocol.scope(), target.sessionId(), target.scope());
        owner(row, owner);
        if (action != TrustedOwner.Action.READ) {
            requireRetainedCommandScope(c, row, target.scope());
        }
        PostgresSessionBindings.verifyCreationPolicy(c, settings, protocol.scope(), target);
        return row;
    }

    private Row turn(Connection c, TurnRef target) throws SQLException {
        return one(c, "SELECT * FROM cfa_durable_submission WHERE scope_id=? AND session_id=? AND turn_id=?",
                protocol.scope(), target.sessionRef().sessionId(), target.turnId());
    }

    private Row commandRow(Connection c, String scope, String key) throws SQLException {
        return optional(c, "SELECT * FROM cfa_durable_command WHERE scope_id=? AND scope_ref=? AND command_key=?",
                protocol.scope(), scope, key);
    }

    private void identity(Connection c, String scope, String kind, Instant now) throws SQLException {
        update(c, "INSERT INTO cfa_durable_scope_identity(scope_ref,scope_kind,scope_id,registered_at) VALUES(?,?,?,?)",
                scope, kind, protocol.scope(), now);
    }

    void event(Connection c, String session, long revision, String kind, byte[] bytes) throws SQLException {
        update(c,
                "INSERT INTO cfa_durable_session_revision_fact(scope_id,session_id,revision,kind,fact_"
                + "bytes,fact_digest) VALUES(?,?,?,?,?,?)", protocol.scope(), session, revision, kind, bytes, sha(bytes));
    }

    io.github.ohyusu.longo.durable.session.ReadCut cut(Connection c, TrustedOwner owner, String scope, long revision, long visibility)
            throws SQLException {
        return new io.github.ohyusu.longo.durable.session.ReadCut(scope, revision,
                "view_"
                + sha(
                        facts("cfa.disclosure-view/1", settings.storageNamespaceRef(), owner.ownerBindingRef(), scope,
                                Long.toString(visibility), settings.effectDisclosure().viewRef(owner))), now(c));
    }

    private <T> T observed(TrustedOwner owner, PostgresAdmissionWork<T> work) {
        return protocol.transaction(c -> {
            check(owner, TrustedOwner.Action.READ);
            String before = settings.effectDisclosure().viewRef(owner);
            T value = work.execute(c);
            check(owner, TrustedOwner.Action.READ);
            if (!before.equals(settings.effectDisclosure().viewRef(owner))) {
                throw fail(Reason.VIEW_CHANGED);
            }
            return value;
        });
    }

    /**
     * Source adoption shares the original Session lock; never opens a new Run or releases a gate.
     */
    void refreshEffects(Connection c, ProcessRunId run) throws SQLException {
        Row turn = optional(c,
                "SELECT t.turn_id,t.session_id,h.command_scope_ref,h.revision FROM cfa_durable_submission t "
                + "JOIN cfa_durable_session_head h USING(scope_id,session_id) WHERE t.scope_id=? AND t.run_id=?",
                protocol.scope(), UUID.fromString(run.value()));
        if (turn == null) {
            return;
        }
        effects.refresh(c,
                TurnRef.of(SessionRef.of(turn.text("command_scope_ref"), turn.text("session_id")), turn.text("turn_id")),
                run.value(), turn.number("revision"));
    }

    private void refreshSessionEffects(Connection c, SessionRef session, long revision,
            PostgresSessionEffects observedEffects) throws SQLException {
        try (var s = c.prepareStatement(
                "SELECT turn_id,run_id,state FROM cfa_durable_submission WHERE scope_id=? AND session_id=? "
                + "AND run_id IS NOT NULL ORDER BY queue_sequence")) {
            s.setString(1, protocol.scope());
            s.setString(2, session.sessionId());
            try (var r = s.executeQuery()) {
                long count = 0;
                while (r.next()) {
                    if (++count > settings.profile().value().limits().session().maxAcceptedTurns()) {
                        throw fail(Reason.INTEGRITY_FAILURE);
                    }
                    TurnRef turn = TurnRef.of(session, r.getString(1));
                    UUID run = r.getObject(2, UUID.class);
                    revision = observedEffects.refresh(c, turn, run.toString(), revision);
                    if ("BOUND".equals(r.getString(3))) {
                        var nativeRun = application.sessionRun(c, new ProcessRunId(run.toString()));
                        revision = PostgresSessionNativeReview.refresh(c, protocol.scope(), turn, run, nativeRun, revision);
                    }
                }
            }
        }
    }

    private void requireContext(TrustedOwner owner, CommandReadContext context) {
        check(owner, TrustedOwner.Action.valueOf(kind(context).name()));
        if(context instanceof CommandReadContext.Fork){owner.require(TrustedOwner.Action.CREATE_SESSION);owner.require(TrustedOwner.Action.READ);}
        if (!owner.actor().equals(context.actor())) {
            throw fail(Reason.UNAUTHORIZED);
        }
    }

    private void check(TrustedOwner owner, TrustedOwner.Action action) {
        application.requireOpen();
        Objects.requireNonNull(owner).require(action);
    }

    private static void owner(Row row, TrustedOwner owner) {
        if (!digest(owner.ownerBindingRef()).equals(row.text("owner_binding_ref"))) {
            throw fail(Reason.NOT_FOUND);
        }
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    static String sha(byte[] bytes) {
        return EvidenceDigests.sha256(bytes);
    }

    static byte[] facts(String... fields) {
        StringBuilder b = new StringBuilder();
        for (String field : fields) {
            b.append(field.length()).append(':').append(field);
        }
        return b.toString().getBytes(StandardCharsets.UTF_8);
    }

    static SessionAuthorityException fail(Reason reason) {
        return new SessionAuthorityException(reason);
    }

    static Instant now(Connection c) throws SQLException {
        try (var s = c.createStatement();
                var r = s.executeQuery("SELECT clock_timestamp()")) {
            r.next();
            return r.getTimestamp(1).toInstant();
        }
    }

    static int update(Connection c, String sql, Object... args) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            bind(s, args);
            return s.executeUpdate();
        }
    }

    static long count(Connection c, String sql, Object... args) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            bind(s, args);
            try (var r = s.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    static Row one(Connection c, String sql, Object... args) throws SQLException {
        Row row = optional(c, sql, args);
        if (row == null) {
            throw fail(Reason.NOT_FOUND);
        }
        return row;
    }

    private static Row optional(Connection c, String sql, Object... args) throws SQLException {
        List<Row> all = rows(c, sql, args);
        return all.isEmpty() ? null : all.get(0);
    }

    static List<Row> rows(Connection c, String sql, Object... args) throws SQLException {
        try (var s = c.prepareStatement(sql)) {
            bind(s, args);
            try (var r = s.executeQuery()) {
                List<Row> all = new ArrayList<>();
                while (r.next()) {
                    Map<String, Object> m = new HashMap<>();
                    for (int i = 1; i <= r.getMetaData().getColumnCount(); i++) {
                        m.put(r.getMetaData().getColumnLabel(i), r.getObject(i));
                    }
                    all.add(new Row(m));
                }
                return all;
            }
        }
    }

    private static void bind(PreparedStatement s, Object... args) throws SQLException {
        for (int i = 0; i < args.length; i++) {
            Object a = args[i];
            if (a instanceof Instant t) {
                s.setTimestamp(i + 1, Timestamp.from(t));
            } else if (a instanceof byte[] b) {
                s.setBytes(i + 1, b);
            } else {
                s.setObject(i + 1, a);
            }
        }
    }

    record Row(Map<String, Object> values) {
        Object value(String key) {
            return values.get(key);
        }

        String text(String key) {
            Object v = value(key);
            return v == null ? null : v.toString();
        }

        long number(String key) {
            return ((Number) value(key)).longValue();
        }

        long numberOr(String key, long fallback) {
            return value(key) == null ? fallback : number(key);
        }

        byte[] bytes(String key) {
            return (byte[]) value(key);
        }

        Instant instant(String key) {
            return value(key) == null ? null : ((Timestamp) value(key)).toInstant();
        }
    }
}
